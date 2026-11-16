package dev.kim2091.photondlssrr.core;

import java.util.function.BiConsumer;

/** Log sink shared by the mod and the offline harness. */
public final class RrLog {
    public enum Level { INFO, WARN, ERROR }

    private static volatile BiConsumer<Level, String> sink = (level, message) ->
        System.out.println("[PhaseRR] " + level + " " + message);

    private RrLog() {
    }

    public static void setSink(BiConsumer<Level, String> newSink) {
        sink = newSink;
    }

    public static void info(String message) {
        sink.accept(Level.INFO, message);
    }

    public static void warn(String message) {
        sink.accept(Level.WARN, message);
    }

    public static void error(String message) {
        sink.accept(Level.ERROR, message);
    }

    public static void error(String message, Throwable t) {
        sink.accept(Level.ERROR, message + ": " + t);
        for (StackTraceElement e : t.getStackTrace()) {
            sink.accept(Level.ERROR, "    at " + e);
        }
    }
}
