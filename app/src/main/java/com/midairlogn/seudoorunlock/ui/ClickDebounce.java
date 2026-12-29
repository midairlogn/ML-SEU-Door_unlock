package com.midairlogn.seudoorunlock.ui;

import android.os.SystemClock;

/**
 * Lightweight click/action debounce guard to prevent duplicate launches,
 * stacked dialogs, or overlapping requests on rapid repeated taps.
 */
public final class ClickDebounce {

    public static final long DEFAULT_INTERVAL_MS = 500L;

    private final long minIntervalMs;
    private long lastAllowedMs = Long.MIN_VALUE;

    public ClickDebounce() {
        this(DEFAULT_INTERVAL_MS);
    }

    public ClickDebounce(long minIntervalMs) {
        this.minIntervalMs = Math.max(0L, minIntervalMs);
    }

    /**
     * Returns {@code true} if the action should proceed using the monotonic
     * system uptime clock, or {@code false} if called within the cooldown window.
     */
    public boolean allow() {
        return allow(SystemClock.elapsedRealtime());
    }

    /**
     * Timestamp-injected overload for JVM unit tests and deterministic checks.
     */
    public boolean allow(long nowMs) {
        if (lastAllowedMs != Long.MIN_VALUE && nowMs - lastAllowedMs < minIntervalMs) {
            return false;
        }
        lastAllowedMs = nowMs;
        return true;
    }

    public void reset() {
        lastAllowedMs = Long.MIN_VALUE;
    }
}
