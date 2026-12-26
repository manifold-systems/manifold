/*
 * Copyright (c) 2021 - Manifold Systems LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package manifold.ext.props;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;
import com.sun.tools.javac.api.BasicJavacTask;
import com.sun.tools.javac.code.*;
import com.sun.tools.javac.code.Symbol.ClassSymbol;
import com.sun.tools.javac.code.Symbol.MethodSymbol;
import com.sun.tools.javac.code.Symbol.TypeSymbol;
import com.sun.tools.javac.code.Symbol.VarSymbol;
import com.sun.tools.javac.comp.*;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.tree.TreeTranslator;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.*;
import manifold.api.type.ICompilerComponent;
import manifold.api.util.JavacDiagnostic;
import manifold.ext.ExtensionTransformer;
import manifold.ext.props.rt.api.*;
import manifold.ext.props.rt.api.tags.enter_finish;
import manifold.ext.props.rt.api.tags.enter_start;
import manifold.internal.javac.*;
import manifold.rt.api.util.ManStringUtil;
import manifold.rt.api.util.Stack;
import manifold.util.JreUtil;
import manifold.util.ReflectUtil;

import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.lang.annotation.Annotation;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.function.Function;

import static com.sun.tools.javac.code.TypeTag.NONE;
import static java.lang.reflect.Modifier.*;
import static manifold.ext.props.PropIssueMsg.*;
import static manifold.ext.props.Util.*;

public class PropertyProcessor implements ICompilerComponent, TaskListener
{
  private BasicJavacTask _javacTask;
  private Context _context;
  private Stack<Pair<JCClassDecl, ArrayList<JCTree>>> _propertyStatements;
  private Map<ClassSymbol, Set<VarSymbol>> _propMap;
  private Map<ClassSymbol, Set<VarSymbol>> _backingMap;
  private Map<ClassSymbol, Set<VarSymbol>> _nonbackingMap;
  private PropertyInference _propInference;
  private Set<ClassSymbol> _inferLater;
  private TaskEvent _taskEvent;
  private ParentMap _parents;
  // lambdas that replaced property method references (see Analyze_Finish#visitReference). Used to suppress the
  // cascading "method invoked with incorrect number of arguments" error that javac reports for the enclosing
  // invocation, since the original method reference could not be attributed.
  private final Set<JCLambda> _propRefLambdas = new HashSet<>();

  @Override
  public void init( BasicJavacTask javacTask, TypeProcessor typeProcessor )
  {
    _javacTask = javacTask;
    _context = _javacTask.getContext();
    _propertyStatements = new Stack<>();
    _propMap = new HashMap<>();
    _backingMap = new HashMap<>();
    _nonbackingMap = new HashMap<>();
    _inferLater = new HashSet<>();
    _parents = new ParentMap( () -> getCompilationUnit() );

    if( JavacPlugin.instance() == null )
    {
      // does not function at runtime
      return;
    }

    // Ensure TypeProcessor follows this in the listener list e.g., so that properties integrate with structural
    // typing and extension methods.
    typeProcessor.addTaskListener( this );
  }

  BasicJavacTask getJavacTask()
  {
    return _javacTask;
  }

  Context getContext()
  {
    return _context;
  }

  Tree getParent( Tree child )
  {
    return _parents.getParent( child );
  }

  public Types getTypes()
  {
    return Types.instance( getContext() );
  }

  public Names getNames()
  {
    return Names.instance( getContext() );
  }

  public TreeMaker getTreeMaker()
  {
    return TreeMaker.instance( getContext() );
  }

  public Symtab getSymtab()
  {
    return Symtab.instance( getContext() );
  }

  @Override
  public void tailorCompiler()
  {
    _context = _javacTask.getContext();
    _propInference = new PropertyInference( field -> addToBackingFields( field ), () -> getContext() );
    ClassReaderCompleter.replaceCompleter( this );
  }

  @Override
  public boolean isSuppressed( JCDiagnostic.DiagnosticPosition pos, String issueKey, Object[] args )
  {
    if( "compiler.err.invalid.mref".equals( issueKey ) && pos.getTree() instanceof JCMemberReference )
    {
      // suppress the error for method references that target a property, these are converted to lambdas
      // that invoke the getter (see Analyze_Finish)
      return isPropertyMethodRef( (JCMemberReference)pos.getTree() );
    }
    if( "compiler.err.method.invoked.with.incorrect.number.arguments".equals( issueKey ) &&
      pos.getTree() instanceof JCMethodInvocation )
    {
      // javac cannot attribute a method reference that targets a property (there is no method named after the
      // property), so it reports a cascading arity error for the enclosing invocation even though the reference is
      // converted to a lambda that invokes the getter/setter (see Analyze_Finish#visitReference). Suppress it when
      // the invocation (or a nested invocation in its receiver chain) has a property method reference argument.
      return hasPropRefArg( (JCMethodInvocation)pos.getTree() );
    }
    return false;
  }

  /**
   * Determine whether the given method invocation, or any invocation nested in its receiver chain (e.g. the
   * {@code map} call in {@code Optional.of(p).map( Person::name ).orElse("")}), has an argument that is a property
   * method reference or one of the lambdas that replaced such a reference.
   */
  private boolean hasPropRefArg( JCMethodInvocation invocation )
  {
    for( JCTree arg : invocation.args )
    {
      if( arg instanceof JCLambda && _propRefLambdas.contains( arg ) )
      {
        return true;
      }
      if( arg instanceof JCMemberReference && isPropertyMethodRef( (JCMemberReference)arg ) )
      {
        return true;
      }
    }

    // check the receiver chain, e.g. Optional.of(p).map( Person::name ).orElse("") -- the map call is the receiver
    // of the orElse call, and it has the property method reference argument
    if( invocation.meth instanceof JCFieldAccess )
    {
      JCTree selected = ((JCFieldAccess)invocation.meth).selected;
      if( selected instanceof JCMethodInvocation )
      {
        return hasPropRefArg( (JCMethodInvocation)selected );
      }
    }
    return false;
  }

  /**
   * Determine whether the given method reference resolves to a property (readable or writable). Such references
   * cannot be attributed by javac (there is no method named after the property), so the resulting {@code invalid.mref}
   * error is suppressed and the reference is converted to a lambda in {@code Analyze_Finish} instead.
   */
  private boolean isPropertyMethodRef( JCMemberReference tree )
  {
    Type receiverType = getMethodRefReceiverType( tree );
    if( receiverType == null || !(receiverType.tsym instanceof ClassSymbol) )
    {
      return false;
    }

    VarSymbol propField = findPropertyField( (ClassSymbol)receiverType.tsym, tree.name );
    return propField != null && (isReadableProperty( propField ) || isWritableProperty( propField ));
  }

  /**
   * The receiver type of a method reference is the type of its qualifier expression, e.g. the {@code Person} type in
   * {@code Person::name} or the type of the receiver expression in {@code person::name}. Returns null if the
   * qualifier has not been attributed to a class type (e.g. a bound reference whose qualifier is a variable).
   */
  private Type getMethodRefReceiverType( JCMemberReference tree )
  {
    Type exprType = tree.expr.type;
    if( exprType != null && exprType.tsym instanceof ClassSymbol )
    {
      return exprType;
    }
    return null;
  }

  private VarSymbol findPropertyField( ClassSymbol classSym, Name name )
  {
    for( Symbol member : IDynamicJdk.instance().getMembersByName( classSym, name ) )
    {
      if( member instanceof VarSymbol && isPropertyField( member ) )
      {
        return (VarSymbol)member;
      }
    }
    return null;
  }

  /**
   * Determine whether the given class has a method (real or generated) with the given name. Used to avoid
   * rewriting a method reference to a property's getter when the reference should instead resolve to a real
   * method of the same name.
   */
  private boolean hasMethodNamed( ClassSymbol classSym, Name name )
  {
    for( Symbol member : IDynamicJdk.instance().getMembersByName( classSym, name ) )
    {
      if( member instanceof MethodSymbol )
      {
        return true;
      }
    }
    return false;
  }

  /**
   * Determine the target functional interface type for a method reference based on the context in which it appears,
   * e.g. the type of the variable it is assigned to, the parameter type it is passed to, or the return type of the
   * enclosing method. This is used to build an equivalent lambda that is compatible with the expected functional
   * interface when converting a property method reference to a lambda.
   */
  private Type getMethodRefTargetType( JCMemberReference tree )
  {
    Tree parent = getParent( tree );
    while( parent instanceof JCTree.JCParens )
    {
      parent = getParent( parent );
    }

    if( parent instanceof JCVariableDecl )
    {
      // e.g., Function<Person,String> f = Person::name;
      return ((JCVariableDecl)parent).type;
    }
    if( parent instanceof JCMethodInvocation )
    {
      // e.g., foo( Person::name ) -- find the corresponding parameter type
      JCMethodInvocation invocation = (JCMethodInvocation)parent;
      int argIndex = invocation.args.indexOf( tree );
      if( argIndex < 0 )
      {
        return null;
      }

      // Resolve the invoked method symbol. Note that for a chained selector such as `Optional.of(p).map`, the
      // JCFieldAccess.sym is not reliably the MethodSymbol (it can be a ClassSymbol when the selector has not been
      // resolved to a method, e.g. because the method reference argument failed to attribute), so fall back to
      // looking the method up by name on the selected type.
      MethodSymbol methSym = resolveInvocationMethod( invocation, argIndex );
      if( methSym != null )
      {
        // instantiate the method against the receiver type so generic parameter types (e.g. the T in
        // ToIntFunction<? super T>) are resolved to concrete types
        Type receiverType = invocation.meth instanceof JCFieldAccess
          ? ((JCFieldAccess)invocation.meth).selected.type
          : null;
        Type methType = receiverType != null
          ? getTypes().memberType( receiverType, methSym )
          : methSym.type;
        // a generic method's type is a ForAll (polytype) wrapping the MethodType, unwrap it to get the MethodType
        if( methType instanceof Type.ForAll )
        {
          methType = methType.asMethodType();
        }
        if( methType instanceof Type.MethodType )
        {
          List<Type> argtypes = ((Type.MethodType)methType).argtypes;
          if( argIndex < argtypes.size() )
          {
            return argtypes.get( argIndex );
          }
        }
      }
    }
    if( parent instanceof JCReturn )
    {
      // e.g., return Person::name;
      JCMethodDecl methodDecl = findEnclosingMethod( tree );
      if( methodDecl != null )
      {
        return methodDecl.type.getReturnType();
      }
    }
    if( parent instanceof JCAssign )
    {
      // e.g., f = Person::name;
      return ((JCAssign)parent).lhs.type;
    }
    return null;
  }

  /**
   * Resolve the method symbol invoked by a {@link JCMethodInvocation} whose argument at {@code argIndex} is the
   * method reference being converted.
   * <p>
   * For a simple selector such as {@code foo( Person::name )} the {@code JCIdent.sym} is the method symbol. For a
   * chained selector such as {@code Optional.of(p).map( Person::name )} the selector is a {@code JCFieldAccess}, but
   * its {@code sym} is not reliably the invoked {@code MethodSymbol} (it can be a {@code ClassSymbol} when the
   * selector has not been resolved to a method, e.g. because the method reference argument failed to attribute). In
   * that case the method is looked up by name on the selected type, preferring an overload whose parameter at
   * {@code argIndex} is a functional interface (since a method reference is being passed).
   *
   * @param argIndex the index of the method reference argument within the invocation's argument list
   */
  private MethodSymbol resolveInvocationMethod( JCMethodInvocation invocation, int argIndex )
  {
    // simple selector, e.g. foo( Person::name )
    if( invocation.meth instanceof JCIdent )
    {
      Symbol sym = ((JCIdent)invocation.meth).sym;
      return sym instanceof MethodSymbol ? (MethodSymbol)sym : null;
    }

    if( !(invocation.meth instanceof JCFieldAccess) )
    {
      return null;
    }
    JCFieldAccess fa = (JCFieldAccess)invocation.meth;

    // the field access sym is the method symbol when it has been resolved as such
    if( fa.sym instanceof MethodSymbol )
    {
      return (MethodSymbol)fa.sym;
    }

    // fall back to looking the method up by name on the selected type
    Type selectedType = fa.selected.type;
    if( selectedType == null || !(selectedType.tsym instanceof ClassSymbol) )
    {
      return null;
    }

    MethodSymbol fallback = null;
    for( Symbol member : IDynamicJdk.instance().getMembersByName( (ClassSymbol)selectedType.tsym, fa.name ) )
    {
      if( !(member instanceof MethodSymbol) )
      {
        continue;
      }
      MethodSymbol method = (MethodSymbol)member;
      if( method.params().size() != invocation.args.size() )
      {
        continue;
      }
      // prefer an overload whose parameter at argIndex is a functional interface, since a method reference is passed
      if( argIndex >= 0 && argIndex < method.params().size() &&
        isFunctionalInterface( method.params().get( argIndex ).type ) )
      {
        return method;
      }
      if( fallback == null )
      {
        fallback = method;
      }
    }
    return fallback;
  }

  private boolean isFunctionalInterface( Type type )
  {
    return findFunctionalInterfaceMethod( type ) != null;
  }

  private JCMethodDecl findEnclosingMethod( Tree tree )
  {
    Tree parent = getParent( tree );
    while( parent != null )
    {
      if( parent instanceof JCMethodDecl )
      {
        return (JCMethodDecl)parent;
      }
      parent = getParent( parent );
    }
    return null;
  }

  /**
   * Find the single abstract method of a functional interface type, e.g. {@code apply} for {@code Function},
   * {@code applyAsInt} for {@code ToIntFunction}, or {@code accept} for {@code IntConsumer}. Returns null if the type
   * is not a functional interface or does not have exactly one abstract method.
   */
  private MethodSymbol findFunctionalInterfaceMethod( Type targetType )
  {
    if( targetType == null || !(targetType.tsym instanceof ClassSymbol) )
    {
      return null;
    }

    ClassSymbol classSym = (ClassSymbol)targetType.tsym;
    MethodSymbol found = null;
    for( Symbol member : IDynamicJdk.instance().getMembers( classSym ) )
    {
      if( member instanceof MethodSymbol )
      {
        MethodSymbol method = (MethodSymbol)member;
        if( (method.flags() & Flags.ABSTRACT) == 0 || method.isStatic() || (method.flags() & Flags.DEFAULT) != 0 )
        {
          continue;
        }
        if( found != null )
        {
          // more than one abstract method, not a functional interface (or ambiguous)
          return null;
        }
        found = method;
      }
    }
    return found;
  }

  private CompilationUnitTree getCompilationUnit()
  {
    if( _taskEvent != null )
    {
      CompilationUnitTree compUnit = _taskEvent.getCompilationUnit();
      if( compUnit != null )
      {
        return compUnit;
      }
    }
    // needed for case where ClassReader completer does properties outside the scope of TaskListener
    return JavacPlugin.instance() != null
      ? JavacPlugin.instance().getTypeProcessor().getCompilationUnit()
      : null;
  }

  void inferPropertiesFromClassReader( ClassSymbol classSym )
  {
    _propInference.inferProperties( classSym );
    for( Symbol elem: classSym.getEnclosedElements() )
    {
      if( elem instanceof ClassSymbol )
      {
        inferPropertiesFromClassReader( (ClassSymbol)elem );
      }
    }
  }

  @Override
  public void started( TaskEvent e )
  {
    if( e.getKind() != TaskEvent.Kind.ENTER &&
      e.getKind() != TaskEvent.Kind.ANALYZE &&
      e.getKind() != TaskEvent.Kind.GENERATE )
    {
      return;
    }

    _taskEvent = e;
    try
    {
      ensureInitialized( _taskEvent );

      for( Tree tree : e.getCompilationUnit().getTypeDecls() )
      {
        if( tree instanceof JCClassDecl )
        {
          JCClassDecl classDecl = (JCClassDecl)tree;
          if( e.getKind() == TaskEvent.Kind.ENTER )
          {
            classDecl.accept( new Enter_Start() );
          }
          else if( e.getKind() == TaskEvent.Kind.ANALYZE )
          {
            classDecl.accept( new Analyze_Start() );
          }
          else if( e.getKind() == TaskEvent.Kind.GENERATE )
          {
            new Generate_Start().handleClass( e.getTypeElement() );
          }
        }
      }
    }
    finally
    {
      _taskEvent = null;
    }
  }

  @Override
  public void finished( TaskEvent e )
  {
    if( e.getKind() != TaskEvent.Kind.ENTER &&
      e.getKind() != TaskEvent.Kind.ANALYZE &&
      e.getKind() != TaskEvent.Kind.GENERATE )
    {
      return;
    }

    _taskEvent = e;
    try
    {
      ensureInitialized( _taskEvent );

      for( Tree tree : e.getCompilationUnit().getTypeDecls() )
      {
        if( tree instanceof JCClassDecl )
        {
          JCClassDecl classDecl = (JCClassDecl)tree;
          if( e.getKind() == TaskEvent.Kind.ENTER )
          {
            classDecl.accept( new Enter_Finish() );
          }
          else if( e.getKind() == TaskEvent.Kind.ANALYZE )
          {
            classDecl.accept( new Analyze_Finish() );
          }
          else if( e.getKind() == TaskEvent.Kind.GENERATE )
          {
            new Generate_Finish().handleClass( e.getTypeElement() );
          }
        }
      }
    }
    finally
    {
      _taskEvent = null;
    }
  }

  // Make getter/setter methods corresponding with @var, @get, @set fields
  //
  private class Enter_Start extends TreeTranslator
  {
    @Override
    public void visitClassDef( JCClassDecl classDecl )
    {
      _propertyStatements.push( new Pair<>( classDecl, new ArrayList<>() ) );
      try
      {
        // create accessors
        super.visitClassDef( classDecl );
        // add them to defs
        ArrayList<JCTree> addedDefs = _propertyStatements.peek().snd;
        if( !addedDefs.isEmpty() )
        {
          ArrayList<JCTree> newDefs = new ArrayList<>( classDecl.defs );
          newDefs.addAll( addedDefs );
          classDecl.defs = List.from( newDefs );
        }
      }
      finally
      {
        _propertyStatements.pop();
      }
    }

    @Override
    public void visitVarDef( JCVariableDecl tree )
    {
      super.visitVarDef( tree );

      int modifiers = (int)tree.getModifiers().flags;

      JCClassDecl classDecl = _propertyStatements.peek().fst;
      if( classDecl.defs.contains( tree ) )
      {
        if( getAnnotation( tree, enter_start.class ) != null )
        {
          // already processed, probably an annotation processing round
          return;
        }

        JCAnnotation var = getAnnotation( tree, var.class );
        JCAnnotation val = getAnnotation( tree, val.class );
        JCAnnotation get = getAnnotation( tree, get.class );
        JCAnnotation set = getAnnotation( tree, set.class );

        if( var == null && val == null && get == null && set == null )
        {
          // not a property field
          return;
        }

        TreeMaker make = TreeMaker.instance( _context );

        // tag the field as processed to avoid processing it again (during annotation processing)
        JCExpression enter_start = memberAccess( make, enter_start.class.getName() );
        addAnnotations( tree, List.of( make.Annotation( enter_start, List.nil() ) ) );

        if( writeOnlyHasPrivateReadAccess( tree, var, val, get, set, make ) )
        {
          // a @get was added
          get = getAnnotation( tree, get.class );
        }

        if( (modifiers & (PUBLIC | PROTECTED | PRIVATE)) == 0 )
        {
          // default @var fields to PUBLIC, they must use PropOption.Package if they really want it
          tree.getModifiers().flags = modifiers |= PUBLIC;
        }

        boolean isAbstract = getAnnotation( tree, Abstract.class ) != null;
        boolean isFinal = getAnnotation( tree, Final.class ) != null;

        if( (modifiers & ABSTRACT) != 0 )
        {
          // remove 'abstract' modifier, applies to getter/setter methods
          tree.getModifiers().flags &= ~ABSTRACT;
          if( !isAbstract )
          {
            // add @Abstract
            JCExpression abstractType = memberAccess( make, Abstract.class.getName() );
            addAnnotations( tree, List.of( make.Annotation( abstractType, List.nil() ) ) );
            isAbstract = true;
          }
        }
        if( (modifiers & FINAL) != 0 )
        {
          // remove 'final' modifier, applies to getter/setter methods
          tree.getModifiers().flags &= ~FINAL;
          if( !isFinal )
          {
            // add @Final
            JCExpression abstractType = memberAccess( make, Final.class.getName() );
            addAnnotations( tree, List.of( make.Annotation( abstractType, List.nil() ) ) );
            isFinal = true;
          }
        }

        if( isInterface( classDecl ) )
        {
          // Explicit static interface properties are not supported.
          // Instead we always infer a static interface property from static getter/setter, add the @Static annotation.
          // Note, we need the STATIC modifier to be removed here to fix an issue with ambiguous ref...
          tree.getModifiers().flags &= ~STATIC;
        }

        if( (val != null || (get != null && set == null && var == null)) && !isAbstract && !isInterface( classDecl ) )
        {
          List<JCExpression> args = get == null ? val.args : get.args;
          if( !hasOption( args, PropOption.Abstract ) )
          {
            // add `final` for @val with backing field; this flag is removed if there is no backing field
            tree.getModifiers().flags |= FINAL;
          }
        }

        if( isAbstract && !isInterface( classDecl ) && !Modifier.isAbstract( (int)classDecl.getModifiers().flags ) )
        {
          reportError( tree, MSG_ABSTRACT_PROPERTY_IN_NONABSTRACT_CLASS.get() );
          return;
        }

        if( isFinal && isAbstract )
        {
          reportError( tree, MSG_FINAL_NOT_ALLOWED_ON_ABSTRACT.get() );
          return;
        }
        else if( isFinal && isStatic( tree ) )
        {
          reportError( tree, MSG_FINAL_NOT_ALLOWED_ON_STATIC.get() );
          return;
        }

// STATIC modifier is added to ALL interface fields, so this is not helpful, instead we just don't support explicit static properties in interfaces,
// but since you have write explicit getter/setter for static @val/@var in interface, inference is always better anyway
//        if( isInterface( classDecl ) && ((int)tree.getModifiers().flags & STATIC) != 0 )
//        {
//          // preserve the explicit static declaration so we can distinguish static/instance fields in interfaces
//          addAnnotations( tree, List.of( makeStaticAnnotation() ) );
//        }

        // add getter and/or setter
        // or, if a PRIVATE property and no user-defined accessors exist, no benefit from property, so treat as field

        JCMethodDecl generatedGetter = null;
        JCMethodDecl generatedSetter = null;
        boolean shouldMakeProperty = !isPrivate( (int)tree.getModifiers().flags );

        Pair<JCClassDecl, ArrayList<JCTree>> pair = _propertyStatements.peek();
        if( var != null || val != null || get != null )
        {
          List<JCExpression> args = get == null ? val == null ? var.args : val.args : get.args;
          boolean getAbstract = isAbstract( classDecl, tree ) || hasOption( args, PropOption.Abstract );
          boolean getFinal = isFinal || hasOption( args, PropOption.Final );
          PropOption getAccess = getAccess( classDecl, args );

          if( !isInterface( classDecl ) && isWeakerAccess( getAccess, getAccess( modifiers ) ) )
          {
            reportError( get != null ? get : var, MSG_ACCESSOR_WEAKER.get( "get",
              PropOption.fromModifier( getAccess( modifiers ) ).name().toLowerCase() ) );
          }

          if( getFinal && getAbstract )
          {
            reportError( tree, MSG_FINAL_NOT_ALLOWED_ON_ABSTRACT.get() );
          }
          else if( getFinal && isStatic( tree ) )
          {
            reportError( tree, MSG_FINAL_NOT_ALLOWED_ON_STATIC.get() );
          }
          else if( getAbstract && !isInterface( classDecl ) && !Modifier.isAbstract( (int)classDecl.getModifiers().flags ) )
          {
            reportError( tree, MSG_ABSTRACT_PROPERTY_IN_NONABSTRACT_CLASS.get() );
          }
          else
          {
            JCAnnotation anno = get == null ? val == null ? var : val : get;
            generatedGetter = makeGetter( classDecl, tree, getAbstract, getFinal, getAccess, anno );
            if( generatedGetter == null )
            {
              shouldMakeProperty = true;

              // remove `final` for user-defined getter (todo: keep final if user-defined getter refs backing field)
              tree.getModifiers().flags &= ~FINAL;
            }
          }
        }

        if( var != null || set != null )
        {
          List<JCExpression> args = set == null ? var.args : set.args;
          boolean setAbstract = isAbstract( classDecl, tree ) || isInterface( classDecl ) || hasOption( args, PropOption.Abstract );
          boolean setFinal = isFinal || hasOption( args, PropOption.Final );
          PropOption setAccess = getAccess( classDecl, args );

          if( tree.init != null && setAbstract && !isInterface( classDecl ) )
          {
            reportError( tree.init, MSG_WRITABLE_ABSTRACT_PROPERTY_CANNOT_HAVE_INITIALIZER.get( tree.name ) );
          }

          if( !isInterface( classDecl ) && isWeakerAccess( setAccess, getAccess( modifiers ) ) )
          {
            reportError( set != null ? set : var, MSG_ACCESSOR_WEAKER.get( "set",
              PropOption.fromModifier( getAccess( modifiers ) ).name().toLowerCase() ) );
          }

          if( setFinal && setAbstract )
          {
            reportError( tree, MSG_FINAL_NOT_ALLOWED_ON_ABSTRACT.get() );
          }
          else if( setFinal && isStatic( tree ) )
          {
            reportError( tree, MSG_FINAL_NOT_ALLOWED_ON_STATIC.get() );
          }
          else if( setAbstract && !isInterface( classDecl ) && !Modifier.isAbstract( (int)classDecl.getModifiers().flags ) )
          {
            reportError( tree, MSG_ABSTRACT_PROPERTY_IN_NONABSTRACT_CLASS.get() );
          }
          else
          {
            generatedSetter = makeSetter( classDecl, tree, setAbstract, setFinal, setAccess, set != null ? set : var );
            if( generatedSetter == null )
            {
              shouldMakeProperty = true;
            }
          }
        }

        if( shouldMakeProperty )
        {
          if( (generatedGetter != null || generatedSetter != null) &&
            isInterface( classDecl ) && isStatic( tree ) )
          {
            reportError( tree, MSG_INTERFACE_FIELD_BACKED_PROPERTY_NOT_SUPPORTED.get() );
          }
          else
          {
            // add the generated accessors

            if( generatedGetter != null )
            {
              pair.snd.add( generatedGetter );
            }
            if( generatedSetter != null )
            {
              pair.snd.add( generatedSetter );
            }

            removeInitializer( tree, classDecl );
          }
        }
        else
        {
          // remove @var etc. to treat it as a raw field

          ArrayList<JCAnnotation> annos = new ArrayList<>( tree.getModifiers().getAnnotations() );
          annos.remove( var );
          annos.remove( val );
          annos.remove( get );
          annos.remove( set );
          tree.getModifiers().annotations = List.from( annos );
        }
      }
    }

    private void removeInitializer( JCVariableDecl tree, JCClassDecl classDecl )
    {
      if( tree.init != null && isInterface( classDecl ) && !isStatic( tree ) )
      {
        // remove field initializer, it has already been transferred as the return value for default interface getter
        tree.init = null;
      }
    }

    private boolean writeOnlyHasPrivateReadAccess(
      JCVariableDecl tree, JCAnnotation var, JCAnnotation val, JCAnnotation get, JCAnnotation set, TreeMaker make )
    {
      if( set != null && get == null && var == null && val == null )
      {
        // A lone @set property requires a private @get so the class innards can access the property
        JCExpression privateGet = memberAccess( make, get.class.getName() );
        addAnnotations( tree,
          List.of( make.Annotation( privateGet,
            List.of( memberAccess( make, PropOption.class.getName() + ".Private" ) ) ) ) );
        return true;
      }
      return false;
    }

    //  @propgen(name = "foo", 1)
    //  public String getFoo() {
    //    return this.foo;
    //  }
    @SuppressWarnings( "CommentedOutCode" )
    private JCMethodDecl makeGetter( JCClassDecl classDecl, JCVariableDecl propField,
                                     boolean propAbstract, boolean propFinal, PropOption propAccess, JCAnnotation anno )
    {
      Context context = _context;
      TreeMaker make = TreeMaker.instance( context );
      long flags = propField.getModifiers().flags;
      JCAnnotation propgenAnno = makePropGenAnnotation( propField );
      List<JCAnnotation> annos = List.of( propgenAnno );
      JCModifiers access = getGetterSetterModifiers( make, isInterface( classDecl ), propAbstract, propFinal, isStatic( propField ),
        propAccess, (int)flags, annos, propField.pos );
      Name name = getNames().fromString( getGetterName( propField, true ) );
      JCExpression resType = (JCExpression)propField.vartype.clone();
      JCBlock block = null;
      if( !propAbstract )
      {
        JCReturn ret = isInterface( classDecl )
          ? make.Return( propField.init )
          : make.Return( make.Ident( propField.name ).setPos( propField.pos ) );
        block = (JCBlock)make.Block( 0, List.of( ret ) ).setPos( propField.pos );
      }
      JCMethodDecl getter = (JCMethodDecl)make.MethodDef(
        access, name, resType, List.nil(), List.nil(), List.nil(), block, null ).setPos( propField.pos );
      JCMethodDecl existingGetter = findExistingAccessor( propField, classDecl, getter );
      if( existingGetter != null )
      {
        addAnnotations( existingGetter, List.of( propgenAnno ) );
        addAnnotations( existingGetter, getAnnotations( anno, "annos" ) );
        return null;
      }
      else if( isInterface( classDecl ) && isStatic( propField ) && propField.init == null )
      {
        // interface: static non-initialized property MUST provide user-defined getter
        reportError( propField, MSG_MISSING_INTERFACE_STATIC_PROPERTY_ACCESSOR.get(
          classDecl.name, name + "() : " + propField.vartype.toString(), propField.name ) );
      }
      else
      {
        addAnnotations( getter, getAnnotations( anno, "annos" ) );
      }
      return getter;
    }

    //  @propgen(name = "foo", 1)
    //  public Thing setFoo(String value) {
    //    this.foo = value;
    //    return this;
    //  }
    @SuppressWarnings( "CommentedOutCode" )
    private JCMethodDecl makeSetter( JCClassDecl classDecl, JCVariableDecl propField,
                                     boolean propAbstract, boolean propFinal, PropOption propAccess, JCAnnotation anno )
    {
      TreeMaker make = getTreeMaker();
      long flags = propField.getModifiers().flags;
      JCAnnotation propgenAnno = makePropGenAnnotation( propField );
      List<JCAnnotation> annos = List.of( propgenAnno );
      JCModifiers access = getGetterSetterModifiers( make, isInterface( classDecl ), propAbstract, propFinal, isStatic( propField ),
        propAccess, (int)flags, annos, propField.pos );
      Names names = getNames();
      Name name = names.fromString( getSetterName( propField.name ) );
      JCVariableDecl param = (JCVariableDecl)make.VarDef(
        make.Modifiers( FINAL | Flags.PARAMETER ), names.fromString( "$value" ),
        (JCExpression)propField.vartype.clone(), null ).setPos( propField.pos );
      JCExpression resType = make.Type( getSymtab().voidType ).setPos( propField.pos );
      JCExpressionStatement assign = (JCExpressionStatement)make.Exec( make.Assign(
        make.Ident( propField.name ).setPos( propField.pos ),
        make.Ident( names.fromString( "$value" ) ).setPos( propField.pos ) ).setPos( propField.pos ) )
        .setPos( propField.pos );
      JCBlock block = propAbstract ? null : (JCBlock)make.Block( 0, List.of( assign ) ).setPos( propField.pos );
      JCMethodDecl setter = (JCMethodDecl)make.MethodDef(
        access, name, resType, List.nil(), List.of( param ), List.nil(), block, null )
        .setPos( propField.pos );
      JCMethodDecl existingSetter = findExistingAccessor( propField, classDecl, setter );
      if( existingSetter != null )
      {
        addAnnotations( existingSetter, List.of( propgenAnno ) );
        return null;
      }
      else if( isInterface( classDecl ) && isStatic( propField ) && propField.init == null )
      {
        // interface: static non-initialized property MUST provide user-defined setter
        reportError( propField, MSG_MISSING_INTERFACE_STATIC_PROPERTY_ACCESSOR.get(
          classDecl.name, name + "(" + propField.vartype.toString() + ")", propField.name ) );
      }
      else
      {
        addAnnotations( setter, getAnnotations( anno, "annos" ) );
        addAnnotations( param, getAnnotations( anno, "param" ) );
      }
      return setter;
    }

    private JCMethodDecl findExistingAccessor( JCVariableDecl propField, JCClassDecl classDecl, JCMethodDecl accessor )
    {
      outer:
      for( JCTree def : classDecl.defs )
      {
        if( !(def instanceof JCMethodDecl) )
        {
          continue;
        }
        JCMethodDecl tree = (JCMethodDecl)def;
        if( accessor.name == tree.name &&
          accessor.params.length() == tree.params.length() )
        {
          List<JCVariableDecl> accessorParams = accessor.params;
          List<JCVariableDecl> treeParams = tree.params;
          for( int i = 0; i < accessor.params.size(); i++ )
          {
            JCVariableDecl accessorParam = accessorParams.get( i );
            JCVariableDecl treeParam = treeParams.get( i );
            if( !isSameType( tree, propField.getName(), accessorParam.vartype.toString(), treeParam.vartype.toString() ) )
            {
              continue outer;
            }
          }
          // method already exists
          return tree;
        }
      }
      return null;
    }

    private boolean isSameType( JCMethodDecl tree, Name propName, String expected, String found )
    {
      if( expected.equals( found ) )
      {
        return true;
      }
      else if( ghettoErasure( expected ).equals( ghettoErasure( found ) ) )
      {
        // We have to match the erasure of the setter parameter due to Java's generic type erasure, so warn about that
        reportWarning( tree, MSG_SETTER_TYPE_CONFLICT.get( found, propName, expected ) );
        return true;
      }
      return false;
    }

    private String ghettoErasure( String type )
    {
      int iOpen = type.indexOf( '<' );
      if( iOpen < 0 )
      {
        return type;
      }
      String erasedType = type.substring( 0, iOpen );
      int iClose = type.lastIndexOf( '>' );
      if( iClose < 0 )
      {
        return erasedType;
      }
      if( iClose < type.length() - 1 )
      {
        erasedType += type.substring( iClose + 1 );
        if( !erasedType.endsWith( "[]" ) )
        {
          throw new IllegalStateException( "Expecting an array type" );
        }
      }
      return erasedType;
    }

    private void addAnnotations( JCMethodDecl accessor, List<JCAnnotation> propgenAnno )
    {
      ArrayList<JCAnnotation> newAnnos = new ArrayList<>( accessor.getModifiers().annotations );
      newAnnos.addAll( propgenAnno );
      accessor.getModifiers().annotations = List.from( newAnnos );
    }

    private void addAnnotations( JCVariableDecl varDecl, List<JCAnnotation> propgenAnno )
    {
      ArrayList<JCAnnotation> newAnnos = new ArrayList<>( varDecl.getModifiers().annotations );
      newAnnos.addAll( propgenAnno );
      varDecl.getModifiers().annotations = List.from( newAnnos );
    }

    private List<JCAnnotation> getAnnotations( JCAnnotation anno, String target )
    {
      for( JCExpression arg : anno.args )
      {
        if( arg instanceof JCAssign )
        {
          JCAssign assign = (JCAssign)arg;
          if( assign.lhs.toString().equals( target ) )
          {
            if( assign.rhs instanceof JCAnnotation )
            {
              return List.of( (JCAnnotation)assign.rhs );
            }
            else if( assign.rhs instanceof JCNewArray )
            {
              //noinspection unchecked
              return List.from( (List)((JCNewArray)assign.rhs).elems );
            }
          }
        }
      }
      return List.nil();
    }

    private JCModifiers getGetterSetterModifiers( TreeMaker make, boolean isInterface,
                                                  boolean propAbstract, boolean propFinal, boolean propStatic,
                                                  PropOption propAccess, long flags, List<JCAnnotation> annos, int pos )
    {
      int iflags = (int)flags;
      long access = propAccess == null
        ? isPublic( iflags ) ? PUBLIC : isProtected( iflags ) ? PROTECTED : isPrivate( iflags ) ? PRIVATE : 0
        : propAccess.getModifier();
      if( isInterface && !propAbstract && !propStatic )
      {
        access |= Flags.DEFAULT;
      }
      access |= (propAbstract ? ABSTRACT : 0);
      access |= (propFinal ? FINAL : 0);
      access |= (propStatic ? STATIC : 0);
      return (JCModifiers)make.Modifiers( access, annos ).setPos( pos );
    }

    private JCAnnotation makePropGenAnnotation( JCVariableDecl field )
    {
      TreeMaker make = TreeMaker.instance( getContext() );
      Names names = Names.instance( getContext() );

      ArrayList<JCAssign> args = new ArrayList<>();
      args.add( make.Assign( make.Ident( names.fromString( "name" ) ), make.Literal( field.name.toString() ) ) );
      args.add( make.Assign( make.Ident( names.fromString( "flags" ) ), make.Literal( field.getModifiers().flags ) ) );
      maybeAddAnnotation( field, args, var.class );
      maybeAddAnnotation( field, args, val.class );
      maybeAddAnnotation( field, args, get.class );
      maybeAddAnnotation( field, args, set.class );
      maybeAddAnnotation( field, args, Abstract.class );
      maybeAddAnnotation( field, args, Final.class );
      JCExpression propgenType = memberAccess( make, propgen.class.getName() );
      return make.Annotation( propgenType, List.from( args ) );
    }

    private JCAnnotation makeStaticAnnotation()
    {
      TreeMaker make = TreeMaker.instance( getContext() );
      JCExpression staticAnno = memberAccess( make, Static.class.getName() );
      return make.Annotation( staticAnno, List.nil() );
    }

    private void maybeAddAnnotation( JCVariableDecl field, ArrayList<JCAssign> args, Class<? extends Annotation> cls )
    {
      TreeMaker make = TreeMaker.instance( getContext() );
      Names names = Names.instance( getContext() );

      for( JCAnnotation anno : field.getModifiers().getAnnotations() )
      {
        if( cls.getSimpleName().equals( anno.annotationType.toString() ) ||
          cls.getTypeName().equals( anno.annotationType.toString() ) )
        {
          args.add( make.Assign( make.Ident( names.fromString( cls.getSimpleName() ) ), anno ) );
        }
      }
    }

    private JCTree.JCExpression memberAccess( TreeMaker make, String path )
    {
      return memberAccess( make, path.split( "\\." ) );
    }

    private JCTree.JCExpression memberAccess( TreeMaker make, String... components )
    {
      Names names = Names.instance( getContext() );
      JCTree.JCExpression expr = make.Ident( names.fromString( ( components[0] ) ) );
      for( int i = 1; i < components.length; i++ )
      {
        expr = make.Select( expr, names.fromString( components[i] ) );
      }
      return expr;
    }

    // does the accessor method have weaker access than the var field?
    private boolean isWeakerAccess( PropOption accessorOpt, int propAccess )
    {
      if( accessorOpt == null )
      {
        return false;
      }
      int accessorAccess = accessorOpt.getModifier();
      return accessorAccess == PUBLIC && propAccess != PUBLIC ||
        accessorAccess == PROTECTED && (propAccess == 0 || propAccess == PRIVATE) ||
        accessorAccess == 0 && propAccess == PRIVATE;
    }
  }

  // - Remove FINAL modifier from property fields in interfaces to enable assignment
  // (note these fields do not exist in bytecode)
  // - verify property and methods agree
  // - verify property override
  class Enter_Finish extends TreeTranslator
  {
    private final Stack<JCClassDecl> _classes = new Stack<>();

    @Override
    public void visitClassDef( JCClassDecl classDecl )
    {
      _classes.push( classDecl );
      try
      {
        super.visitClassDef( classDecl );

        if( classDecl.sym != null )
        {
          // perform property inference after Enter stage is done (first thing in Analyze_Start)
          _inferLater.add( classDecl.sym );
        }
      }
      finally
      {
        _classes.pop();
      }
    }

    @Override
    public void visitVarDef( JCVariableDecl tree )
    {
      super.visitVarDef( tree );

      if( !isPropertyField( tree.sym ) )
      {
        return;
      }

      if( getAnnotationMirror( tree.sym, enter_finish.class ) != null )
      {
        // already processed, probably an annotation processing round
        return;
      }
      addAnnotation( tree.sym, enter_finish.class );

      verifyPropertyMethodsAgree( tree );

      verifyPropertyOverride( tree );

      JCClassDecl cls = _classes.peek();
      if( isInterface( cls ) )
      {
        // Remove FINAL modifier from property fields in interfaces to enable assignment
        // (note these fields do not exist in bytecode)
        tree.sym.flags_field &= ~FINAL;
        // Remove STATIC modifier too since the fake property field needs to be able to
        // use the class' generic type params e.g., interface $foo<T> { @val T myProp; }
        tree.sym.flags_field &= ~STATIC;
      }
    }

    private void verifyPropertyOverride( JCVariableDecl tree )
    {
      Names names = Names.instance( _context );

      boolean readableProperty = isReadableProperty( tree.sym );
      boolean writableProperty = isWritableProperty( tree.sym );

      JCClassDecl cls = _classes.peek();
      JCAnnotation override = getAnnotation( tree, override.class );
      if( override != null )
      {
        if( !isInterface( cls ) && tree.sym.isStatic() )
        {
          reportError( tree, PropIssueMsg.MSG_DOES_NOT_OVERRIDE_ANYTHING.get( tree.name ) );
        }
        else if( readableProperty )
        {
          MethodSymbol superReadable = getSuperReadable( tree, names );
          if( superReadable == null )
          {
            if( !writableProperty )
            {
              reportError( tree, PropIssueMsg.MSG_DOES_NOT_OVERRIDE_ANYTHING.get( tree.name ) );
            }
            else
            {
              MethodSymbol superWritable = getSuperWritable( tree, names );
              if( superWritable == null )
              {
                reportError( tree, PropIssueMsg.MSG_DOES_NOT_OVERRIDE_ANYTHING.get( tree.name ) );
              }
              else if( superWritable.isStatic() )
              {
                reportError( tree, MSG_CANNOT_OVERRIDE_STATIC.get( tree.name, superWritable.name ) );
              }
            }
          }
          else if( superReadable.isStatic() )
          {
            reportError( tree, MSG_CANNOT_OVERRIDE_STATIC.get( tree.name, superReadable.name ) );
          }
          else
          {
            Types types = Types.instance( getContext() );
            Type getterReturnType = types.memberType( tree.sym.enclClass().type, superReadable ).getReturnType();
            if( !types.isCastable( getterReturnType, tree.sym.type ) )
            {
              reportError( tree, MSG_PROPERTY_CLASH_RETURN.get( tree.name, tree.sym.enclClass().className(), superReadable.enclClass().className() ) );
            }
          }
        }
        else if( writableProperty )
        {
          MethodSymbol superWritable = getSuperWritable( tree, names );
          if( superWritable == null )
          {
            reportError( tree, PropIssueMsg.MSG_DOES_NOT_OVERRIDE_ANYTHING.get( tree.name ) );
          }
          else if( superWritable.isStatic() )
          {
            reportError( tree, MSG_CANNOT_OVERRIDE_STATIC.get( tree.name, superWritable.name ) );
          }
        }
      }
      else if( isInterface( cls ) || !tree.sym.isStatic() )
      {
        if( readableProperty )
        {
          MethodSymbol superReadable = getSuperReadable( tree, names );
          if( superReadable != null )
          {
            if( superReadable.isStatic() )
            {
              reportError( tree, MSG_CANNOT_OVERRIDE_STATIC.get( tree.name, superReadable.name ) );
            }
            else
            {
              reportError( tree, PropIssueMsg.MSG_MISSING_OVERRIDE.get( tree.name ) );
            }
            return;
          }
        }

        if( writableProperty )
        {
          MethodSymbol superWritable = getSuperWritable( tree, names );
          if( superWritable != null )
          {
            if( superWritable.isStatic() )
            {
              reportError( tree, MSG_CANNOT_OVERRIDE_STATIC.get( tree.name, superWritable.name ) );
            }
            else
            {
              reportError( tree, PropIssueMsg.MSG_MISSING_OVERRIDE.get( tree.name ) );
            }
          }
        }
      }
    }

    private MethodSymbol getSuperWritable( JCVariableDecl tree, Names names )
    {
      Name setterName = names.fromString( getSetterName( tree.sym.name ) );
      Types types = Types.instance( _javacTask.getContext() );
      return checkAncestry( (TypeSymbol)tree.sym.owner, superSym -> {
        for( Symbol member : IDynamicJdk.instance().getMembersByName( (ClassSymbol)superSym, setterName ) )
        {
          if( member instanceof MethodSymbol && (!superSym.isInterface() || !member.isStatic()) &&
            ((MethodSymbol)member).params().size() == 1 )
          {
            Type setterParamType = ((Type.MethodType)types.memberType( tree.sym.enclClass().type, member )).argtypes.get( 0 );
            if( types.isSameType( tree.sym.type, setterParamType ) )
            {
              return (MethodSymbol)member;
            }
          }
        }
        return null;
      } );
    }

    private MethodSymbol getSuperReadable( JCVariableDecl tree, Names names )
    {
      Name getterName = names.fromString( getGetterName( tree.sym, true ) );
      return checkAncestry( (TypeSymbol)tree.sym.owner, superSym -> {
        for( Symbol member : IDynamicJdk.instance().getMembersByName( (ClassSymbol)superSym, getterName ) )
        {
          if( member instanceof MethodSymbol && (!superSym.isInterface() || !member.isStatic()) &&
            ((MethodSymbol)member).params().isEmpty() )
          {
// let caller determine when to detect clashes
//            Type getterReturnType = types.memberType( tree.sym.enclClass().type, member ).getReturnType();
//            if( types.isCastable( getterReturnType, tree.sym.type ) )
//            {
              return (MethodSymbol)member;
//            }
          }
        }
        return null;
      } );
    }

    private MethodSymbol checkAncestry( TypeSymbol ts, Function<Symbol, MethodSymbol> check )
    {
      if( !(ts instanceof ClassSymbol) )
      {
        return null;
      }

      ClassSymbol sym = (ClassSymbol)ts;

      Type superclass = sym.getSuperclass();
      if( superclass != null && superclass.tsym != null )
      {
        MethodSymbol method = check.apply( superclass.tsym );
        if( method != null )
        {
          return method;
        }
        method = checkAncestry( superclass.tsym, check );
        if( method != null )
        {
          return method;
        }
      }
      for( Type iface : sym.getInterfaces() )
      {
        MethodSymbol method = check.apply( iface.tsym );
        if( method != null )
        {
          return method;
        }
        method = checkAncestry( iface.tsym, check );
        if( method != null )
        {
          return method;
        }
      }
      return null;
    }

    private void verifyPropertyMethodsAgree( JCVariableDecl varDecl )
    {
      JCAnnotation var = getAnnotation( varDecl, var.class );
      JCAnnotation val = getAnnotation( varDecl, val.class );
      JCAnnotation get = getAnnotation( varDecl, get.class );
      JCAnnotation set = getAnnotation( varDecl, set.class );

      if( var == null && val == null && get == null && set == null )
      {
        // not a property field
        throw new IllegalStateException();
      }

      verifyGetter( varDecl, var, val, get );
      verifySetter( varDecl, var, set );
    }

    private void verifyGetter( JCVariableDecl varDecl, JCAnnotation var, JCAnnotation val, JCAnnotation get )
    {
      MethodSymbol getMethod = resolveGetMethod( varDecl.sym.owner.type, varDecl.sym );
      if( var != null || val != null || get != null )
      {
        // Property is defined to have 'get' access
        //

        JCClassDecl classDecl = _classes.peek();

        // check that the method and property are both static/non-static, otherwise issue compiler error
        getMethod = checkStatic( classDecl, varDecl, varDecl.sym, getMethod );
        if( getMethod == null )
        {
          return;
        }

        List<JCExpression> args = get == null ? val == null ? var.args : val.args : get.args;
        boolean getAbstract = isAbstract( classDecl, varDecl ) || hasOption( args, PropOption.Abstract );
        boolean getFinal = getAnnotation( varDecl, Final.class ) != null || hasOption( args, PropOption.Final );
        PropOption getAccess = getAccess( classDecl, args );

        if( getAbstract != Modifier.isAbstract( (int)getMethod.flags() ) )
        {
          if( classDecl.getKind() != Tree.Kind.INTERFACE )
          {
            reportError( varDecl, MSG_PROPERTY_METHOD_CONFLICT.get(
              varDecl.sym.flatName(), getMethod.flatName(), "Abstract" ) );
          }
        }

        if( getFinal != Modifier.isFinal( (int)getMethod.flags() ) )
        {
          reportError( varDecl, MSG_PROPERTY_METHOD_CONFLICT.get(
            varDecl.sym.flatName(), getMethod.flatName(), "Final" ) );
        }

        int accessModifier = getAccess == null
          ? getAccess( classDecl, (int)varDecl.getModifiers().flags )
          : getAccess.getModifier();

        if( (getMethod.flags() & accessModifier) != accessModifier )
        {
          reportError( varDecl, MSG_PROPERTY_METHOD_CONFLICT.get( varDecl.sym.flatName(),
            getMethod.flatName(), PropOption.fromModifier( accessModifier ).name() ) );
        }
      }
      else if( getMethod != null ) // just @set
      {
        if( getMethod.owner == varDecl.sym.owner )
        {
          reportError( varDecl, MSG_GETTER_DEFINED_FOR_WRITEONLY.get(
            getMethod.flatName(), varDecl.sym.flatName() ) );
        }
        else
        {
          reportError( varDecl, PropIssueMsg.MSG_WRITEONLY_CANNOT_OVERRIDE_READABLE.get(
            getMethod.flatName(), varDecl.sym.flatName() ) );
        }
      }
    }

    private void verifySetter( JCVariableDecl varDecl, JCAnnotation var, JCAnnotation set )
    {
      JCClassDecl classDecl = _classes.peek();

      MethodSymbol setMethod = resolveSetMethod( varDecl.sym.owner.type, varDecl.sym,
        Types.instance( _context ) );

      if( var != null || set != null )
      {
        // Property is defined to have 'set' access
        //

        if( setMethod != null )
        {
          // check that the method and property are both static/non-static, otherwise issue compiler error
          setMethod = checkStatic( classDecl, varDecl, varDecl.sym, setMethod );
        }

        if( setMethod == null )
        {
          return;
        }

        List<JCExpression> args = set == null ? var.args : set.args;
        boolean setAbstract = isAbstract( classDecl, varDecl ) || hasOption( args, PropOption.Abstract );
        boolean setFinal = getAnnotation( varDecl, Final.class ) != null || hasOption( args, PropOption.Final );
        PropOption setAccess = getAccess( classDecl, args );
        boolean setGenerated = getAnnotation( varDecl, propgen.class ) != null;

        if( setAbstract != Modifier.isAbstract( (int)setMethod.flags() ) )
        {
          if( classDecl.getKind() != Tree.Kind.INTERFACE )
          {
            reportError( varDecl, MSG_PROPERTY_METHOD_CONFLICT.get(
              varDecl.sym.flatName(), setMethod.flatName(), "Abstract" ) );
          }
        }

        if( setFinal && isInterface( classDecl ) )
        {
          reportError( varDecl, MSG_FINAL_NOT_ALLOWED_ON_ABSTRACT.get() );
        }

        if( setFinal != Modifier.isFinal( (int)setMethod.flags() ) )
        {
          if( setGenerated )
          {
            throw new IllegalStateException( "generated method should match property" );
          }

          reportError( varDecl, MSG_PROPERTY_METHOD_CONFLICT.get(
            varDecl.sym.flatName(), setMethod.flatName(), "Final" ) );
        }

        int accessModifier = setAccess == null
          ? getAccess( classDecl, (int)varDecl.getModifiers().flags )
          : setAccess.getModifier();

        if( (setMethod.flags() & accessModifier) != accessModifier )
        {
          if( setGenerated )
          {
            throw new IllegalStateException( "generated method should match property" );
          }

          reportError( varDecl, MSG_PROPERTY_METHOD_CONFLICT.get( varDecl.sym.flatName(),
            setMethod.flatName(), PropOption.fromModifier( accessModifier ).name() ) );
        }
      }
      else if( setMethod != null ) // just @set
      {
        if( setMethod.owner == varDecl.sym.owner )
        {
          reportError( varDecl, MSG_SETTER_DEFINED_FOR_READONLY.get(
            setMethod.flatName(), varDecl.sym.flatName() ) );
        }
        else
        {
          reportError( varDecl, MSG_READONLY_CANNOT_OVERRIDE_WRITABLE.get(
            setMethod.flatName(), varDecl.sym.flatName() ) );
        }
      }
    }

    private MethodSymbol checkStatic( JCClassDecl classDecl, JCVariableDecl propDecl, Symbol field, MethodSymbol method )
    {
      if( method == null )
      {
        return null;
      }

      boolean isInterface = isInterface( classDecl );
      boolean isPropStatic = isInterface
        ? ((int)propDecl.getModifiers().flags & STATIC) != 0
        : ((int)field.flags_field & STATIC) != 0;
      boolean isMethodStatic = ((int)method.flags_field & STATIC) != 0;
      if( isPropStatic != isMethodStatic )
      {
        if( isMethodStatic )
        {
          reportError( propDecl, MSG_STATIC_MISMATCH.get( method.name, field.name ) );
        }
        else
        {
          reportError( propDecl, MSG_NONSTATIC_MISMATCH.get( method.name, field.name ) );
        }
        method = null;
      }
      return method;
    }
  }

  // Recursively infer properties of source-based class symbols gathered during Enter_Finish
  //
  class Analyze_Start extends TreeTranslator
  {
    private final Set<ClassSymbol> _visited = new HashSet<>();
    // stack of enclosing classes during the tree walk, used to resolve the receiver type of a method reference
    // (e.g. Person in Person::name) before javac has attributed the qualifier expression
    private final Stack<JCClassDecl> _currentClasses = new Stack<>();

    @Override
    public void visitClassDef( JCClassDecl classDecl )
    {
      _currentClasses.push( classDecl );
      try
      {
        super.visitClassDef( classDecl );
      }
      finally
      {
        _currentClasses.pop();
      }
      inferProperties();
    }

    /**
     * Rewrite a method reference that targets a readable property so that it references the generated getter
     * method instead of the property name, e.g. {@code Person::name} becomes {@code Person::getName}.
     * <p>
     * This runs at the start of the ANALYZE phase, before javac attributes method bodies. Rewriting the reference
     * name here lets javac resolve {@code Person::getName} as a normal unbound method reference and infer the
     * target functional interface type (e.g. {@code Function<Person,String>}) correctly. Without this, javac
     * cannot attribute {@code Person::name} (there is no {@code name()} method), which leaves the enclosing
     * invocation with a broken type and cascades into errors for any chained references, e.g.
     * {@code Optional.of(p).map( Person::name ).map(String::trim)} would fail to attribute {@code String::trim}
     * because the receiver type of the outer {@code map} call is unresolved.
     * <p>
     * Only unbound references of the form {@code Type::prop} are rewritten (these are always getter-style
     * references). Bound references such as {@code p::age} and writable-only properties are left for the
     * lambda-based conversion in {@code Analyze_Finish#visitReference}.
     */
    @Override
    public void visitReference( JCMemberReference tree )
    {
      super.visitReference( tree );

      // resolve the receiver class. At the start of ANALYZE the qualifier has not been attributed, so this resolves
      // the qualifier by name (e.g. Person in Person::name). A bound reference such as p::age has a variable as its
      // qualifier, which cannot be resolved to a class by name, so it is left for the lambda conversion in
      // Analyze_Finish (which handles both getter and setter semantics).
      ClassSymbol receiverClass = resolveMethodRefReceiverClass( tree );
      if( receiverClass == null )
      {
        return;
      }

      VarSymbol propField = findPropertyField( receiverClass, tree.name );
      if( propField == null || !isReadableProperty( propField ) )
      {
        return;
      }

      // don't rewrite if there is a real method with the property's name, since the reference should resolve to it
      if( hasMethodNamed( receiverClass, tree.name ) )
      {
        return;
      }

      MethodSymbol getMethod = resolveGetMethod( receiverClass.type, propField );
      if( getMethod == null )
      {
        return;
      }

      // rewrite Person::name ==> Person::getName so javac can attribute it as a normal method reference
      tree.name = getMethod.name;
    }

    /**
     * Resolve the receiver class of a method reference, e.g. {@code Person} in {@code Person::name}. At the start
     * of the ANALYZE phase the qualifier expression has not been attributed yet (its symbol and type are null), so
     * the type is resolved from the qualifier's symbol/type when available, falling back to looking the type up by
     * name in the scope of the enclosing class (its members, supertypes, and package).
     */
    private ClassSymbol resolveMethodRefReceiverClass( JCMemberReference tree )
    {
      JCExpression expr = tree.expr;

      // the qualifier's resolved symbol, if it has been resolved (e.g. during Enter)
      Symbol sym = null;
      if( expr instanceof JCIdent )
      {
        sym = ((JCIdent)expr).sym;
      }
      else if( expr instanceof JCFieldAccess )
      {
        sym = ((JCFieldAccess)expr).sym;
      }
      if( sym instanceof ClassSymbol )
      {
        return (ClassSymbol)sym;
      }

      // the qualifier's type, if it has been attributed
      Type exprType = expr.type;
      if( exprType != null && exprType.tsym instanceof ClassSymbol )
      {
        return (ClassSymbol)exprType.tsym;
      }

      // the qualifier has not been attributed yet, resolve it by name in the scope of the enclosing class
      return resolveTypeByName( expr );
    }

    /**
     * Resolve a qualifier expression that names a type (e.g. {@code Person} or {@code Outer.Inner}) to its class
     * symbol by looking the name up in the scope of the enclosing class: first its members (for nested classes),
     * then its package (for same-package classes). Returns null if the name cannot be resolved.
     */
    private ClassSymbol resolveTypeByName( JCExpression expr )
    {
      String typeName = expr.toString();
      if( typeName.isEmpty() )
      {
        return null;
      }

      JCClassDecl currentClass = _currentClasses.isEmpty() ? null : _currentClasses.peek();
      if( currentClass == null || currentClass.sym == null )
      {
        return null;
      }

      // a simple name, e.g. Person -- look it up as a member of the enclosing class, then in its package
      if( !typeName.contains( "." ) )
      {
        Name name = getNames().fromString( typeName );

        // member of the enclosing class (e.g. a nested class)
        ClassSymbol member = findClassMember( currentClass.sym, name );
        if( member != null )
        {
          return member;
        }

        // a class in the same package as the enclosing class. Resolve it by fully-qualified name via the
        // version-safe IDynamicJdk.getTypeElement, rather than reaching into javac's internal package Scope
        // (PackageSymbol.members()), which is not a stable cross-version entry point.
        Symbol.PackageSymbol packageSymbol = currentClass.sym.packge();
        if( packageSymbol != null )
        {
          // an unnamed package has an empty qualified name, in which case the simple name is the FQN
          String pkgName = packageSymbol.getQualifiedName().toString();
          String fqn = pkgName.isEmpty() ? typeName : pkgName + "." + typeName;
          ClassSymbol classSym = IDynamicJdk.instance().getTypeElement( _context, getCompilationUnit(), fqn );
          if( classSym != null )
          {
            return classSym;
          }
        }
        return null;
      }

      // a qualified name, e.g. Outer.Inner or pkg.Outer.Inner -- resolve the leftmost simple name, then walk the
      // remaining components as nested members
      int dot = typeName.indexOf( '.' );
      ClassSymbol result = resolveTypeByName( makeIdent( typeName.substring( 0, dot ) ) );
      if( result == null )
      {
        return null;
      }
      String remaining = typeName.substring( dot + 1 );
      while( !remaining.isEmpty() )
      {
        int nextDot = remaining.indexOf( '.' );
        String component = nextDot < 0 ? remaining : remaining.substring( 0, nextDot );
        ClassSymbol nested = findClassMember( result, getNames().fromString( component ) );
        if( nested == null )
        {
          return null;
        }
        result = nested;
        remaining = nextDot < 0 ? "" : remaining.substring( nextDot + 1 );
      }
      return result;
    }

    private JCIdent makeIdent( String name )
    {
      return getTreeMaker().Ident( getNames().fromString( name ) );
    }

    /**
     * Find a nested class member with the given name in the given class, searching its members and those of its
     * supertypes.
     */
    private ClassSymbol findClassMember( ClassSymbol classSym, Name name )
    {
      for( Symbol member : IDynamicJdk.instance().getMembersByName( classSym, name ) )
      {
        if( member instanceof ClassSymbol )
        {
          return (ClassSymbol)member;
        }
      }
      return null;
    }

    private void inferProperties()
    {
      if( _inferLater.isEmpty() )
      {
        return;
      }

      for( ClassSymbol classSym : new HashSet<>( _inferLater ) )
      {
        inferProperties( classSym );
      }
    }

    private void inferProperties( TypeSymbol tsym )
    {
      if( !(tsym instanceof ClassSymbol) )
      {
        return;
      }

      ClassSymbol classSym = (ClassSymbol)tsym;

      if( _visited.contains( classSym ) )
      {
        return;
      }
      _visited.add( classSym );

      Type superclass = classSym.getSuperclass();
      if( superclass instanceof Type.ClassType )
      {
        inferProperties( superclass.tsym );
      }
      classSym.getInterfaces().forEach( iface -> inferProperties( iface.tsym ) );

      _propInference.inferProperties( classSym );
      _inferLater.remove( classSym );
    }
  }

  // Replace field refs with getter/setter calls:
  //
  // foo.bar          ==>  foo.getBar()
  // bar              ==>  this.getBar()
  // foo.bar = value  ==>  foo.setBar(value)
  // bar = value      ==>  this.setBar(value)
  //
  class Analyze_Finish extends TreeTranslator
  {
    private final Stack<JCVariableDecl> _propDefs = new Stack<>();
    private final Stack<JCMethodDecl> _methodDefs = new Stack<>();
    private final Stack<Pair<JCClassDecl, Set<VarSymbol>>> _backingSymbols = new Stack<>();

    @Override
    public void visitClassDef( JCClassDecl classDecl )
    {
      _backingSymbols.push( new Pair<>( classDecl, new HashSet<>() ) );
      try
      {
        super.visitClassDef( classDecl );
        _backingMap.computeIfAbsent( classDecl.sym, e -> new HashSet<>() )
          .addAll( _backingSymbols.peek().snd );
      }
      finally
      {
        _backingSymbols.pop();
      }
    }

    @Override
    public void visitVarDef( JCVariableDecl tree )
    {
      boolean isProp = isPropertyField( tree.sym );
      if( isProp )
      {
        _propDefs.push( tree );
      }
      try
      {
        super.visitVarDef( tree );
      }
      finally
      {
        if( isProp )
        {
          _propDefs.pop();
        }
      }
    }

    @Override
    public void visitMethodDef( JCMethodDecl tree )
    {
      _methodDefs.push( tree );
      try
      {
        super.visitMethodDef( tree );
      }
      finally
      {
        _methodDefs.pop();
      }
    }

    @Override
    public void visitSelect( JCFieldAccess tree )
    {
      super.visitSelect( tree );

      JCClassDecl classDecl = _backingSymbols.peek().fst;
      if( !isPropertyField( tree.sym ) || keepRefToField( tree, tree.sym, classDecl ) )
      {
        return;
      }

      // don't process here if the field access is an l-value
      //
      Tree parent = getParent( tree );
      if( parent instanceof JCTree.JCAssign && ((JCTree.JCAssign)parent).lhs == tree )
      {
        return;
      }
      if( parent instanceof JCTree.JCAssignOp && ((JCTree.JCAssignOp)parent).lhs == tree )
      {
        return;
      }
      if( parent instanceof JCTree.JCUnary )
      {
        switch( ((JCTree.JCUnary)parent).getTag() )
        {
          case POSTDEC:
          case POSTINC:
          case PREDEC:
          case PREINC:
            return;
        }
      }
      result = replaceWithGetter( tree );
    }

    public JCExpression replaceWithGetter( JCFieldAccess tree )
    {
      // replace foo.bar with foo.getBar()
      //
      MethodSymbol getMethod = isReadableProperty( tree.sym )
        ? resolveGetMethod( tree.selected.type, tree.sym )
        : null;

      if( getMethod != null )
      {
        JCMethodDecl methodDecl =_methodDefs.isEmpty() ? null : _methodDefs.peek();
        if( methodDecl != null && methodDecl.sym == getMethod )
        {
          // don't rewrite with getter inside the getter
          _backingSymbols.peek().snd.add( (VarSymbol)tree.sym );
          return tree;
        }

        if( !verifyAccess( tree, tree.sym, getMethod, "Read" ) )
        {
          // the getter is not accessible from the use site
          return tree;
        }

        TreeMaker make = getTreeMaker();

        JCMethodInvocation methodCall;
        JCExpression receiver = tree.selected;
        methodCall = make.Apply( List.nil(), IDynamicJdk.instance().Select( make, receiver, getMethod ), List.nil() );
        methodCall = configMethod( tree, getMethod, methodCall );

        return methodCall;
      }
      else
      {
        reportError( tree, MSG_CANNOT_ACCESS_WRITEONLY_PROPERTY.get( tree.sym.flatName() ) );
      }
      return tree;
    }

    @Override
    public void visitIdent( JCIdent tree )
    {
      super.visitIdent( tree );

      JCClassDecl classDecl = _backingSymbols.peek().fst;
      if( !isPropertyField( tree.sym ) || keepRefToField( tree, tree.sym, classDecl ) )
      {
        return;
      }

      // don't process here if ident is an l-value
      //
      Tree parent = getParent( tree );
      if( parent instanceof JCTree.JCAssign && ((JCTree.JCAssign)parent).lhs == tree )
      {
        return;
      }
      if( parent instanceof JCTree.JCAssignOp && ((JCTree.JCAssignOp)parent).lhs == tree )
      {
        return;
      }
      if( parent instanceof JCTree.JCUnary )
      {
        switch( ((JCTree.JCUnary)parent).getTag() )
        {
          case POSTDEC:
          case POSTINC:
          case PREDEC:
          case PREINC:
            return;
        }
      }
      result = replaceWithGetter( tree );
    }

    private JCExpression replaceWithGetter( JCIdent tree )
    {
      // replace bar with this.getBar()
      //
      MethodSymbol getMethod = isReadableProperty( tree.sym )
        ? resolveGetMethod( _backingSymbols.peek().fst.type, tree.sym )
        : null;
      if( getMethod != null )
      {
        JCMethodDecl methodDecl = _methodDefs.isEmpty() ? null : _methodDefs.peek();
        if( methodDecl != null && (methodDecl.sym == getMethod || overrides( methodDecl.sym, getMethod )) )
        {
          // - don't rewrite with getter inside the getter
          // - backing symbol required, add to set of backing symbols
          _backingSymbols.peek().snd.add( (VarSymbol)tree.sym );

          if( !_methodDefs.isEmpty() && _methodDefs.peek().sym.isDefault() )
          {
            // Cannot reference property in default interface accessor
            reportError( tree, MSG_PROPERTY_IS_ABSTRACT.get( tree.sym.flatName() ) );
          }

          return tree;
        }

        if( !verifyAccess( tree, tree.sym, getMethod, "Read" ) )
        {
          // the getter is not accessible from the use site
          return tree;
        }

        TreeMaker make = getTreeMaker();

        JCMethodInvocation methodCall;
        Attribute.Compound staticAnno = getAnnotationMirror( tree.sym, Static.class );
        boolean isStatic = tree.sym.owner.type.isInterface() ? staticAnno != null : tree.sym.isStatic();
        JCExpression receiver;
        if( isStatic )
        {
          // method is static
          receiver = make.Type( tree.sym.owner.type );
        }
        else
        {
          // method is non-static
          Type thisType = _backingSymbols.peek().fst.type;
          if( getTypes().isSubtype( getTypes().erasure( thisType ), getTypes().erasure( getMethod.owner.type ) ) )
          {
            // method is on this or super type
            receiver = make.This( _backingSymbols.peek().fst.type ).setPos( tree.pos );
          }
          else
          {
            // method is on enclosing type, like OuterType.this.getFoo()
            receiver = make.QualThis( getMethod.owner.type ).setPos( tree.pos );
          }
        }
        methodCall = make.Apply( List.nil(), IDynamicJdk.instance().Select( make, receiver, getMethod ).setPos( tree.pos ), List.nil() );
        methodCall = configMethod( tree, getMethod, methodCall );

        return methodCall;
      }
      else
      {
        reportError( tree, MSG_CANNOT_ACCESS_WRITEONLY_PROPERTY.get( tree.sym.flatName() ) );
      }
      return tree;
    }

    /**
     * Convert a property method reference that could not be renamed to a real accessor into an equivalent lambda.
     * <p>
     * Unbound getter references ({@code Person::name}) are already rewritten to the generated getter
     * ({@code Person::getName}) in {@code Analyze_Start#visitReference}, so they never reach here. This handles the
     * remaining cases that cannot be expressed as a simple rename:
     * <ul>
     *   <li>bound references such as {@code p::age}, whose qualifier is a variable rather than a type</li>
     *   <li>writable-only properties, which have no getter to rename to</li>
     * </ul>
     * For these, the reference is replaced with a lambda that invokes the getter or setter, e.g.
     * <pre>
     *   Person::name   ==>   ( p ) -> p.getName()      // getter
     *   p::age         ==>   ( v ) -> p.setAge( v )   // setter
     * </pre>
     * This runs in ANALYZE:finished, before the DESUGAR phase, so the lambda is processed normally by
     * {@code LambdaToMethod} rather than the unattributed method reference (which would crash desugaring).
     */
    @Override
    public void visitReference( JCMemberReference tree )
    {
      super.visitReference( tree );

      Type receiverType = getMethodRefReceiverType( tree );
      if( receiverType == null || !(receiverType.tsym instanceof ClassSymbol) )
      {
        return;
      }

      // find the property field referenced by the method reference, e.g. `name` in Person::name
      VarSymbol propField = findPropertyField( (ClassSymbol)receiverType.tsym, tree.name );
      if( propField == null )
      {
        return;
      }

      // Determine the target functional interface type from the context in which the method reference appears,
      // e.g. Function<Person,String> for Optional.map, ToIntFunction<Person> for Stream.mapToInt, IntConsumer for
      // IntStream.forEach. This is needed because javac cannot attribute a method reference to a property (there is
      // no method named after the property), so it leaves the reference's type as an error type.
      Type rawTargetType = getMethodRefTargetType( tree );
      if( rawTargetType == null )
      {
        return;
      }

      // Resolve the functional interface's single abstract method. Its signature determines whether the property is
      // being read (getter) or written (setter):
      //   - getter: the FI method takes the receiver as its (single) argument and returns the property type,
      //             e.g. Function<Person,String>.apply(Person) -> String
      //   - setter: the FI method takes the property type as its (single) argument and returns void,
      //             e.g. IntConsumer.accept(int) -> void
      MethodSymbol fiMethod = findFunctionalInterfaceMethod( rawTargetType );
      if( fiMethod == null )
      {
        return;
      }

      Types types = getTypes();
      Type.MethodType fiType = (Type.MethodType)types.memberType( fiMethod.owner.type, fiMethod );
      List<Type> fiArgtypes = fiType.argtypes;
      if( fiArgtypes.size() != 1 )
      {
        // a property method reference has a single input (the receiver or the assigned value)
        return;
      }

      Type propType = types.memberType( receiverType, propField );
      boolean fiReturnsVoid = fiType.getReturnType().getTag() == TypeTag.VOID;

      JCClassDecl classDecl = _backingSymbols.isEmpty() ? null : _backingSymbols.peek().fst;
      Symbol owner = classDecl == null ? null : classDecl.sym;

      MethodSymbol getMethod = isReadableProperty( propField ) ? resolveGetMethod( receiverType, propField ) : null;
      MethodSymbol setMethod = isWritableProperty( propField ) ? resolveSetMethod( receiverType, propField, types ) : null;

      // Resolve the target type's type variables (e.g. the T in Function<? super T, ? extends U>) using the receiver
      // and property types, so the resulting lambda type is concrete and compatible with the expected functional
      // interface. For a getter the input type is the receiver and the output type is the property type; for a setter
      // the input type is the property type.
      MethodSymbol accessor;
      Type targetType;
      boolean isSetter;
      if( !fiReturnsVoid && getMethod != null && matchesArgType( fiArgtypes.get( 0 ), receiverType ) )
      {
        // getter reference, e.g. Person::name ==> ( p ) -> p.getName()
        if( classDecl != null && !verifyAccess( tree, propField, getMethod, "Read" ) )
        {
          return;
        }
        accessor = getMethod;
        targetType = resolveTypeVars( rawTargetType, receiverType, propType );
        isSetter = false;
      }
      else if( fiReturnsVoid && setMethod != null && matchesArgType( fiArgtypes.get( 0 ), propType ) )
      {
        // setter reference, e.g. p::age ==> ( v ) -> p.setAge( v )
        if( classDecl != null && !verifyAccess( tree, propField, setMethod, "Write" ) )
        {
          return;
        }
        accessor = setMethod;
        targetType = resolveTypeVars( rawTargetType, propType, null );
        isSetter = true;
      }
      else
      {
        return;
      }

      JCLambda lambda = (JCLambda)makePropertyLambda( tree, targetType, owner, receiverType, accessor, isSetter );
      _propRefLambdas.add( lambda );
      result = lambda;
      fixEnclosingInvocation( tree, lambda );
    }

    /**
     * When a property method reference is replaced with a lambda, the enclosing method invocation (e.g. the
     * {@code Optional.map} call in {@code Optional.of(p).map( Person::name )}) was left unattributed by javac,
     * because the original method reference argument could not be resolved (there is no method named after the
     * property). This leaves the invocation with an error type and a malformed method symbol, which crashes the
     * DESUGAR phase ({@code TransTypes.visitApply} dereferences a null erased return type).
     * <p>
     * This method walks up the chain of enclosing method invocations and repairs each one: it re-resolves the
     * invoked method symbol, instantiates its type against the receiver, and sets the invocation's type to the
     * method's (instantiated) return type. The lambda's target functional interface type is used to infer the
     * generic type arguments of the invoked method (e.g. the {@code U} in {@code Optional.map}).
     *
     * @param methodRef the original property method reference that was replaced with {@code lambda}
     * @param lambda    the lambda that replaced the method reference
     */
    private void fixEnclosingInvocation( JCMemberReference methodRef, JCLambda lambda )
    {
      Tree parent = getParent( methodRef );
      while( parent instanceof JCTree.JCParens )
      {
        parent = getParent( parent );
      }

      if( !(parent instanceof JCMethodInvocation) )
      {
        // the method reference is not a direct argument of an invocation (e.g. assigned to a variable), nothing to fix
        return;
      }

      JCMethodInvocation invocation = (JCMethodInvocation)parent;
      int argIndex = invocation.args.indexOf( lambda );
      if( argIndex < 0 )
      {
        argIndex = invocation.args.indexOf( methodRef );
      }

      MethodSymbol methSym = resolveInvocationMethod( invocation, argIndex );
      if( methSym == null )
      {
        return;
      }

      // instantiate the method type against the receiver type and repair the invocation
      Type receiverType = invocation.meth instanceof JCFieldAccess
        ? ((JCFieldAccess)invocation.meth).selected.type
        : null;
      repairInvocation( invocation, methSym, receiverType );

      // repair any enclosing invocations in the chain, e.g. Optional.of(p).map(...).orElse(""). The parent of the
      // map invocation is the .orElse field access (the method selector of the orElse invocation), whose parent is
      // the orElse invocation, so step over the field access to reach the enclosing invocation.
      Tree grandParent = getParent( invocation );
      if( grandParent instanceof JCFieldAccess )
      {
        grandParent = getParent( grandParent );
      }
      while( grandParent instanceof JCMethodInvocation )
      {
        JCMethodInvocation outer = (JCMethodInvocation)grandParent;
        MethodSymbol outerSym = resolveInvocationMethod( outer, outer.args.indexOf( invocation ) );
        if( outerSym == null )
        {
          break;
        }
        Type outerReceiver = outer.meth instanceof JCFieldAccess
          ? ((JCFieldAccess)outer.meth).selected.type
          : null;
        repairInvocation( outer, outerSym, outerReceiver );
        invocation = outer;
        grandParent = getParent( invocation );
        if( grandParent instanceof JCFieldAccess )
        {
          grandParent = getParent( grandParent );
        }
      }
    }

    /**
     * Repair a method invocation whose method reference argument was replaced with a lambda (see
     * {@link #fixEnclosingInvocation}). The original method reference could not be attributed by javac (there is no
     * method named after the property), so the invocation was left with an error type and a malformed method
     * selector. This re-resolves the invoked method symbol, instantiates its type against the receiver, and sets:
     * <ul>
     *   <li>the method selector's symbol ({@code invocation.meth.sym}) to the resolved method symbol, so the
     *       DESUGAR phase can erase it</li>
     *   <li>the method selector's type ({@code invocation.meth.type}) to the instantiated method type, so
     *       {@code TransTypes.visitApply} can read the parameter types via {@code tree.meth.type.getParameterTypes()}
     *       (JDK 25+ reads the selector's type rather than the symbol's type)</li>
     *   <li>the invocation's type ({@code invocation.type}) to the method's (instantiated) return type</li>
     * </ul>
     *
     * @param methSym      the resolved method symbol invoked by the invocation
     * @param receiverType the receiver type to instantiate the method type against, may be null for a static call
     */
    private void repairInvocation( JCMethodInvocation invocation, MethodSymbol methSym, Type receiverType )
    {
      // ensure the method selector's symbol is the resolved method symbol, so TransTypes can erase it
      if( invocation.meth instanceof JCFieldAccess )
      {
        ((JCFieldAccess)invocation.meth).sym = methSym;
      }
      else if( invocation.meth instanceof JCIdent )
      {
        ((JCIdent)invocation.meth).sym = methSym;
      }

      // instantiate the method type against the receiver type
      Type methType = computeMethodType( methSym, receiverType );
      if( methType instanceof Type.MethodType )
      {
        // set the method selector's type to the instantiated method type, so TransTypes.visitApply can read the
        // parameter types via tree.meth.type.getParameterTypes() (JDK 25+ reads the selector's type)
        invocation.meth.type = methType;

        Type returnType = methType.getReturnType();
        // guard against a malformed return type (e.g. null) which would crash the DESUGAR phase
        if( returnType != null )
        {
          invocation.type = returnType;
        }
      }
    }

    /**
     * Compute the instantiated method type for {@code methSym} against {@code receiverType}. Generic type arguments
     * that cannot be inferred (e.g. the {@code U} in {@code Optional.map}) are left as type variables, which is fine
     * since the DESUGAR phase erases them.
     *
     * @return the instantiated method type, or null if it cannot be determined
     */
    private Type computeMethodType( MethodSymbol methSym, Type receiverType )
    {
      Types types = getTypes();

      Type methType = receiverType != null
        ? types.memberType( receiverType, methSym )
        : methSym.type;
      if( methType instanceof Type.ForAll )
      {
        methType = methType.asMethodType();
      }
      return methType instanceof Type.MethodType ? methType : null;
    }

    /**
     * Determine whether a type {@code expected} (which may be a type variable or wildcard, e.g. the {@code T} in
     * {@code Function<? super T>}) accepts a type {@code actual}. Type variables and wildcards are treated as
     * accepting anything, since the concrete type is resolved separately when the target type is built.
     */
    private boolean matchesArgType( Type expected, Type actual )
    {
      Types types = getTypes();
      if( expected instanceof Type.WildcardType || expected instanceof Type.TypeVar )
      {
        // a type variable or wildcard accepts the actual type; the concrete type is substituted later
        return true;
      }
      return types.isSubtype( actual, expected ) || types.isSameType( actual, expected );
    }

    /**
     * Resolve the type variables in a target functional interface type (e.g. the {@code T} and {@code U} in
     * {@code Function<? super T, ? extends U>}) using the concrete input and output types derived from the property
     * method reference. Type variables that appear in the functional interface's abstract method parameter position
     * are replaced with {@code inputType}, and those in the return position are replaced with {@code outputType}.
     *
     * @param inputType  the type substituted for input type variables (the receiver type for a getter, the property
     *                   type for a setter), may be null if there are no input type variables
     * @param outputType the type substituted for output type variables (the property type for a getter), may be null
     *                   if there are no output type variables
     */
    private Type resolveTypeVars( Type targetType, Type inputType, Type outputType )
    {
      if( targetType instanceof Type.ClassType )
      {
        Type.ClassType classType = (Type.ClassType)targetType;
        List<Type> params = classType.getTypeArguments();
        if( params.isEmpty() )
        {
          return targetType;
        }

        // determine which of the functional interface's type parameters are inputs vs the output by inspecting its
        // abstract method signature
        MethodSymbol fiMethod = findFunctionalInterfaceMethod( targetType );
        Type.MethodType fiType = fiMethod == null ? null : (Type.MethodType)getTypes().memberType( fiMethod.owner.type, fiMethod );

        List<Type> newParams = List.nil();
        boolean changed = false;
        for( Type param : params )
        {
          Type resolved = resolveTypeVarInParam( param, fiType, inputType, outputType );
          if( resolved != param )
          {
            changed = true;
          }
          newParams = newParams.append( resolved );
        }
        if( !changed )
        {
          return targetType;
        }
        return new Type.ClassType( classType.getEnclosingType(), newParams, classType.tsym );
      }
      return targetType;
    }

    private Type resolveTypeVarInParam( Type param, Type.MethodType fiType, Type inputType, Type outputType )
    {
      Types types = getTypes();
      if( param instanceof Type.WildcardType )
      {
        // A lambda's target functional interface type must not contain wildcards: javac resolves them (to their
        // bound) during attribution, and the DESUGAR phase (Types.makeFunctionalInterfaceClass) cannot build a
        // functional interface class from a wildcard-parameterized target. Replace the wildcard with its bound,
        // e.g. `? super Person` -> Person, `? extends U` -> U (then resolve U below). An unbounded wildcard `?`
        // has no meaningful bound, so fall back to its erasure (Object).
        Type.WildcardType wildcard = (Type.WildcardType)param;
        Type bound = wildcard.type;
        if( bound == null || wildcard.isUnbound() )
        {
          bound = types.erasure( param );
        }
        // the bound may itself be a type variable (e.g. `? extends U`), resolve it against the input/output types
        return resolveTypeVarInParam( bound, fiType, inputType, outputType );
      }
      if( param instanceof Type.TypeVar )
      {
        Type.TypeVar typeVar = (Type.TypeVar)param;
        if( fiType != null )
        {
          // a type variable used in the abstract method's parameter position is an input, otherwise it is the output
          boolean isInput = fiType.argtypes.stream().anyMatch( t -> types.isSameType( t, typeVar ) );
          Type replacement = isInput ? inputType : outputType;
          if( replacement != null )
          {
            return replacement;
          }
        }
      }
      return param;
    }

    /**
     * Build a lambda equivalent to a method reference that reads or writes a property. For example, given
     * {@code @var String name;} in {@code Person}:
     * <pre>
     *   Person::name   ==>   ( p ) -> p.getName()      // getter
     *   p::age         ==>   ( v ) -> p.setAge( v )   // setter
     * </pre>
     * The lambda's type is set to the target functional interface type resolved from the context in which the method
     * reference appears, so that it remains compatible with the expected functional interface and is desugared
     * correctly by {@code LambdaToMethod}.
     *
     * @param isSetter whether the lambda writes the property (via the setter) rather than reading it (via the getter)
     */
    private JCExpression makePropertyLambda( JCMemberReference tree, Type targetType, Symbol owner,
                                             Type receiverType, MethodSymbol accessor, boolean isSetter )
    {
      TreeMaker make = getTreeMaker();
      Names names = getNames();

      // lambda parameter: for a getter it represents the receiver (e.g. `p` of type Person), for a setter it
      // represents the value being assigned (e.g. `v` of type int)
      Name paramName = names.fromString( "$propRef" );
      Type paramType = isSetter ? accessor.params().get( 0 ).type : receiverType;
      JCVariableDecl param = (JCVariableDecl)make.VarDef(
        make.Modifiers( Flags.PARAMETER ), paramName, make.Type( paramType ), null ).setPos( tree.pos );
      param.sym = new VarSymbol( Flags.PARAMETER, paramName, paramType, owner );
      param.type = param.sym.type;

      // body:
      //   getter: p.getName()
      //   setter: p.setAge( v )   (the receiver expression is captured from the method reference)
      JCExpression receiver = isSetter ? tree.expr : make.Ident( param );
      JCExpression body;
      if( isSetter )
      {
        body = make.Apply( List.nil(),
          IDynamicJdk.instance().Select( make, receiver, accessor ).setPos( tree.pos ),
          List.of( make.Ident( param ) ) ).setPos( tree.pos );
      }
      else
      {
        body = make.Apply( List.nil(),
          IDynamicJdk.instance().Select( make, receiver, accessor ).setPos( tree.pos ),
          List.nil() ).setPos( tree.pos );
      }
      body.type = accessor.getReturnType();

      JCLambda lambda = (JCLambda)make.Lambda( List.of( param ), body ).setPos( tree.pos );

      setOwner( lambda, owner );

      // set the lambda's type to the target functional interface type so it is desugared correctly
      lambda.type = targetType;
      IDynamicJdk.instance().setTargets( lambda, List.of( targetType ) );
      return lambda;
    }

    /**
     * Set the owner of a functional expression (lambda or method reference).
     * Note: the {@code owner} field on JCFunctionalExpression is not present on all JDKs (it existed in some JDK 11
     * updates, was removed from JDK 16 through JDK 23, and was re-added in JDK 24+). A direct {@code tree.owner = owner}
     * reference therefore fails to compile against JDKs that lack the field, so this default implementation sets it
     * reflectively and simply no-ops when the field is absent.
     */
    private void setOwner( JCTree.JCFunctionalExpression tree, Symbol owner )
    {
      ReflectUtil.LiveFieldRef ownerField = ReflectUtil.WithNull.field( tree, "owner" );
      if( ownerField != null )
      {
        ownerField.set( owner );
      }
    }

    private int tempVarIndex;
    @Override
    public void visitAssign( JCAssign tree )
    {
      super.visitAssign( tree );

      TreeMaker make = getTreeMaker();

      MethodSymbol setMethod;
      JCExpression lhs;
      Type lhsSelectedType;
      Symbol lhsSym;
      JCExpression lhsSelected;
      if( tree.lhs instanceof JCTree.JCFieldAccess )
      {
        JCFieldAccess fieldAccess = (JCTree.JCFieldAccess)tree.lhs;
        lhs = fieldAccess;
        lhsSelectedType = fieldAccess.selected.type;
        lhsSym = fieldAccess.sym;
        lhsSelected = fieldAccess.selected;

        setMethod = isWritableProperty( lhsSym )
                    ? resolveSetMethod( lhsSelectedType, lhsSym, Types.instance( _context ) )
                    : null;
      }
      else if( tree.lhs instanceof JCIdent )
      {
        Symbol sym = ((JCIdent)tree.lhs).sym;
        if( sym == null )
        {
          // sym is null if the property is directly in a top level class, but it's not the class of the file name
          reportError( tree, "Manifold @var properties are not supported in sidecar classes, consider nesting the class instead" );
          return;
        }

        if( sym.owner instanceof ClassSymbol )
        {
          JCIdent ident = (JCIdent)tree.lhs;
          lhs = ident;
          lhsSelectedType = _backingSymbols.peek().fst.type;
          if( lhsSelectedType == null )
          {
            return;
          }
          lhsSym = ident.sym;

          setMethod = isWritableProperty( lhsSym )
                      ? resolveSetMethod( lhsSelectedType, lhsSym, Types.instance( _context ) )
                      : null;
          Attribute.Compound staticAnno = getAnnotationMirror( lhsSym, Static.class );
          boolean isStatic = lhsSym.owner.type.isInterface() ? staticAnno != null : lhsSym.isStatic();
          if( setMethod != null )
          {
            if( isStatic )
            {
              // method is static
              lhsSelected = make.Type( lhsSym.owner.type );
            }
            else
            {
              // method is non-static
              Type thisType = _backingSymbols.peek().fst.type;
              if( getTypes().isSubtype( getTypes().erasure( thisType ), getTypes().erasure( setMethod.owner.type ) ) )
              {
                // method is on this or super type
                lhsSelected = make.This( lhsSelectedType ).setPos( tree.pos );
              }
              else
              {
                // method is on enclosing type, like OuterType.this.getFoo()
                lhsSelected = make.QualThis( setMethod.owner.type ).setPos( tree.pos );
              }
            }
          }
          else
          {
            // for error reporting (since setMethod is null)
            lhsSelected = (lhsSym.owner.type.isInterface() ? staticAnno != null : lhsSym.isStatic())
                          ? make.Type( lhsSym.owner.type )
                          : make.This( lhsSelectedType ).setPos( tree.pos );
          }
        }
        else
        {
          return;
        }
      }
      else
      {
        return;
      }

      JCClassDecl classDecl = _backingSymbols.peek().fst;
      if( !isPropertyField( lhsSym ) || keepRefToField( lhs, lhsSym, classDecl ) )
      {
        return;
      }

      JCMethodDecl methodDecl = _methodDefs.isEmpty() ? null : _methodDefs.peek();

      // replace  foo.bar = baz  with  foo.setBar(baz)

      if( setMethod != null )
      {
        if( methodDecl != null && (methodDecl.sym == setMethod ||
          (tree.lhs instanceof JCIdent && overrides( methodDecl.sym, setMethod ))) )
        {
          // - don't rewrite with setter inside the setter
          // - backing symbol required, add to set of backing symbols
          _backingSymbols.peek().snd.add( (VarSymbol)lhsSym );
          return;
        }

        if( !verifyAccess( tree, lhsSym, setMethod, "Write" ) )
        {
          // the setter is not accessible from the use site
          return;
        }

        JCExpression rhs = tree.rhs;

        List<JCTree> tempVars = List.nil();
        if( !(getParent( tree ) instanceof JCExpressionStatement) )
        {
          tempVarIndex++;
          JCTree[] rhsTemp = ExtensionTransformer.tempify( false, tree, make, rhs, _context,
            ExtensionTransformer.getEnclosingSymbol( tree, _context, child -> getParent( child ) ), "setPropRhsTempVar" + tempVarIndex, tempVarIndex );
          if( rhsTemp != null )
          {
            tempVars = tempVars.append( rhsTemp[0] );
            rhs = (JCExpression)rhsTemp[1];
          }
        }

        JCTree.JCMethodInvocation setCall = make.Apply( List.nil(), IDynamicJdk.instance().Select( make, lhsSelected, setMethod ).setPos( tree.pos ), List.of( rhs ) );
        setCall = configMethod( lhs, setMethod, setCall );

        if( !(getParent( tree ) instanceof JCExpressionStatement) )
        {
          // not really a var decl stmt, this is sneaking in a method call statement (turns out the LetExpr doesn't really require JCVarDecl, score!)
          tempVars = tempVars.append( make.Exec( setCall ).setPos( tree.pos ) );
          result = ILetExpr.makeLetExpr( make, tempVars, rhs, rhs.type, tree.pos );
        }
        else
        {
          result = setCall;
        }
      }
      else // errant
      {
        handleErrantAssignment( tree, lhsSym, lhsSelected, methodDecl );
      }
    }

    public void handleErrantAssignment( JCTree tree, Symbol lhsSym, JCExpression lhsSelected, JCMethodDecl methodDecl )
    {
      if( !_propDefs.isEmpty() && _propDefs.peek().sym == lhsSym )
      {
        // - no setter, allow the property to initialize in its declaration
        // - backing symbol required, add to set of backing symbols
        _backingSymbols.peek().snd.add( (VarSymbol)lhsSym );
      }
      else if( methodDecl.sym.isConstructor() &&
        lhsSelected.toString().equals( "this" ) &&
        lhsSym.owner == _backingSymbols.peek().fst.sym )
      {
        // - no setter, allow the read-only property to initialize in its constructor
        // - backing symbol required, add to set of backing symbols
        _backingSymbols.peek().snd.add( (VarSymbol)lhsSym );
      }
// @val is same as final field, but lets us apply 'final' to getter/setter methods as not overridable.
// Essentially, ALL the modifiers on a property apply to the accessors.
// So, it's not just saying "there's only a getter", it also means the class can't update the backing field
// in places other than the initializer and the constructor. If you want to make it behave like "just a getter"
// on a private field, do this:  @val @set(Private) String name;
//      else if( _backingSymbols.peek().fst.sym.outermostClass() == lhsSym.outermostClass() )
//      {
//        // - no setter, allow the read-only prop field to be directly assigned inside the class file
//        // - backing symbol required, add to set of backing symbols
//        _backingSymbols.peek().snd.add( (VarSymbol)lhsSym );
//      }
      else
      {
        reportError( tree, MSG_CANNOT_ASSIGN_READONLY_PROPERTY.get( lhsSym.flatName() ) );
      }
    }

    @Override
    public void visitUnary( JCUnary tree )
    {
      super.visitUnary( tree );

      switch( tree.getTag() )
      {
        case PREINC:
        case PREDEC:
        case POSTINC:
        case POSTDEC:
          genUnaryIncDec( tree );
          break;
      }
    }

    private void genUnaryIncDec( JCTree.JCUnary tree )
    {
      TreeMaker make = getTreeMaker();

      JCExpression lhs;
      Type lhsSelectedType;
      Symbol lhsSym;
      JCExpression lhsSelected;
      if( tree.arg instanceof JCTree.JCFieldAccess )
      {
        JCFieldAccess fieldAccess = (JCTree.JCFieldAccess)tree.arg;
        lhs = fieldAccess;
        lhsSelectedType = fieldAccess.selected.type;
        lhsSym = fieldAccess.sym;
        lhsSelected = fieldAccess.selected;
      }
      else if( tree.arg instanceof JCIdent && ((JCIdent)tree.arg).sym.owner instanceof ClassSymbol )
      {
        JCIdent ident = (JCIdent)tree.arg;
        lhs = ident;
        lhsSelectedType = _backingSymbols.peek().fst.type;
        lhsSym = ident.sym;
        Attribute.Compound staticAnno = getAnnotationMirror( lhsSym, Static.class );
        lhsSelected = (lhsSym.owner.type.isInterface() ? staticAnno != null : lhsSym.isStatic())
          ? make.Type( lhsSym.owner.type )
          : make.This( lhsSelectedType ).setPos( tree.pos );
      }
      else
      {
        return;
      }

      JCClassDecl classDecl = _backingSymbols.peek().fst;
      if( !isPropertyField( lhsSym ) || keepRefToField( lhs, lhsSym, classDecl ) )
      {
        return;
      }

      JCMethodDecl methodDecl = _methodDefs.isEmpty() ? null : _methodDefs.peek();

      // replace  foo.bar++  with  foo.setBar( foo.getBar() + 1 )

      MethodSymbol setMethod = isWritableProperty( lhsSym )
        ? resolveSetMethod( lhsSelectedType, lhsSym, Types.instance( _context ) )
        : null;

      if( setMethod != null )
      {
        if( methodDecl != null && (methodDecl.sym == setMethod ||
          (tree.arg instanceof JCIdent && overrides( methodDecl.sym, setMethod ))) )
        {
          // - don't rewrite with setter inside the setter
          // - backing symbol required, add to set of backing symbols
          _backingSymbols.peek().snd.add( (VarSymbol)lhsSym );
          return;
        }

        if( !verifyAccess( tree, lhsSym, setMethod, "Write" ) )
        {
          // the setter is not accessible from the use site
          return;
        }


        JCExpression arg;
        List<JCTree> tempVars = List.nil();

        // tempify lhsSelected because it is used both in the getter call and the setter call
        tempVarIndex++;
        JCTree[] argTemp = ExtensionTransformer.tempify( false, tree, make, lhsSelected, _context,
          ExtensionTransformer.getEnclosingSymbol( tree, _context, child -> getParent( child ) ), "setPropArgTempVar" + tempVarIndex, tempVarIndex );
        if( argTemp != null )
        {
          tempVars = tempVars.append( argTemp[0] );
          lhsSelected = (JCExpression)argTemp[1];

          // rewrite the arg to use the temp var
          Type t = tree.arg.type;
          tree.arg = lhs = IDynamicJdk.instance().Select( make, lhsSelected, lhsSym );
          tree.arg.pos = tree.pos;
          tree.arg.type = t;
        }

        // replace the arg with a getter call
        arg = tree.arg instanceof JCIdent
          ? replaceWithGetter( (JCIdent)tree.arg )
          : replaceWithGetter( (JCFieldAccess)tree.arg );
        arg.setPos( tree.pos );

        // now, tempify the arg, since it must be preserved as the result of the post inc/dec
        tempVarIndex++;
        argTemp = ExtensionTransformer.tempify( false, tree, make, arg, _context,
          ExtensionTransformer.getEnclosingSymbol( tree, _context, child -> getParent( child ) ), "setPropArgTempVar" + tempVarIndex, tempVarIndex );
        if( argTemp != null )
        {
          tempVars = tempVars.append( argTemp[0] );
          arg = (JCExpression)argTemp[1];
        }

        // make the getXxx() + 1 call
        JCExpression rhs = makeUnaryIncDecCall( tree, make, arg );

        // tempify the rhs so it can be returned for pre-inc/dec
        tempVarIndex++;
        argTemp = ExtensionTransformer.tempify( false, tree, make, rhs, _context,
          ExtensionTransformer.getEnclosingSymbol( tree, _context, child -> getParent( child ) ), "setPropArgTempVar" + tempVarIndex, tempVarIndex );
        tempVars = tempVars.append( argTemp[0] );
        rhs = (JCExpression)argTemp[1];

        // make the setXxx(rhs) call
        JCTree.JCMethodInvocation setCall = make.Apply( List.nil(), IDynamicJdk.instance().Select( make, lhsSelected, setMethod ).setPos( tree.pos ), List.of( rhs ) );
        setCall = (JCMethodInvocation)configMethod( lhs, setMethod, setCall ).setPos( tree.pos );

        // not really a var decl stmt, this is sneaking in a method call statement (turns out the LetExpr doesn't really require JCVarDecl, score!)
        tempVars = tempVars.append( make.Exec( setCall ).setPos( tree.pos ) );
        result = ILetExpr.makeLetExpr( make, tempVars, tree.getTag().isPostUnaryOp() ? arg : rhs, arg.type, tree.pos );
      }
      else // errant
      {
        handleErrantAssignment( tree, lhsSym, lhsSelected, methodDecl );
      }
    }

//    private boolean verifyAccess( JCExpression ref, Symbol propSym, MethodSymbol accessorMethod, String accessKind )
//    {
//      if( !sameAccess( accessorMethod, propSym ) )
//      {
//        JCClassDecl classDecl = _backingSymbols.peek().fst;
//        Resolve resolve = Resolve.instance( _context );
//        AttrContext attrContext = new AttrContext();
//        Env<AttrContext> env = new AttrContextEnv( ref, attrContext );
//        env.toplevel = getCompilationUnit();
//        env.enclClass = classDecl;
//
////alternative way, just as bad
////        JavacTrees trees = JavacTrees.instance( _context );
////        TreePath path = trees.getPath( getCompilationUnit(), ref );
////        boolean accessible = trees.isAccessible( trees.getScope( path ), accessorMethod, (DeclaredType)classDecl.type );
//
////this doesn't really work all that well, for now rely on indirect errors from the accessors, maybe intercept those errors and rewrite them in terms of properties?
//        if( !resolve.isAccessible( env, classDecl.type, accessorMethod, true ) )
//        {
//          reportError( ref, MSG_PROPERTY_NOT_ACCESSIBLE.get( accessKind, propSym.flatName(),
//            PropOption.fromModifier( getAccess( accessorMethod ) ).name().toLowerCase() ) );
//          return false;
//        }
//      }
//      return true;
//    }

    // for now...
    @SuppressWarnings( "unused" )
    private boolean verifyAccess( JCExpression ref, Symbol propSym, MethodSymbol accessorMethod, String accessKind )
    {
      if( !sameAccess( accessorMethod, propSym ) )
      {
        JCClassDecl classDecl = _backingSymbols.peek().fst;
        if( !isAccessible( accessorMethod, classDecl ) )
        {
          reportError( ref, MSG_PROPERTY_NOT_ACCESSIBLE.get( accessKind, propSym.flatName(),
            PropOption.fromModifier( getAccess( accessorMethod ) ).name().toLowerCase() ) );
          return false;
        }
      }
      return true;
    }
    // retarded check until Resolve.isAccessible/env is better understood
    private boolean isAccessible( Symbol.MethodSymbol member, JCTree.JCClassDecl siteClass )
    {
      if( Modifier.isPublic( (int)member.flags_field ) )
      {
        return true;
      }

      ClassSymbol siteClassSym = siteClass.sym;
      ClassSymbol memberClassSym = member.enclClass();

      if( memberClassSym == siteClassSym ||
        siteClassSym.outermostClass() == memberClassSym.outermostClass() )
      {
        return true;
      }

      if( Modifier.isProtected( (int)member.flags_field ) )
      {
        return siteClassSym.isSubClass( memberClassSym, Types.instance( getContext() ) );
      }

      // package-private
      if( !Modifier.isPrivate( (int)member.flags_field ) )
      {
        return memberClassSym.packge().equals( siteClassSym.packge() );
      }

      return false;
    }

    private boolean overrides( MethodSymbol enclosingMethod, MethodSymbol getMethod )
    {
      return enclosingMethod.name.equals( getMethod.name ) &&
        enclosingMethod.overrides( getMethod, getMethod.enclClass(), Types.instance( _context ), false );
    }

    /**
     * Keep field refs to *auto* prop fields as-is when they have access to the existing field as it was originally
     * declared. Basically, auto-properties are for the convenience of *consumers* of the declaring class. If the author
     * of the class wants to access stuff inside his implementation using property syntax, he should explicitly declare
     * properties.
     */
    private boolean keepRefToField( JCExpression tree, Symbol sym, JCClassDecl classDecl )
    {
      if( ExtensionTransformer.isJailbreakReceiver( tree ) )
      {
        return true;
      }

      Attribute.Compound auto = getAnnotationMirror( sym, auto.class );
      if( auto == null )
      {
        return false;
      }

      int declaredAccess = getDeclaredAccess( auto );
      switch( declaredAccess )
      {
        case PUBLIC:
          // field is public, no dice
          return true;

        case PROTECTED:
          // subclass of field's class
          if( classDecl.sym.isSubClass( sym.enclClass(), Types.instance( _context ) ) )
          {
            return true;
          }
          // fall through

        case 0: // PACKAGE
          // same package as field's class
          if( classDecl.sym.packge() == sym.packge() )
          {
            return true;
          }
          // fall through

        case PRIVATE:
          // same enclosing class as field
          return classDecl.sym.isEnclosedBy( sym.enclClass() ) || sym.enclClass().isEnclosedBy( classDecl.sym );

        case -1: // indicates no existing field
          if( tree instanceof JCIdent && !_methodDefs.isEmpty() && _methodDefs.peek().sym.enclClass().isAnonymous() )
          {
            // can't reference an inferred property from within the declaring class (or inner class within same top-level class)
            reportError( tree, MSG_NASTY_INFERRED_PROPERTY_REF.get( sym.name ) );
          }
          return false;

        default:
          throw new IllegalStateException( "Unknown or invalid access privilege: " + declaredAccess );
      }
    }

    private JCTree.JCExpression makeUnaryIncDecCall( JCTree.JCUnary tree, TreeMaker make, JCExpression operand )
    {
      Type unboxedType = getTypes().unboxedType( operand.type );
      if( unboxedType != null && !unboxedType.hasTag( NONE ) )
      {
        operand = ExtensionTransformer.unbox( getTypes(), getTreeMaker(), Names.instance( getContext() ),
          getContext(), getCompilationUnit(), operand, unboxedType );
      }

      JCTree.JCExpression one = make.Literal( 1 );
      one.pos = tree.pos;
      one = make.TypeCast( operand.type, one );
      one.pos = tree.pos;
      JCTree.JCBinary binary = make.Binary(
        tree.getTag() == JCTree.Tag.PREINC || tree.getTag() == JCTree.Tag.POSTINC
          ? JCTree.Tag.PLUS
          : JCTree.Tag.MINUS, operand, one );
      binary.pos = tree.pos;
      binary.type = operand.type;
      Env<AttrContext> env = new AttrContextEnv( tree, new AttrContext() );
      env.toplevel = (JCTree.JCCompilationUnit)getCompilationUnit();
      env.enclClass = ExtensionTransformer.getEnclosingClass( tree, child -> getParent( child ) );
      if( JreUtil.isJava8() )
      {
        binary.operator = ExtensionTransformer
          .resolveMethod( getContext(), getCompilationUnit(), tree.pos(),
            Names.instance( getContext() ).fromString( binary.getTag() == Tag.PLUS ? "+" : "-" ),
            getSymtab().predefClass.type, List.of( binary.lhs.type, binary.rhs.type ) );
      }
      else
      {
        //reflective: binary.operator = Operators.instance( _tp.getContext ).resolveBinary( ... );
        Object operators = ReflectUtil.method( "com.sun.tools.javac.comp.Operators", "instance", Context.class )
          .invokeStatic( getContext() );
        ReflectUtil.field( binary, "operator" )
          .set( ReflectUtil.method( operators, "resolveBinary", JCDiagnostic.DiagnosticPosition.class, JCTree.Tag.class, Type.class, Type.class )
            .invoke( tree.pos(), binary.getTag(), binary.lhs.type, binary.rhs.type ) );
      }

      return binary;

      // maybe unbox here?
    }

    private JCTree.JCMethodInvocation configMethod( JCTree.JCExpression tree, MethodSymbol methodSym, JCTree.JCMethodInvocation methodTree )
    {
      methodTree.setPos( tree.pos );
      methodTree.type = methodSym.getReturnType();

      //!! not needed, the TypeProcessor processes the ast after properties
      // If methodCall is an extension method, rewrite it
//      methodTree = ExtensionTransformer.maybeReplaceWithExtensionMethod( methodTree );

      // Concrete type set in attr
      methodTree.type = tree.type;
      return methodTree;
    }
  }

  // Make the field PRIVATE, or delete it if no backing field is necessary
  // If a backing field, add annotation:  @propgen(name, flags), so we can change it when loaded from .class file
  // Note, @propgen is also added to getter/setter methods so that a non-backing field can be recreated on .class load
  class Generate_Start
  {
    private void handleClass( TypeElement typeSym )
    {
      if( !(typeSym instanceof ClassSymbol) )
      {
        return;
      }

      ClassSymbol classSym = (ClassSymbol)typeSym;

      IDynamicJdk.instance().getMembers( classSym, e -> e instanceof VarSymbol, false )
        .forEach( varSym -> handleField( classSym, (VarSymbol)varSym ) );
    }

    private void handleField( ClassSymbol classSym, VarSymbol fieldSym )
    {
      long modifiers = fieldSym.flags_field;

      if( !isPropertyField( fieldSym ) )
      {
        return;
      }

      // if the field is a backing field, make it PRIVATE and tag it with @propgen, then make it public again during Generate:finish, or
      // erase it and put it back during Generate:finish

      // remove the prop field here if a backing field is not needed e.g., where the getter/setter methods don't ref it
      //
      Set<VarSymbol> backingSymbols = _backingMap.get( classSym );
      if( backingSymbols.contains( fieldSym ) )
      {
        // make the field a backing field with PRIVATE access, or restore the @auto prop field's declared access

        int access = PRIVATE;
        Attribute.Compound auto = getAnnotationMirror( fieldSym, auto.class );
        if( auto != null )
        {
          int declaredAccess = getDeclaredAccess( auto );
          if( declaredAccess >= 0 )
          {
            access = declaredAccess;
          }
        }

        fieldSym.flags_field = fieldSym.flags_field & ~(PUBLIC | PROTECTED | PRIVATE) | access;

        // store the original access modifier in @propgen(name, flags) so we can restore the field's access upon
        // loading from .class file

        if( fieldSym.getRawAttributes().stream() // skip if already annotated (from multiple rounds)
          .noneMatch( c -> c.getAnnotationType().toString().contains( propgen.class.getSimpleName() ) ) )
        {
          Names names = Names.instance( _context );
          Symtab symtab = Symtab.instance( _context );
          ClassSymbol propgenSym = IDynamicJdk.instance().getTypeElement( _context,
            getCompilationUnit(), propgen.class.getTypeName() );
          MethodSymbol nameMeth = (MethodSymbol)IDynamicJdk.instance().getMembersByName( propgenSym, names.fromString( "name" ) ).iterator().next();
          MethodSymbol flagsMeth = (MethodSymbol)IDynamicJdk.instance().getMembersByName( propgenSym, names.fromString( "flags" ) ).iterator().next();
          Attribute.Compound propGenAnno = new Attribute.Compound( propgenSym.type,
            List.of( new Pair<>( nameMeth, new Attribute.Constant( symtab.stringType, fieldSym.name.toString() ) ),
              new Pair<>( flagsMeth, new Attribute.Constant( symtab.longType, modifiers ) ) ) );
          fieldSym.appendAttributes( List.of( propGenAnno ) );

          Set<VarSymbol> props = _propMap.computeIfAbsent( classSym, e -> new HashSet<>() );
          props.add( fieldSym );
        }
      }
      else
      {
        // erase the field, put it back on Generate:finish

        // reflectively call: classSym.members().remove( fieldSym );
        ReflectUtil.method(
          ReflectUtil.method( classSym, "members" )
            .invoke(), "remove", Symbol.class )
          .invoke( fieldSym );

        Set<VarSymbol> nonbacking = _nonbackingMap.computeIfAbsent( classSym, e -> new HashSet<>() );
        nonbacking.add( fieldSym );
      }
    }
  }

  class Generate_Finish
  {
    public void handleClass( TypeElement typeSym )
    {
      if( !(typeSym instanceof ClassSymbol) )
      {
        return;
      }

      ClassSymbol classSym = (ClassSymbol)typeSym;

      // handle backing fields
      //

      // put original modifiers back e.g. PUBLIC
      Set<VarSymbol> backingFields = _propMap.get( classSym );
      if( backingFields != null )
      {
        for( VarSymbol varSym : backingFields )
        {
          Attribute.Compound propgenAnno = getAnnotationMirror( varSym, propgen.class );
          if( propgenAnno != null )
          {
            // remove PRIVATE, restore original access modifiers
            varSym.flags_field = varSym.flags_field & ~PRIVATE | getFlags( propgenAnno );
          }
        }
        _propMap.remove( classSym );
      }

      // handle non-backing fields, recreate the prop field
      //
      Set<VarSymbol> nonbackingFields = _nonbackingMap.get( classSym );
      if( nonbackingFields != null )
      {
        for( VarSymbol varSym : nonbackingFields )
        {
          Type t = varSym.type;
          VarSymbol sym = new VarSymbol( varSym.flags_field, varSym.name, t, classSym );
          sym.appendAttributes( varSym.getAnnotationMirrors() ); // add the @var etc. annotations

          // reflectively call:  classSym.members_field.enter( sym );
          ReflectUtil.method( ReflectUtil.field( classSym, "members_field" ).get(),
            "enter", Symbol.class ).invoke( sym );
        }
      }
      _nonbackingMap.remove( classSym );
    }
  }

  private MethodSymbol resolveGetMethod( Type type, Symbol field )
  {
    Types types = getTypes();

    if( type instanceof Type.TypeVar )
    {
      type = types.erasure( type );
    }

    if( !(type.tsym instanceof ClassSymbol) )
    {
      return null;
    }

    Type fieldType = types.memberType( type, field ); // the type of the field as a member of `type` e.g., a field  of type List<T> inside Bar<T> as seen from class Foo that extends Bar<String> ...
    MethodSymbol method = ManAttr.getEnclosingMethodSymbol( types, type, fieldType, getGetterName( field, true ), (ClassSymbol)type.tsym, 0 );
    if( method == null )
    {
      method = ManAttr.getEnclosingMethodSymbol( types, type, fieldType, getGetterName( field, false ), (ClassSymbol)type.tsym, 0 );
      if( method == null )
      {
        // If class is a record, try getting property from conventional, user-defined getter method
        if( field.owner != null && field.owner.getKind().name().equals( "RECORD" ) )
        {
          method = ManAttr.getEnclosingMethodSymbol( types, type, fieldType, getGetterName( field, false, false ), (ClassSymbol)type.tsym, 0 );;
        }

      }
    }
    return method;
  }

  private MethodSymbol resolveSetMethod( Type type, Symbol field, Types types )
  {
    if( type instanceof Type.TypeVar )
    {
      type = types.erasure( type );
    }

    if( !(type.tsym instanceof ClassSymbol) )
    {
      return null;
    }

    Type fieldType = types.memberType( type, field ); // the type of the field as a member of `type` e.g., a field  of type List<T> inside Bar<T> as seen from class Foo that extends Bar<String> ...
    MethodSymbol setter = ManAttr.getEnclosingMethodSymbol( types, type, fieldType, getSetterName( field.name ), (ClassSymbol)type.tsym, 1 );

    // handle property where isXxx is both field name and getter name isXxx(), look for setter by name of xxx.
    if( setter == null && isIsName( field.name.toString() ) && resolveGetMethod( type, field ) != null )
    {
      Names names = Names.instance( getContext() );
      Name name = names.fromString( ManStringUtil.uncapitalize( field.name.toString().substring( 2 ) ) );
      setter = ManAttr.getEnclosingMethodSymbol( types, type, fieldType, getSetterName( name ), (ClassSymbol)type.tsym, 1 );
    }
    return setter;
  }

  private boolean isIsName( String name )
  {
    return name.length() > 2 && name.startsWith( "is" ) && Character.isUpperCase( name.charAt( 2 ) );
  }

  void addToBackingFields( VarSymbol propField )
  {
    _backingMap.computeIfAbsent( propField.enclClass(), key -> new HashSet<>() )
      .add( propField );
  }

  private void reportWarning( JCTree location, String message )
  {
    report( Diagnostic.Kind.WARNING, location, message );
  }

  private void reportError( JCTree location, String message )
  {
    report( Diagnostic.Kind.ERROR, location, message );
  }

  private void report( Diagnostic.Kind kind, JCTree location, String message )
  {
    report( _taskEvent.getSourceFile(), location, kind, message );
  }
  public void report( JavaFileObject sourcefile, JCTree tree, Diagnostic.Kind kind, String msg )
  {
    IssueReporter<JavaFileObject> reporter = new IssueReporter<>( _javacTask::getContext );
    JavaFileObject file = sourcefile != null ? sourcefile : Util.getFile( tree, child -> getParent( child ) );
    reporter.report( new JavacDiagnostic( file, kind, tree.getStartPosition(), 0, 0, msg ) );
  }

  private String getGetterName( Symbol field, boolean isOk )
  {
    return getGetterName( field, isOk, true );
  }
  private String getGetterName( Symbol field, boolean isOk, boolean supportRecordComps )
  {
    String name = field.name.toString();
    if( supportRecordComps &&
      field.owner != null && field.owner.getKind().name().equals( "RECORD" ) )
    {
      return name;
    }

    if( isOk && field.type == Symtab.instance( _context ).booleanType )
    {
      if( startsWithIs( name ) )
      {
        return name;
      }
      return "is" + ManStringUtil.capitalize( name );
    }
    return "get" + ManStringUtil.capitalize( name );
  }

  private String getGetterName( JCVariableDecl tree, @SuppressWarnings( "SameParameterValue" ) boolean isOk )
  {
    String name = tree.name.toString();
    if( isOk && tree.vartype.toString().equals( "boolean" ) )
    {
      if( startsWithIs( name ) )
      {
        return name;
      }
      return "is" + ManStringUtil.capitalize( name );
    }
    return "get" + ManStringUtil.capitalize( name );
  }

  private boolean startsWithIs( String name )
  {
    return name.length() > 2 && name.startsWith( "is" ) && Character.isUpperCase( name.charAt( 2 ) );
  }

  private String getSetterName( Name name )
  {
    return "set" + ManStringUtil.capitalize( name.toString() );
  }

  private void addAnnotation( VarSymbol fieldSym, @SuppressWarnings( "SameParameterValue" ) Class<? extends Annotation> annoClass )
  {
    ClassSymbol annoSym = IDynamicJdk.instance().getTypeElement( _context,
      getCompilationUnit(), annoClass.getTypeName() );
    Attribute.Compound anno = new Attribute.Compound( annoSym.type,List.nil() );
    fieldSym.appendAttributes( List.of( anno ) );
  }

  private void ensureInitialized( TaskEvent e )
  {
    // ensure JavacPlugin is initialized, particularly for Enter since the order of TaskListeners is evidently not
    // maintained by JavaCompiler i.e., this TaskListener is added after JavacPlugin, but is notified earlier
    JavacPlugin javacPlugin = JavacPlugin.instance();
    if( javacPlugin != null )
    {
      javacPlugin.initialize( e );
    }
  }
}
