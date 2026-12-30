# Record-Style Enums

`manifold-enum` lets you declare an enum's parameters directly in its declaration, the same way you would with a `record`. The compiler generates the corresponding fields, constructor, and accessor methods.

```java
enum Day(int dayOfTheWeek, String value) {
  MONDAY(1, "Mon"),
  TUESDAY(2, "Tue"),
  WEDNESDAY(3, "Wed"),
  THURSDAY(4, "Thu"),
  FRIDAY(5, "Fri"),
  SATURDAY(6, "Sat"),
  SUNDAY(7, "Sun");
}
```

Instead of writing the fields, constructor, and accessors by hand:

```java
enum Day {
  MONDAY(1, "Mon"),
  TUESDAY(2, "Tue"),
  WEDNESDAY(3, "Wed"),
  THURSDAY(4, "Thu"),
  FRIDAY(5, "Fri"),
  SATURDAY(6, "Sat"),
  SUNDAY(7, "Sun");

  private int dayOfTheWeek;
  private String value;

  Day(int dayOfTheWeek, String value) {
    this.dayOfTheWeek = dayOfTheWeek;
    this.value = value;
  }

  public int dayOfTheWeek() { 
    return this.dayOfTheWeek; 
  }
  
  public String value() { 
    return this.value; 
  }
}
```

## What gets generated

For `enum Day(int dayOfTheWeek, String value)` the compiler generates:

- a `private` field per parameter: `private int dayOfTheWeek;`, `private String value;`
- a canonical constructor that assigns each field from the arguments
- a record-style accessor per parameter: `public int dayOfTheWeek()`, `public String value()`

## Syntax

The parameter list goes right after the enum name, before `implements` and the body:

```
enum <Name>(<FormalParameterList>) [implements <TypeList>] { <EnumBody> }
```

Each constant supplies arguments for the declared parameters, just like a normal enum constructor.

## Custom constructor and accessors

If you define your own constructor or accessor in the body, the compiler does not generate a duplicate:

```java
enum CustomEnum(int dayOfTheWeek, String value) {
  MONDAY(1, "Mon"),
  TUESDAY(2, "Tue"),
  WEDNESDAY(3, "Wed"),
  THURSDAY(4, "Thu"),
  FRIDAY(5, "Fri"),
  SATURDAY(6, "Sat"),
  SUNDAY(7, "Sun");

  CustomEnum(int dayOfTheWeek, String value) {
    this.dayOfTheWeek = dayOfTheWeek;
    this.value = dayOfTheWeek + " - " + value;
  }

  public int dayOfTheWeek() {
    return this.dayOfTheWeek;
  }
}
```

A user-defined constructor is detected when its parameter count matches the declared list; a user-defined accessor is detected when it is a no-arg method whose name matches a parameter.

## Private fields

Besides the generated parameters, you can still declare your own private fields in the enum body:

```java
enum CustomEnum(int dayOfTheWeek, String value) {
  MONDAY(1, "Mon"),
  TUESDAY(2, "Tue"),
  WEDNESDAY(3, "Wed"),
  THURSDAY(4, "Thu"),
  FRIDAY(5, "Fri"),
  SATURDAY(6, "Sat"),
  SUNDAY(7, "Sun");

  private String label;

  CustomEnum(int dayOfTheWeek, String value) {
    this.dayOfTheWeek = dayOfTheWeek;
    this.value = value;
    this.label = value.toUpperCase();
  }

  // Use this field
}
```

## Accessors

Both method-style accessors and direct property access are supported:

```java
CustomEnum.MONDAY.dayOfTheWeek();  // 1
CustomEnum.MONDAY.value();         // "1 - Mon"
// or
CustomEnum.MONDAY.dayOfTheWeek;    // 1
CustomEnum.MONDAY.value;           // "1 - Mon"
```

## Annotations

Annotations on the parameters (for example `@Nullable`) are copied to the generated fields, constructor parameters, and accessors:

```java
enum Day(int dayOfTheWeek, @Nullable String value) {
  MONDAY(1, "Mon"),
  TUESDAY(2, "Tue"),
  WEDNESDAY(3, "Wed"),
  THURSDAY(4, "Thu"),
  FRIDAY(5, "Fri"),
  SATURDAY(6, "Sat"),
  SUNDAY(7, "Sun");
}
```

## Setup

Add `manifold-enum` to the annotation processor path and enable the Manifold plugin.

### Maven

```xml
<build>
  <plugins>
    <plugin>
      <groupId>org.apache.maven.plugins</groupId>
      <artifactId>maven-compiler-plugin</artifactId>
      <configuration>
        <fork>true</fork>
        <compilerArgs>
          <arg>-Xplugin:Manifold</arg>
        </compilerArgs>
        <annotationProcessorPaths>
          <path>
            <groupId>systems.manifold</groupId>
            <artifactId>manifold-enum</artifactId>
            <version>${manifold.version}</version>
          </path>
        </annotationProcessorPaths>
      </configuration>
    </plugin>
  </plugins>
</build>
```

### Gradle

```groovy
dependencies {
  annotationProcessor 'systems.manifold:manifold-enum:<version>'
  testAnnotationProcessor 'systems.manifold:manifold-enum:<version>'
}

tasks.withType(JavaCompile).configureEach {
  options.compilerArgs += ['-Xplugin:Manifold']
  options.fork = true
}
```

## License

Open source Manifold is free and licensed under the [Apache 2.0](http://www.apache.org/licenses/LICENSE-2.0) license.