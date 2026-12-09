package io.codekoll.rules.frameworks;

import io.codekoll.engine.testing.RuleTestHarness;
import org.junit.jupiter.api.Test;

/**
 * CK-SEALED-SUBTYPES-DRIFT and CK-RECORD-BINDING-TRAP (issue #118). Jackson, JAXB, JPA and Spring
 * Boot annotations are local stand-ins: the pack matches by simple name.
 */
class BindingContractRulesTest {

  private static final String JACKSON = """
        @interface JsonSubTypes {
          Type[] value();
          @interface Type {
            Class<?> value();
            String name() default "";
          }
        }
        @interface JsonTypeInfo {
          Id use();
          enum Id { NAME, CLASS, MINIMAL_CLASS, DEDUCTION }
        }
        @interface XmlSeeAlso {
          Class<?>[] value();
        }
      """;

  @Test
  void annotationListMissingAPermittedSubtypeFlagged() {
    RuleTestHarness.assertFixture(new SealedSubtypesDriftRule(), "P1", """
        class P1 {
        %s
          @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
          @JsonSubTypes({ // :: CK-SEALED-SUBTYPES-DRIFT
              @JsonSubTypes.Type(value = Circle.class, name = "circle"),
              @JsonSubTypes.Type(Square.class)
          })
          sealed interface Shape permits Circle, Square, Triangle {}
          record Circle(double r) implements Shape {}
          record Square(double side) implements Shape {}
          record Triangle(double base, double height) implements Shape {}

          @XmlSeeAlso({Card.class}) // :: CK-SEALED-SUBTYPES-DRIFT
          abstract static sealed class Payment permits Card, Wallet {}
          static final class Card extends Payment {}
          static final class Wallet extends Payment {}

          @JsonSubTypes({@JsonSubTypes.Type(Cat.class)}) // :: CK-SEALED-SUBTYPES-DRIFT
          sealed interface Animal permits Mammal {}
          sealed interface Mammal extends Animal permits Cat, Dog {}
          record Cat() implements Mammal {}
          record Dog() implements Mammal {}
        }
        """.formatted(JACKSON));
  }

  @Test
  void completeListsAndClassIdsAllowed() {
    RuleTestHarness.assertFixture(new SealedSubtypesDriftRule(), "N1", """
        class N1 {
        %s
          @JsonSubTypes({@JsonSubTypes.Type(Circle.class), @JsonSubTypes.Type(Square.class)})
          sealed interface Shape permits Circle, Square {}
          record Circle(double r) implements Shape {}
          record Square(double side) implements Shape {}

          @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
          @JsonSubTypes({@JsonSubTypes.Type(Card.class)})
          sealed interface Payment permits Card, Wallet {}
          record Card() implements Payment {}
          record Wallet() implements Payment {}

          @JsonSubTypes({@JsonSubTypes.Type(Cat.class), @JsonSubTypes.Type(Dog.class)})
          sealed interface Animal permits Mammal {}
          sealed interface Mammal extends Animal permits Cat, Dog {}
          record Cat() implements Mammal {}
          record Dog() implements Mammal {}

          @JsonSubTypes({@JsonSubTypes.Type(Base.class)})
          sealed interface Open permits Base, Plugin {}
          record Base() implements Open {}
          non-sealed interface Plugin extends Open {}

          @JsonSubTypes({@JsonSubTypes.Type(Leaf.class)})
          interface NotSealed {}
          record Leaf() implements NotSealed {}
          record Other() implements NotSealed {}
        }
        """.formatted(JACKSON));
  }

  private static final String GSON = """
        static class RuntimeTypeAdapterFactory<T> {
          static <T> RuntimeTypeAdapterFactory<T> of(Class<T> base) { return null; }
          static <T> RuntimeTypeAdapterFactory<T> of(Class<T> base, String field) { return null; }
          RuntimeTypeAdapterFactory<T> registerSubtype(Class<? extends T> type) { return this; }
          RuntimeTypeAdapterFactory<T> registerSubtype(Class<? extends T> type, String label) { return this; }
        }
        static class GsonBuilder {
          GsonBuilder registerTypeAdapterFactory(Object factory) { return this; }
        }
        sealed interface Shape permits Circle, Square, Triangle {}
        record Circle(double r) implements Shape {}
        record Square(double side) implements Shape {}
        record Triangle(double base) implements Shape {}
      """;

  /**
   * Gson's RuntimeTypeAdapterFactory registers subtypes in code (#134): a permitted subtype left out
   * fails at run time ("cannot serialize ...; did you forget to register a subtype?").
   */
  @Test
  void gsonRegistrationMissingAPermittedSubtypeFlagged() {
    RuleTestHarness.assertFixture(new SealedSubtypesDriftRule(), "P3", """
        class P3 {
        %s
          void chained(GsonBuilder gson) {
            gson.registerTypeAdapterFactory(
                RuntimeTypeAdapterFactory.of(Shape.class, "type") // :: CK-SEALED-SUBTYPES-DRIFT
                .registerSubtype(Circle.class, "circle")
                .registerSubtype(Square.class));
          }
          void local(GsonBuilder gson) {
            var shapes = RuntimeTypeAdapterFactory.of(Shape.class); // :: CK-SEALED-SUBTYPES-DRIFT
            shapes.registerSubtype(Circle.class).registerSubtype(Triangle.class);
            gson.registerTypeAdapterFactory(shapes);
          }
        }
        """.formatted(GSON));
  }

