package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("TraceValue Unit Tests")
public class TraceValueTest {

    @Nested
    @DisplayName("Primitive & Reference Records")
    class PrimitiveAndReferenceTests {

        @Test
        void testObject() {
            ExecutionSnapshot.Field field = new ExecutionSnapshot.Field(true, "int", "x",
                    new TraceValue.Primitive.Integer(10));
            TraceValue.Object obj = new TraceValue.Object("com.example.Foo", List.of(field));
            assertThat(obj.classFqn()).isEqualTo("com.example.Foo");
            assertThat(obj.enumConstant()).isEmpty();
            assertThat(obj.fields()).containsExactly(field);
        }

        @Test
        void testCollection() {
            TraceValue.Collection col1 = new TraceValue.Collection(
                    List.of(new TraceValue.String("a"), new TraceValue.String("b")));
            assertThat(col1.typeName()).isEqualTo("java.util.Collection");
            assertThat(col1.value()).hasSize(2);

            TraceValue.Collection col2 = new TraceValue.Collection("java.util.HashSet",
                    List.of(new TraceValue.String("c")));
            assertThat(col2.typeName()).isEqualTo("java.util.HashSet");
            assertThat(col2.value()).hasSize(1);
        }

        @Test
        void testMap() {
            TraceValue.Map map1 = new TraceValue.Map(
                    Map.of(new TraceValue.Reference(1L), new TraceValue.Reference(2L)));
            assertThat(map1.typeName()).isEqualTo("java.util.Map");
            assertThat(map1.value()).hasSize(1);

            TraceValue.Map map2 = new TraceValue.Map("java.util.HashMap",
                    Map.of(new TraceValue.Reference(3L), new TraceValue.Reference(4L)));
            assertThat(map2.typeName()).isEqualTo("java.util.HashMap");
            assertThat(map2.value()).hasSize(1);
        }

    }
}
