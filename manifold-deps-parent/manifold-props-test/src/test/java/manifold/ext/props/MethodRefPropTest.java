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

import manifold.ext.props.rt.api.val;
import manifold.ext.props.rt.api.var;
import org.junit.Test;

import java.util.Optional;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;

public class MethodRefPropTest
{
  public static class Person
  {
    @val String name = "bob";
    @var int age = 42;
  }

  @Test
  public void testMethodRefForProperty()
  {
    Person p = new Person();

    // Property is used as getter
    assertEquals( "bob", Optional.of(p).map( Person::name ).map(String::trim).map(String::trim).orElse( "" ));
    assertEquals( "bob", Optional.of(p).map( Person::name ).map(v -> v.trim()).orElse( "" ));
    Function<Person, String> getName = Person::name;
    assertEquals( "bob", getName.apply( p ) );
    assertEquals( 42, Stream.of(p).mapToInt( Person::age).sum() );

    // Property is used as setter
    IntStream.of( 40 ).forEach( p::age );
    assertEquals( 40, p.age );
  }
}