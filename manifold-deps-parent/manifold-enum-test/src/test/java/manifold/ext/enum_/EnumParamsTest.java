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

package manifold.ext.enum_;

import junit.framework.TestCase;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

public class EnumParamsTest extends TestCase
{
  public void testSimpleEnumParams()
  {
    assertEquals( 1, Day.MONDAY.dayOfTheWeek() );
    assertEquals( "Mon", Day.MONDAY.value() );

    assertEquals( 2, Day.TUESDAY.dayOfTheWeek );
    assertEquals( "Tue", Day.TUESDAY.value );

    assertEquals( 7, Day.SUNDAY.dayOfTheWeek() );
    assertEquals( "Sun", Day.SUNDAY.value() );
  }

  public void testDirectPropertyAccess()
  {
    // Direct property access (no parentheses) should resolve to the generated accessors.
    assertEquals( 1, Day.MONDAY.dayOfTheWeek );
    assertEquals( "Mon", Day.MONDAY.value );

    assertEquals( 3, Day.WEDNESDAY.dayOfTheWeek );
    assertEquals( "Wed", Day.WEDNESDAY.value );

    assertEquals( 7, Day.SUNDAY.dayOfTheWeek );
    assertEquals( "Sun", Day.SUNDAY.value );
  }

  public void testEnumValues()
  {
    Day[] days = Day.values();
    assertEquals( 7, days.length );
    assertEquals( Day.MONDAY, days[0] );
    assertEquals( Day.SUNDAY, days[6] );
  }

  public void testEnumOrdinals()
  {
    assertEquals( 0, Day.MONDAY.ordinal() );
    assertEquals( 1, Day.TUESDAY.ordinal() );
    assertEquals( 6, Day.SUNDAY.ordinal() );
  }

  public void testEnumName()
  {
    assertEquals( "MONDAY", Day.MONDAY.name() );
    assertEquals( "SUNDAY", Day.SUNDAY.name() );
  }

  public void testEnumWithInterface()
  {
    assertEquals( "MON", EnumWithOverride.MON.value() );
    assertEquals( "TUE", EnumWithOverride.TUE.value() );
  }

  public void testEnumSwitch()
  {
    String result = describeDay( Day.MONDAY );
    assertEquals( "Monday is day 1", result );
  }

  private String describeDay( Day day )
  {
    switch( day )
    {
      case MONDAY:
        return "Monday is day " + day.dayOfTheWeek();
      case TUESDAY:
        return "Tuesday is day " + day.dayOfTheWeek();
      default:
        return "Unknown";
    }
  }

  public void testPrivateHiddenField() throws Exception
  {
    // WithHiddenField declares a user-defined private field alongside the generated params.
    // The generated constructor/accessors still work, and the hidden field is set by the
    // user-defined constructor.
    assertEquals( 1, WithHiddenField.MONDAY.dayOfTheWeek() );
    assertEquals( "MON", WithHiddenField.MONDAY.label() );
    assertEquals( 2, WithHiddenField.TUESDAY.dayOfTheWeek() );
    assertEquals( "TUE", WithHiddenField.TUESDAY.label() );

    // Verify the private 'label' field actually exists and is private (i.e. not exposed).
    java.lang.reflect.Field labelField = WithHiddenField.class.getDeclaredField( "label" );
    assertNotNull( "Private field 'label' should exist", labelField );
    assertTrue( "Field 'label' should be private",
      java.lang.reflect.Modifier.isPrivate( labelField.getModifiers() ) );

    // Verify the hidden field is set correctly per constant, via reflection.
    labelField.setAccessible( true );
    assertEquals( "MON", labelField.get( WithHiddenField.MONDAY ) );
    assertEquals( "TUE", labelField.get( WithHiddenField.TUESDAY ) );

    // The generated param fields should also exist alongside the hidden field.
    assertNotNull( WithHiddenField.class.getDeclaredField( "dayOfTheWeek" ) );
    assertNotNull( WithHiddenField.class.getDeclaredField( "value" ) );
  }

  public void testEnumParamAnnotationsPropagated() throws Exception
  {
    // Annotated has a @Nullable param — the annotation should be copied to the generated
    // field and accessor. jspecify @Nullable has RUNTIME retention, so we can verify it.
    java.lang.reflect.Field field = Annotated.class.getDeclaredField( "value" );
    assertNotNull( "Field 'value' should exist", field );
    assertTrue( "@Nullable should be propagated to the generated field",
      hasNullable( field.getAnnotations() ) );

    java.lang.reflect.Method accessor = Annotated.class.getMethod( "value" );
    assertNotNull( "Accessor 'value()' should exist", accessor );
    assertTrue(
      "@Nullable should be propagated to the generated accessor",
      hasNullable( accessor.getAnnotations() ) );
  }

  private static boolean hasNullable( java.lang.annotation.Annotation[] annotations )
  {
    return Arrays.stream( annotations ).anyMatch( anno -> anno.annotationType().getName().contains( "Nullable" ) );
  }

  public void testEnumWithUserDefinedConstructorAndAccessor()
  {
    // CustomEnum has a user-defined constructor and accessor — the processor should NOT
    // generate its own constructor or the dayOfWeek() accessor.
    assertEquals( 1, CustomEnum.MONDAY.dayOfTheWeek() );
    assertEquals( "1 - Mon", CustomEnum.MONDAY.value() );
    assertEquals( 2, CustomEnum.TUESDAY.dayOfTheWeek() );
    assertEquals( "2 - Tue", CustomEnum.TUESDAY.value() );
  }

  // --- Test enums ---


  enum Day( int dayOfTheWeek, String value )
  {
    MONDAY( 1, "Mon" ),
    TUESDAY( 2, "Tue" ),
    WEDNESDAY( 3, "Wed" ),
    THURSDAY( 4, "Thu" ),
    FRIDAY( 5, "Fri" ),
    SATURDAY( 6, "Sat" ),
    SUNDAY( 7, "Sun" );
  }

  enum EnumWithOverride( String value ) implements EnumInterface
  {
    MON( "MON" ),
    TUE( "TUE" );

    EnumWithOverride( String value )
    {
      this.value = value;
    }
  }

  interface EnumInterface
  {
    String value();
  }

  enum Annotated( int dayOfTheWeek, @Nullable String value )
  {
    MONDAY( 1, "Mon" );
  }

  enum WithHiddenField( int dayOfTheWeek, String value )
  {
    MONDAY( 1, "Mon" ),
    TUESDAY( 2, "Tue" );

    private String label;

    WithHiddenField( int dayOfTheWeek, String value )
    {
      this.dayOfTheWeek = dayOfTheWeek;
      this.value = value;
      this.label = value.toUpperCase();
    }

    public String label()
    {
      return this.label;
    }
  }

  enum CustomEnum( int dayOfTheWeek, String value )
  {
    MONDAY( 1, "Mon" ),
    TUESDAY( 2, "Tue" );

    // User-defined constructor — processor should NOT generate one
    CustomEnum( int dayOfTheWeek, String value )
    {
      this.dayOfTheWeek = dayOfTheWeek;
      this.value = dayOfTheWeek + " - " + value;
    }

    // User-defined accessor — processor should NOT generate dayOfTheWeek()
    public int dayOfTheWeek()
    {
      return this.dayOfTheWeek;
    }
  }
}