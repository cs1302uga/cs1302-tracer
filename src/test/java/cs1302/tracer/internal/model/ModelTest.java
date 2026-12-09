package cs1302.tracer.internal.model;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Model Records")
public class ModelTest {

    @Test
    void rawModernRootsNormalizeNullInputWithoutCompilation() {
        String source = "public class Helper {}";
        var sequence = new cs1302.tracer.internal.model.modern.Trace(source, null, List.of());
        var selected = new cs1302.tracer.internal.model.modern.Trace(source, null, Map.of());
        for (var trace : List.of(sequence, selected)) {
            assertThat(trace.stdin()).isEmpty();
            assertThat(trace.code()).isEqualTo(source);
            assertThat(trace.entryFile()).isEqualTo("Helper.java");
            assertThat(trace.sources()).containsExactlyEntriesOf(Map.of("Helper.java", source));
        }
        assertThat(sequence.steps()).isEmpty();
        assertThat(sequence.breakpoints()).isNull();
        assertThat(selected.steps()).isNull();
        assertThat(selected.breakpoints()).isEmpty();
    }
}
