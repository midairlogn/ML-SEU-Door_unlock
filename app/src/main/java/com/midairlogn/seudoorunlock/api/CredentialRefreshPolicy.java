package com.midairlogn.seudoorunlock.api;

/**
 * Gating policy for the silent background credential refresh. A credential is worth
 * refreshing once it has not been confirmed with the server for a full staleness window,
 * and refresh attempts are rate limited so a failing server is not hammered every time
 * the app comes to the foreground.
 */
public final class CredentialRefreshPolicy {

    public static final long STALE_AFTER_MS = 24 * 60 * 60 * 1000L;
    public static final long MIN_ATTEMPT_GAP_MS = 6 * 60 * 60 * 1000L;

    private CredentialRefreshPolicy() {}

    /**
     * @param updatedAt     when the credential was last confirmed with the server
     * @param lastAttemptAt when the last automatic refresh was attempted (0 = never)
     * @param now           current wall clock
     */
    public static boolean shouldAutoRefresh(long updatedAt, long lastAttemptAt, long now) {
        if (now - updatedAt < STALE_AFTER_MS) {
            return false;
        }
        return now - lastAttemptAt >= MIN_ATTEMPT_GAP_MS;
    }
}
