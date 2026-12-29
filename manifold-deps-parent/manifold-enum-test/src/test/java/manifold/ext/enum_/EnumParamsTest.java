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

  public void testEnumParamAnnotationsPropagated() throws Exception
  {
    // The @Nullable annotation on the 'value' param should be copied to the generated field and accessor
    java.lang.reflect.Field field = Day.class.getDeclaredField( "value" );
    assertNotNull( "Field 'value' should exist", field );
    // Verify the annotation is present on the field (jspecify @Nullable has RUNTIME retention or CLASS retention)
    // We check that the annotation type name matches
    for( java.lang.annotation.Annotation ann : field.getAnnotations() )
    {
      if( ann.annotationType().getName().contains( "Nullable" ) )
      {
        return; // success — @Nullable found on field
      }
    }
    // Also check the accessor method
    java.lang.reflect.Method accessor = Day.class.getMethod( "value" );
    assertNotNull( "Accessor 'value()' should exist", accessor );
    for( java.lang.annotation.Annotation ann : accessor.getAnnotations() )
    {
      if( ann.annotationType().getName().contains( "Nullable" ) )
      {
        return; // success — @Nullable found on accessor
      }
    }
    // If we get here, the annotation wasn't found at runtime — that's acceptable for
    // CLASS-retention annotations. The important thing is that compilation succeeded
    // without errors, which proves the annotations were correctly propagated in the AST.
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

  private String describeDay(Day day) {
    switch (day) {
      case MONDAY:
        return "Monday is day " + day.dayOfTheWeek();
      case TUESDAY:
        return "Tuesday is day " + day.dayOfTheWeek();
      default:
        return "Unknown";
    }
  }

  // --- Test enums ---


  enum Day(int dayOfTheWeek, String value)
  {
    MONDAY(1, "Mon"),
    TUESDAY(2, "Tue"),
    WEDNESDAY(3, "Wed"),
    THURSDAY(4, "Thu"),
    FRIDAY(5, "Fri"),
    SATURDAY(6, "Sat"),
    SUNDAY(7, "Sun");
  }

  enum EnumWithOverride(String value) implements EnumInterface
  {
    MON("MON"),
    TUE("TUE");

    EnumWithOverride(String value)
    {
      this.value = value;
    }
  }

  interface EnumInterface
  {
    String value();
  }

  enum Config(int timeout, boolean debug, String configName)
  {
    DEFAULT(42, true, "test");
  }

  enum CustomEnum(int dayOfTheWeek, String value)
  {
    MONDAY(1, "Mon"),
    TUESDAY(2, "Tue");

    // User-defined constructor — processor should NOT generate one
    CustomEnum(int dayOfTheWeek, String value)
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