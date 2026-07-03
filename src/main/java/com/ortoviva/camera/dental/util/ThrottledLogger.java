package com.ortoviva.camera.dental.util;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Throttled logging helper, equivalent to ROS {@code ROS_WARN_THROTTLE} /
 * {@code ROS_INFO_THROTTLE}: emits at most one log line per {@code key} within
 * a {@code periodSec} window. The {@code key} plays the role of the C++ call
 * site so independent log sites throttle independently.
 */
public final class ThrottledLogger {

    private static final ThrottledLogger INSTANCE = new ThrottledLogger();
    private static final Logger LOG = Logger.getLogger("com.ortoviva.camera.dental.throttled");

    private final Map<String, Long> lastLogNanos = new ConcurrentHashMap<>();

    private ThrottledLogger() { }

    public static ThrottledLogger instance() { return INSTANCE; }

    public void warn(String key, double periodSec, String fmt, Object... args) {
        log(Level.WARNING, key, periodSec, fmt, args);
    }

    public void info(String key, double periodSec, String fmt, Object... args) {
        log(Level.INFO, key, periodSec, fmt, args);
    }

    private void log(Level level, String key, double periodSec, String fmt, Object... args) {
        long now = System.nanoTime();
        Long last = lastLogNanos.get(key);
        if (last != null && (now - last) / 1e9 < periodSec) return;
        lastLogNanos.put(key, now);
        LOG.log(level, String.format(fmt, args));
    }
}
