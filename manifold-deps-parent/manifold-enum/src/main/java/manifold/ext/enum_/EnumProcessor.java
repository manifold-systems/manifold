/*
 * Copyright (c) 2023 - Manifold Systems LLC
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

package manifold.ext.enum_;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;
import com.sun.tools.javac.api.BasicJavacTask;
import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.code.TypeTag;
import com.sun.tools.javac.comp.AttrContext;
import com.sun.tools.javac.comp.Enter;
import com.sun.tools.javac.comp.Env;
import com.sun.tools.javac.comp.MemberEnter;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.JCClassDecl;
import com.sun.tools.javac.tree.JCTree.JCMethodDecl;
import com.sun.tools.javac.tree.JCTree.JCModifiers;
import com.sun.tools.javac.tree.JCTree.JCStatement;
import com.sun.tools.javac.tree.JCTree.JCVariableDecl;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.tree.TreeTranslator;
import com.sun.tools.javac.util.Context;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;
import com.sun.tools.javac.util.Name;
import com.sun.tools.javac.util.Names;
import manifold.api.type.ICompilerComponent;
import manifold.api.util.JavacDiagnostic;
import manifold.internal.javac.EnumParamLists;
import manifold.internal.javac.IssueReporter;
import manifold.internal.javac.JavacPlugin;
import manifold.internal.javac.TypeProcessor;
import manifold.rt.api.util.Stack;

import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

/**
 * Desugars record-style parameter lists on enum declarations into the fields, canonical constructor, and accessors
 * that javac's enum machinery expects.
 *
 * <h3>Overview</h3>
 * <p>Manifold extends the Java enum syntax to allow a formal parameter list directly on the enum declaration,
 * similar to how records declare their components. Given:
 * <pre>{@code
 * enum Day(int dayOfTheWeek, String value) {
 *     MONDAY(1, "Mon"),
 *     TUESDAY(2, "Tue");
 * }
 * }</pre>
 *
 * <p>this processor generates (during the {@code ENTER:finished} phase):
 * <ul>
 *   <li>a {@code private} field for each parameter (e.g. {@code private int dayOfTheWeek;}),</li>
 *   <li>a canonical constructor that assigns the fields from the constructor arguments, and</li>
 *   <li>a record-style accessor method for each parameter (e.g. {@code public int dayOfTheWeek()}).</li>
 * </ul>
 *
 * <h3>How it works</h3>
 * <ol>
 *   <li>The parser ({@code ManJavacParser}) detects the parameter list after the enum name and records it via
 *       {@link EnumParamLists}, keyed by the enum's {@link JCClassDecl} tree.</li>
 *   <li>During {@code ENTER:finished}, this processor reads that map and performs the desugaring.</li>
 *   <li>javac's {@code Lower.visitEnumConstantDef} prepends {@code (String name, int ordinal)} to each enum
 *       constant's argument list when generating the {@code <clinit>}, so the canonical constructor only needs
 *       the user-declared params — javac handles the name/ordinal prefix automatically.</li>
 * </ol>
 *
 * <h3>User-defined members</h3>
 * <p>If the user has already defined a constructor or accessor in the enum body, those are not generated.
 * This allows the user to customize behavior:
 * <pre>{@code
 * enum CustomEnum(int dayOfTheWeek, String value) {
 *     MONDAY(1, "Mon"),
 *     TUESDAY(2, "Tue");
 *
 *     // User-defined constructor — processor does NOT generate one
 *     CustomEnum(int dayOfTheWeek, String value) {
 *         this.dayOfTheWeek = dayOfTheWeek;
 *         this.value = dayOfTheWeek + " - " + value;
 *     }
 *
 *     // User-defined accessor — processor does NOT generate dayOfTheWeek()
 *     public int dayOfTheWeek() { return 10; }
 * }
 * }</pre>
 *
 * <h3>Annotation propagation</h3>
 * <p>Annotations on the enum parameters (e.g. {@code @Nullable}, {@code @Valid}) are copied to the generated
 * fields, constructor parameters, and accessor methods.
 *
 * <h3>Classloader note</h3>
 * <p>{@link EnumParamLists} is loaded into javac's own classloader (alongside {@code ManJavacParser}) by
 * {@code JavacPlugin}. Because the parser and this processor may see different classloader instances of
 * {@code EnumParamLists}, the {@link #getEnumParams} method uses reflection to access the correct instance.
 */
public class EnumProcessor implements ICompilerComponent, TaskListener
{
  private BasicJavacTask _javacTask;
  private Context _context;
  private TaskEvent _taskEvent;
  private final Set<String> _processed = new HashSet<>();

  @Override
  public void init( BasicJavacTask javacTask, TypeProcessor typeProcessor )
  {
    _javacTask = javacTask;
    _context = _javacTask.getContext();

    if( JavacPlugin.instance() == null )
    {
      // does not function at runtime
      return;
    }

    typeProcessor.addTaskListener( this );
  }

  @Override
  public void tailorCompiler()
  {
    _context = _javacTask.getContext();
  }

  private Context getContext()
  {
    return _context;
  }

