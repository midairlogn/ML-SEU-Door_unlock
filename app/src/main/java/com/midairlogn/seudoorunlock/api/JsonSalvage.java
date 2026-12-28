package com.midairlogn.seudoorunlock.api;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Salvage extraction of strongly-formatted fields from a JSON payload that the strict
 * parser rejected. The business server runs behind replicas that occasionally return
 * payloads with dirty bytes inside string values, which makes JSON parsing fail
 * mid-document. Every value extracted here must still pass the caller's format checks
 * (64-hex credentials, positive integer ids), so a salvage hit is never treated as
 * valid data when it is not.
 */
public final class JsonSalvage {

    private JsonSalvage() {}

    /** First matching key's string value, searched in key order; empty when absent. */
    public static String findString(String raw, String... keys) {
        if (raw == null || raw.isEmpty()) return "";
        for (String key : keys) {
            String value = salvageStringField(raw, key);
            if (value != null && !value.isEmpty()) return value;
        }
        return "";
    }

    /** First matching key's positive integer value, searched in key order; 0 when absent. */
    public static int findPositiveInt(String raw, String... keys) {
        if (raw == null || raw.isEmpty()) return 0;
        for (String key : keys) {
            Long value = salvageIntField(raw, key);
            if (value != null && value > 0 && value <= Integer.MAX_VALUE) return value.intValue();
        }
        return 0;
    }

    /** {@code "key" : "value"} — values may carry standard JSON escapes, no control characters. */
    private static String salvageStringField(String text, String key) {
        Pattern pattern = Pattern.compile(
            "\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\\\x00-\\x1F]|\\\\.)*)\"");
        Matcher matcher = pattern.matcher(text);
        if (!matcher.find()) return null;
        return unescape(matcher.group(1));
    }

    /** {@code "key" : 123} */
    private static Long salvageIntField(String text, String key) {
        Pattern pattern = Pattern.compile(
            "\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
        Matcher matcher = pattern.matcher(text);
        if (!matcher.find()) return null;
        try {
            return Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String unescape(String raw) {
        return raw.replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\/", "/")
            .replace("\\n", "\n")
            .replace("\\r", "\r")
            .replace("\\t", "\t");
    }
}