  /**
   * Silent when every permitted subtype is registered, and whenever the registration is not all in
   * view: a factory returned, handed to another method or registered with a non-literal class may
   * get its other subtypes elsewhere.
   */
  @Test
  void gsonRegistrationCompleteOrOutOfViewAllowed() {
    RuleTestHarness.assertFixture(new SealedSubtypesDriftRule(), "N3", """
        class N3 {
        %s
          sealed interface Animal permits Mammal {}
          sealed interface Mammal extends Animal permits Cat, Dog {}
          record Cat() implements Mammal {}
          record Dog() implements Mammal {}
          interface Open {}
          record Leaf() implements Open {}
          static class Factory {
            static <T> RuntimeTypeAdapterFactory<T> of(Class<T> base) { return null; }
          }
          void complete(GsonBuilder gson) {
            gson.registerTypeAdapterFactory(RuntimeTypeAdapterFactory.of(Shape.class)
                .registerSubtype(Circle.class).registerSubtype(Square.class).registerSubtype(Triangle.class));
            gson.registerTypeAdapterFactory(RuntimeTypeAdapterFactory.of(Animal.class)
                .registerSubtype(Cat.class).registerSubtype(Dog.class));
            gson.registerTypeAdapterFactory(RuntimeTypeAdapterFactory.of(Open.class).registerSubtype(Leaf.class));
            gson.registerTypeAdapterFactory(Factory.of(Shape.class).registerSubtype(Circle.class));
          }
          RuntimeTypeAdapterFactory<Shape> returned() {
            return RuntimeTypeAdapterFactory.of(Shape.class).registerSubtype(Circle.class);
          }
          void handedOn(GsonBuilder gson) {
            RuntimeTypeAdapterFactory<Shape> shapes = RuntimeTypeAdapterFactory.of(Shape.class);
            shapes.registerSubtype(Circle.class);
            more(shapes);
            gson.registerTypeAdapterFactory(shapes);
          }
          void more(RuntimeTypeAdapterFactory<Shape> shapes) {
            shapes.registerSubtype(Square.class).registerSubtype(Triangle.class);
          }
          void computed(GsonBuilder gson, Class<? extends Shape> extra) {
            gson.registerTypeAdapterFactory(RuntimeTypeAdapterFactory.of(Shape.class)
                .registerSubtype(Circle.class).registerSubtype(extra));
          }
        }
        """.formatted(GSON));
  }

  private static final String MAPPER = """
        static class ObjectMapper {
          ObjectMapper registerSubtypes(Class<?>... classes) { return this; }
          ObjectMapper registerSubtypes(NamedType... types) { return this; }
          ObjectMapper registerModule(Object module) { return this; }
          <T> T readValue(String json, Class<T> type) { return null; }
        }
        static class JsonMapper extends ObjectMapper {}
        static class NamedType {
          NamedType(Class<?> type) {}
          NamedType(Class<?> type, String name) {}
        }
        sealed interface Shape permits Circle, Square, Triangle {}
        record Circle(double r) implements Shape {}
        record Square(double side) implements Shape {}
        record Triangle(double base) implements Shape {}
        sealed interface Animal permits Mammal {}
        sealed interface Mammal extends Animal permits Cat, Dog {}
        record Cat() implements Mammal {}
        record Dog() implements Mammal {}
      """;

  /**
   * Jackson's ObjectMapper.registerSubtypes (#134) names no base type: the base is the registered
   * classes' outermost sealed supertype, and a permitted subtype never registered fails to read
   * back with InvalidTypeIdException.
   */
  @Test
  void jacksonRegistrationMissingAPermittedSubtypeFlagged() {
    RuleTestHarness.assertFixture(new SealedSubtypesDriftRule(), "P4", """
        class P4 {
        %s
          Shape classes(String json) throws Exception {
            var mapper = new ObjectMapper(); // :: CK-SEALED-SUBTYPES-DRIFT
            mapper.registerSubtypes(Circle.class, Square.class);
            return mapper.readValue(json, Shape.class);
          }
          void named() {
            JsonMapper mapper = new JsonMapper(); // :: CK-SEALED-SUBTYPES-DRIFT
            mapper.registerSubtypes(new NamedType(Circle.class, "circle"));
            mapper.registerSubtypes(new NamedType(Triangle.class));
          }
          void nested() {
            ObjectMapper mapper = new ObjectMapper(); // :: CK-SEALED-SUBTYPES-DRIFT
            mapper.registerSubtypes(Cat.class);
          }
        }
        """.formatted(MAPPER));
  }

