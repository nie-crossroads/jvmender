package fixture;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApiTest {
    @Test
    void rootLoggerNameIsStable() {
        assertEquals("ROOT", Logger.ROOT_LOGGER_NAME);
    }
}