  private TreeMaker getTreeMaker()
  {
    return TreeMaker.instance( getContext() );
  }

  private Names getNames()
  {
    return Names.instance( getContext() );
  }

  private CompilationUnitTree getCompilationUnit()
  {
    return _taskEvent != null ? _taskEvent.getCompilationUnit() : null;
  }

  @Override
  public void started( TaskEvent e )
  {
    // no-op; all work happens in finished()
  }

  @Override
  public void finished( TaskEvent e )
  {
    if( e.getKind() != TaskEvent.Kind.ENTER )
    {
      return;
    }

    _taskEvent = e;
    try
    {
      ensureInitialized( e );

      for( Tree tree : e.getCompilationUnit().getTypeDecls() )
      {
        if( tree instanceof JCClassDecl )
        {
          ((JCClassDecl)tree).accept( new Enter_Finish() );
        }
      }
    }
    finally
    {
      _taskEvent = null;
    }
  }

  private void ensureInitialized( TaskEvent e )
  {
    JavacPlugin javacPlugin = JavacPlugin.instance();
    if( javacPlugin != null )
    {
      javacPlugin.initialize( e );
    }
  }

  private class Enter_Finish extends TreeTranslator
  {
    private final Stack<JCClassDecl> _classDecls = new Stack<>();

    @Override
    public void visitClassDef( JCClassDecl tree )
    {
      if( alreadyProcessed( tree ) )
      {
        return;
      }

      _classDecls.push( tree );
      try
      {
        super.visitClassDef( tree );

        List<JCVariableDecl> params = getEnumParams( tree );
        if( params != null && !params.isEmpty() )
        {
          desugarEnumParams( tree, params );
        }
      }
      finally
      {
        _classDecls.pop();
        markProcessed( tree );
      }
    }

    private void markProcessed( JCClassDecl tree )
    {
      if( tree.sym == null || tree.sym.getQualifiedName() == null || tree.sym.getQualifiedName().isEmpty() )
      {
        return;
      }
      _processed.add( tree.sym.getQualifiedName().toString() );
    }

    private boolean alreadyProcessed( JCClassDecl classDecl )
    {
      if( classDecl.sym == null || classDecl.sym.getQualifiedName() == null || classDecl.sym.getQualifiedName().isEmpty() )
      {
        return false;
      }
      return _processed.contains( classDecl.sym.getQualifiedName().toString() );
    }

    /**
     * Copy annotations from the source parameter's modifiers to the target modifiers.
     * <p>
     * This ensures that annotations like {@code @Nullable}, {@code @Valid}, etc. on enum params
     * are preserved on the generated fields, constructor parameters, and accessor methods.
     * If the source has no annotations, the target is returned unchanged.
     *
     * @param target the modifiers to copy annotations onto (generated field, ctor param, or accessor)
     * @param source the modifiers from the original enum parameter declaration
     * @return the target modifiers, with annotations copied from source if present
     */
    private JCModifiers copyAnnotations( JCModifiers target, JCModifiers source )
    {
      if( source != null && source.annotations != null && !source.annotations.isEmpty() )
      {
        target.annotations = source.annotations;
      }
      return target;
    }

