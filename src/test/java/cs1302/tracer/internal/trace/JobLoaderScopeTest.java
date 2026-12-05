package cs1302.tracer.internal.trace;

import static cs1302.tracer.internal.trace.JdiValueContractTest.mirror;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.jdi.ClassLoaderReference;
import com.sun.jdi.ReferenceType;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JobLoaderScopeTest {

    private static ReferenceType type(ClassLoaderReference loader) {
        Map<String, Object> values = new HashMap<>();
        values.put("classLoader", loader);
        return mirror(ReferenceType.class, values);
    }

    @Test
    void firstAdmittedTypePinsTheJobLoader() {
        ClassLoaderReference job = mirror(ClassLoaderReference.class, Map.of());
        ClassLoaderReference other = mirror(ClassLoaderReference.class, Map.of());
        JobLoaderScope scope = new JobLoaderScope();

        assertThat(scope.owns(other)).as("nothing is pinned yet").isTrue();
        assertThat(scope.admit(type(job))).isTrue();
        assertThat(scope.admit(type(job))).as("later types from the job loader").isTrue();
        assertThat(scope.admit(type(other))).as("a copy defined by another loader").isFalse();
        assertThat(scope.admit(type(null))).as("the bootstrap loader never defines submitted classes").isFalse();

        assertThat(scope.owns(job)).isTrue();
        assertThat(scope.owns(other)).isFalse();
        assertThat(scope.owns(null)).as("JDK code, such as input readers").isTrue();
    }
}
