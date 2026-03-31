package com.pranav.screenreader;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Centralized logger for the Screen Reader app.
 * All logs go through here so we can:
 *   1. Control verbosity in one place
 *   2. Keep an in-memory ring buffer for on-device debug viewing
 *   3. Prefix every message with a component tag for easy filtering
 *
 * Usage:  AppLogger.d("MyComponent", "something happened, value=%d", 42);
 *
 * Logcat filter:  adb logcat -s ScreenReader:*
 */
public class AppLogger {

    private static final String GLOBAL_TAG = "ScreenReader";

    // In-memory ring buffer (last N entries) — useful for a future debug screen
    private static final int MAX_ENTRIES = 500;
    private static final List<String> logBuffer = new ArrayList<>();
    private static final SimpleDateFormat TIME_FMT =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    // ── Public API ──────────────────────────────────────────────

    public static void v(String component, String msg, Object... args) {
        String formatted = format(component, msg, args);
        Log.v(GLOBAL_TAG, formatted);
        buffer("V", formatted);
    }

    public static void d(String component, String msg, Object... args) {
        String formatted = format(component, msg, args);
        Log.d(GLOBAL_TAG, formatted);
        buffer("D", formatted);
    }

    public static void i(String component, String msg, Object... args) {
        String formatted = format(component, msg, args);
        Log.i(GLOBAL_TAG, formatted);
        buffer("I", formatted);
    }

    public static void w(String component, String msg, Object... args) {
        String formatted = format(component, msg, args);
        Log.w(GLOBAL_TAG, formatted);
        buffer("W", formatted);
    }

    public static void e(String component, String msg, Object... args) {
        String formatted = format(component, msg, args);
        Log.e(GLOBAL_TAG, formatted);
        buffer("E", formatted);
    }

    public static void e(String component, String msg, Throwable t) {
        String formatted = format(component, msg);
        Log.e(GLOBAL_TAG, formatted, t);
        buffer("E", formatted + " | exception=" + t.getMessage());
    }

    /** Lifecycle-specific helper: clearly marks service/activity transitions */
    public static void lifecycle(String component, String event) {
        i(component, "▶ LIFECYCLE: %s", event);
    }

    /** Performance-specific helper: logs durations */
    public static void perf(String component, String operation, long startMs) {
        long elapsed = System.currentTimeMillis() - startMs;
        d(component, "⏱ PERF: %s took %d ms", operation, elapsed);
    }

    // ── In-memory buffer ────────────────────────────────────────

    /** Returns a copy of the current log buffer (newest last). */
    public static synchronized List<String> getLogBuffer() {
        return new ArrayList<>(logBuffer);
    }

    /** Clears the in-memory log buffer. */
    public static synchronized void clearBuffer() {
        logBuffer.clear();
    }

    // ── Internals ───────────────────────────────────────────────

    private static String format(String component, String msg, Object... args) {
        String body = (args != null && args.length > 0) ? String.format(msg, args) : msg;
        return "[" + component + "] " + body;
    }

    private static synchronized void buffer(String level, String formatted) {
        String timestamp = TIME_FMT.format(new Date());
        String entry = timestamp + " " + level + " " + formatted;
        logBuffer.add(entry);
        if (logBuffer.size() > MAX_ENTRIES) {
            logBuffer.remove(0);
        }
    }
}
