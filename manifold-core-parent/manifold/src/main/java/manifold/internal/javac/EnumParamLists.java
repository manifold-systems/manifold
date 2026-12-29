/*
 * Copyright (c) 2026 - Manifold Systems LLC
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

package manifold.internal.javac;

import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.JCClassDecl;
import com.sun.tools.javac.tree.JCTree.JCVariableDecl;
import com.sun.tools.javac.util.List;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Side-channel that carries the parameter list declared on an enum declaration (e.g. {@code enum Day(int x, String y)})
 * from the parser to the {@code EnumProcessor} desugaring step.
 *
 * <h3>Why this exists</h3>
 * <p>javac's grammar has no production for a parameter list on an enum declaration, so {@code ManJavacParser}
 * captures it during parsing and records it here, keyed by the enum's {@link JCClassDecl} tree. Because
 * {@code JCClassDecl} has no field for this data and the parser runs in a separate compilation phase from the
 * desugaring, a shared map is the simplest reliable hand-off.
 *
 * <h3>Key design decisions</h3>
 * <ul>
 *   <li><b>Identity-based keys:</b> The map uses {@link IdentityHashMap} because AST nodes are mutable and
 *       not safe as map keys by value. Tree identity is stable within a single compilation unit.</li>
 *   <li><b>Classloader isolation:</b> This class is loaded into javac's own classloader (alongside
 *       {@code ManJavacParser}) by {@code JavacPlugin}. It must not depend on any Manifold runtime classes
 *       beyond the JDK compiler internals, since it runs inside javac's classloader.</li>
 *   <li><b>Lifecycle:</b> Entries are added by the parser during {@code PARSE} and consumed by
 *       {@code EnumProcessor} during {@code ENTER:finished}. The {@link #remove} method ensures entries
 *       do not leak across compilation rounds.</li>
 * </ul>
 */
public class EnumParamLists
{
  private static final Map<JCTree, List<JCVariableDecl>> PARAMS = new IdentityHashMap<>();

  private EnumParamLists()
  {
  }

  /**
   * Record the parameter list parsed for the given enum declaration.
   *
   * <p>Called by {@code ManJavacParser} during the {@code PARSE} phase when a record-style enum parameter
   * list is detected.
   *
   * @param enumDecl the enum's class declaration tree (used as an identity-based key)
   * @param params   the parsed formal parameters declared on the enum, may be empty but not null
   */
  public static void put( JCClassDecl enumDecl, List<JCVariableDecl> params )
  {
    PARAMS.put( enumDecl, params );
  }

  /**
   * Retrieve the recorded parameter list for the given enum declaration.
   *
   * <p>Called by {@code EnumProcessor} during the {@code ENTER:finished} phase to retrieve the parameter
   * list that was recorded by the parser.
   *
   * @param enumDecl the enum's class declaration tree (used as an identity-based key)
   * @return the recorded parameter list, or {@code null} if the enum declaration had no parameter list
   */
  public static List<JCVariableDecl> get( JCClassDecl enumDecl )
  {
    return PARAMS.get( enumDecl );
  }

  /**
   * Remove and return the recorded parameter list for the given enum declaration.
   *
   * <p>Used by the desugaring step so the entry does not leak across compilation rounds. After this call,
   * subsequent calls to {@link #get} for the same declaration will return {@code null}.
   *
   * @param enumDecl the enum's class declaration tree (used as an identity-based key)
   * @return the recorded parameter list, or {@code null} if none was recorded
   */
  public static List<JCVariableDecl> remove( JCClassDecl enumDecl )
  {
    return PARAMS.remove( enumDecl );
  }

  /**
   * Clear all recorded parameter lists. Intended for use between compilation rounds to avoid stale entries.
   */
  public static void clear()
  {
    PARAMS.clear();
  }
}