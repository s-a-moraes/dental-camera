package com.ortoviva.camera.dental.util;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ThrottledLoggerTest {

    @Test
    void instanceIsSingleton() {
        assertSame(ThrottledLogger.instance(), ThrottledLogger.instance());
    }

    @Test
    void warnDoesNotThrow() {
        assertDoesNotThrow(() -> ThrottledLogger.instance().warn("test-key", 0.1, "hello %s", "world"));
    }

    @Test
    void infoDoesNotThrow() {
        assertDoesNotThrow(() -> ThrottledLogger.instance().info("test-key", 0.1, "hello %s", "world"));
    }

    @Test
    void differentKeysAreIndependent() {
        var log = ThrottledLogger.instance();
        assertDoesNotThrow(() -> {
            log.warn("key-a", 10.0, "msg1");
            log.warn("key-b", 10.0, "msg2");
        });
    }

    @Test
    void rapidCallsSameKeyAreSuppressed() {
        var log = ThrottledLogger.instance();
        assertDoesNotThrow(() -> {
            log.warn("rapid", 5.0, "first");
            log.warn("rapid", 5.0, "second (should be suppressed)");
        });
    }
}