  /**
   * Silent when every permitted subtype is registered, when the base lists its subtypes itself or
   * writes class names, and whenever registrations may happen out of view: a mapper handed on,
   * returned, given a module, or registering a computed class.
   */
  @Test
  void jacksonRegistrationCompleteOrOutOfViewAllowed() {
    RuleTestHarness.assertFixture(new SealedSubtypesDriftRule(), "N4", """
        class N4 {
        %s
          @interface JsonSubTypes {
            Type[] value();
            @interface Type {
              Class<?> value();
            }
          }
          @interface JsonTypeInfo {
            Id use();
            enum Id { NAME, CLASS }
          }
          // The annotation check still reports the partial list, though registerSubtypes below
          // completes it: registrations can be anywhere in the program (#208). The registration
          // check adds no second finding for an annotated base.
          @JsonSubTypes({@JsonSubTypes.Type(Card.class)}) // :: CK-SEALED-SUBTYPES-DRIFT
          sealed interface Payment permits Card, Wallet {}
          record Card() implements Payment {}
          record Wallet() implements Payment {}
          @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
          sealed interface Event permits Created, Deleted {}
          record Created() implements Event {}
          record Deleted() implements Event {}
          interface Open {}
          record Leaf() implements Open {}
          private final ObjectMapper field = new ObjectMapper();

          void complete() {
            var mapper = new ObjectMapper();
            mapper.registerSubtypes(Circle.class, Square.class);
            mapper.registerSubtypes(new NamedType(Triangle.class, "t"), new NamedType(Cat.class));
            mapper.registerSubtypes(Dog.class, Leaf.class);
          }
          void annotatedOrClassNames() {
            var mapper = new ObjectMapper();
            mapper.registerSubtypes(Wallet.class, Created.class);
          }
          void handedOn() {
            var mapper = new ObjectMapper();
            mapper.registerSubtypes(Circle.class);
            configure(mapper);
          }
          void configure(ObjectMapper mapper) {
            mapper.registerSubtypes(Square.class, Triangle.class);
          }
          ObjectMapper returned() {
            var mapper = new ObjectMapper();
            mapper.registerSubtypes(Circle.class);
            return mapper;
          }
          void module(Object shapesModule) {
            var mapper = new ObjectMapper();
            mapper.registerSubtypes(Circle.class);
            mapper.registerModule(shapesModule);
          }
          void computed(Class<? extends Shape> extra) {
            var mapper = new ObjectMapper();
            mapper.registerSubtypes(Circle.class, extra);
          }
          void ofAField() {
            field.registerSubtypes(Circle.class);
          }
        }
        """.formatted(MAPPER));
  }

  @Test
  void bindingContractTheTypeCannotMeetFlagged() {
    RuleTestHarness.assertFixture(new RecordBindingTrapRule(), "P2", """
        class P2 {
          @interface Entity {}
          @interface ConfigurationProperties {
            String value() default "";
          }
          @Entity // :: CK-RECORD-BINDING-TRAP
          record Customer(long id, String name) {}

          @ConfigurationProperties("app")
          static class AppProperties {
            private final int port = 8080; // :: CK-RECORD-BINDING-TRAP
            private String host = "localhost";
            public String getHost() {
              return host;
            }
            public void setHost(String host) {
              this.host = host;
            }
            public int getPort() {
              return port;
            }
          }

          @ConfigurationProperties("mail")
          static class MailProperties {
            private final String from; // :: CK-RECORD-BINDING-TRAP
            MailProperties() {
              this("noreply@example.com");
            }
            MailProperties(String from) {
              this.from = from;
            }
            public String getFrom() {
              return from;
            }
          }
        }
        """);
  }

  @Test
  void bindableTypesAllowed() {
    RuleTestHarness.assertFixture(new RecordBindingTrapRule(), "N2", """
        import java.util.ArrayList;
        import java.util.List;
        class N2 {
          @interface Entity {}
          @interface Embeddable {}
          @interface ConfigurationProperties {
            String value() default "";
          }
          @interface ConstructorBinding {}
          @Embeddable
          record Address(String street, String city) {}

          @Entity
          static class Customer {
            private long id;
            protected Customer() {}
          }

          @ConfigurationProperties("app")
          record AppProperties(int port, String host) {}

          @ConfigurationProperties("server")
          static class ServerProperties {
            private final int port;
            ServerProperties(int port) {
              this.port = port;
            }
          }

          @ConfigurationProperties("mail")
          static class MailProperties {
            private final String from;
            MailProperties() {
              this("noreply@example.com");
            }
            @ConstructorBinding
            MailProperties(String from) {
              this.from = from;
            }
          }

          @ConfigurationProperties("cache")
          static class CacheProperties {
            private static final int DEFAULT_SIZE = 10;
            private final List<String> names = new ArrayList<>();
            private int size = DEFAULT_SIZE;
            public List<String> getNames() {
              return names;
            }
            public void setSize(int size) {
              this.size = size;
            }
          }
        }
        """);
  }
}
