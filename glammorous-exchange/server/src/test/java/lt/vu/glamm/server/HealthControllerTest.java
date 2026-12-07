package lt.vu.glamm.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;

class HealthControllerTest {
    @Test void returnsUp() {
        assertEquals("UP", new HealthController().health().get("status"));
    }
}
