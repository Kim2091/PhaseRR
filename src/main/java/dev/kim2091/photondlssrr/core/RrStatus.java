package dev.kim2091.photondlssrr.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Named status lines shown in the config screen; each update is also logged. */
public final class RrStatus {
    private static final Map<String, String> LINES = Collections.synchronizedMap(new LinkedHashMap<>());

    private RrStatus() {
    }

    public static void set(String key, String value) {
        LINES.put(key, value);
        RrLog.info(key + ": " + value);
    }

    /** Sets a line and logs it only when its value changed. */
    public static void setIfChanged(String key, String value) {
        String old = LINES.put(key, value);
        if (!value.equals(old)) {
            RrLog.info(key + ": " + value);
        }
    }

    public static void remove(String key) {
        LINES.remove(key);
    }

    public static void setQuiet(String key, String value) {
        LINES.put(key, value);
    }

    public static String get(String key) {
        return LINES.get(key);
    }

    public static List<String> lines() {
        synchronized (LINES) {
            List<String> out = new ArrayList<>(LINES.size());
            LINES.forEach((k, v) -> out.add(k + ": " + v));
            return out;
        }
    }
}