    /**
     * Desugar a record-style enum parameter list into fields, a canonical constructor, and accessors.
     *
     * <p>This method performs three steps:
     * <ol>
     *   <li><b>Fields:</b> generates a {@code private} field for each parameter.</li>
     *   <li><b>Constructor:</b> generates a canonical constructor that assigns each field from the
     *       corresponding constructor argument. Skipped if the user already defined a constructor
     *       with a matching parameter count.</li>
     *   <li><b>Accessors:</b> generates a {@code public} record-style accessor for each parameter
     *       (e.g. {@code public int dayOfTheWeek() { return this.dayOfTheWeek; }}). Skipped if the
     *       user already defined a no-arg method with the same name.</li>
     * </ol>
     *
     * <p>After generating the new members, they are appended to the class's {@code defs} list and
     * registered with {@code MemberEnter} so that javac's later phases (attribution, flow, generate)
     * can resolve the new symbols.
     *
     * <p>javac's {@code Lower.visitEnumConstantDef} prepends {@code (String name, int ordinal)} to each
     * enum constant's argument list when generating the {@code <clinit>}, so the canonical constructor
     * only needs the user-declared params — javac handles the name/ordinal prefix automatically.
     *
     * @param tree   the enum's class declaration tree
     * @param params the parsed formal parameters declared on the enum
     */
    private void desugarEnumParams( JCClassDecl tree, List<JCVariableDecl> params )
    {
      TreeMaker make = getTreeMaker().at( tree.pos );
      Names names = getNames();

      // Detect existing user-defined members in the enum body
      boolean hasUserConstructor = false;
      Set<Name> existingAccessorNames = new HashSet<>();

      for( JCTree def : tree.defs )
      {
        if( def instanceof JCMethodDecl )
        {
          JCMethodDecl method = (JCMethodDecl)def;
          if( method.name == names.init )
          {
            // User defined a constructor — check if it matches the param count
            if( method.params.length() == params.length() )
            {
              hasUserConstructor = true;
            }
          }
          else
          {
            // Check if it's an accessor (no params, name matches a param name)
            if( method.params.isEmpty() )
            {
              existingAccessorNames.add( method.name );
            }
          }
        }
      }

      ListBuffer<JCTree> newDefs = new ListBuffer<>();

      // 1. fields: private <Type> <param>;
      for( JCVariableDecl param : params )
      {
        JCVariableDecl field = make.VarDef(
          copyAnnotations( make.Modifiers( Flags.PRIVATE ), param.mods ),
          param.name,
          param.vartype,
          null );
        newDefs.append( field );
      }

      // 2. canonical constructor (only if user hasn't defined one)
      if( !hasUserConstructor )
      {
        ListBuffer<JCVariableDecl> ctorParams = new ListBuffer<>();
        ListBuffer<JCStatement> ctorBody = new ListBuffer<>();

        for( JCVariableDecl param : params )
        {
          ctorParams.append(
            make.VarDef(
              copyAnnotations( make.Modifiers( Flags.PARAMETER ), param.mods ),
              param.name,
              param.vartype,
              null ) );
          // this.<param> = <param>;
          ctorBody.append( make.Exec(
            make.Assign(
              make.Select( make.Ident( names._this ), param.name ),
              make.Ident( param.name ) ) ) );
        }

        JCMethodDecl ctor = make.MethodDef(
          make.Modifiers( Flags.PRIVATE ),
          names.init,
          make.TypeIdent( TypeTag.VOID ),
          List.nil(),
          List.from( ctorParams ),
          List.nil(),
          make.Block( 0L, List.from( ctorBody ) ),
          null );
        newDefs.append( ctor );
      }

      // 3. accessors: public <Type> <param>() { return this.<param>; }
      // Skip accessors that the user already defined.
      for( JCVariableDecl param : params )
      {
        if( existingAccessorNames.contains( param.name ) )
        {
          continue; // user already defined this accessor
        }
        JCMethodDecl accessor = make.MethodDef(
          copyAnnotations( make.Modifiers( Flags.PUBLIC ), param.mods ),
          param.name,
          param.vartype,
          List.nil(),
          List.nil(),
          List.nil(),
          make.Block( 0L, List.of( make.Return( make.Select( make.Ident( names._this ), param.name ) ) ) ),
          null );
        newDefs.append( accessor );
      }

      // append new defs to the class
      tree.defs = tree.defs.appendList( List.from( newDefs ) );

      // Register the new symbols with MemberEnter so javac's later phases see them.
      // MemberEnter.memberEnter(JCTree, Env) is protected, so we use reflection.
      Env<AttrContext> env = Enter.instance( getContext() ).getClassEnv( tree.sym );
      MemberEnter memberEnter = MemberEnter.instance( getContext() );
      try
      {
        Method memberEnterMethod = MemberEnter.class.getDeclaredMethod(
          "memberEnter", JCTree.class, Env.class );
        memberEnterMethod.setAccessible( true );
        for( JCTree addedDef : newDefs )
        {
          try
          {
            memberEnterMethod.invoke( memberEnter, addedDef, env );
          }
          catch( Throwable e )
          {
            // memberEnter failure is non-fatal; javac may still resolve the symbol
          }
        }
      }
      catch( Throwable e )
      {
        // reflection setup failure is non-fatal
      }
    }
  }

  private void reportError( JCTree location, String message )
  {
    report( Diagnostic.Kind.ERROR, location, message );
  }

  /**
   * Retrieve the enum params recorded by the parser for the given enum declaration.
   *
   * <p>The parser runs inside javac's classloader, where {@code EnumParamLists} was loaded as a separate
   * class instance by {@code JavacPlugin}. We must use that same instance (not the one on the application
   * classpath) so the static {@code PARAMS} map is shared. This method uses reflection to locate the
   * correct classloader instance.
   *
   * @param tree the enum's class declaration tree
   * @return the recorded parameter list, or {@code null} if the enum declaration had no parameter list
   */
  private static List<JCVariableDecl> getEnumParams( JCClassDecl tree )
  {
    try
    {
      Class<?> enumParamListsClass = Class.forName(
        "manifold.internal.javac.EnumParamLists",
        false,
        com.sun.tools.javac.parser.JavacParser.class.getClassLoader() );
      Method getMethod = enumParamListsClass.getMethod( "get", JCClassDecl.class );
      return (List<JCVariableDecl>)getMethod.invoke( null, tree );
    }
    catch( Throwable e )
    {
      System.err.println( "[EnumProcessor] getEnumParams error: " + e );
      return null;
    }
  }

  private void report( Diagnostic.Kind kind, JCTree location, String message )
  {
    IssueReporter<JavaFileObject> reporter = new IssueReporter<>( _javacTask::getContext );
    JavaFileObject file = getCompilationUnit() != null ? getCompilationUnit().getSourceFile() : null;
    reporter.report( new JavacDiagnostic( file, kind, location.getStartPosition(), 0, 0, message ) );
  }
}