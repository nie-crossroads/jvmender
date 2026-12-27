package fixture;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AnnotationsTest {
    @Test
    void nullableIsAnAnnotation() {
        assertTrue(Nullable.class.isAnnotation());
    }
}
