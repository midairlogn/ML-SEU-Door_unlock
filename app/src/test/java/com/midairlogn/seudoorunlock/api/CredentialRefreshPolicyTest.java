package com.midairlogn.seudoorunlock.api;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CredentialRefreshPolicyTest {

    private static final long HOUR = 60 * 60 * 1000L;

    @Test
    public void freshCredentialIsNeverRefreshed() {
        long now = 1_000_000_000L;
        assertFalse(CredentialRefreshPolicy.shouldAutoRefresh(now, 0, now));
        assertFalse(CredentialRefreshPolicy.shouldAutoRefresh(now - 23 * HOUR, 0, now));
    }

    @Test
    public void staleCredentialWithinAttemptGapIsSkipped() {
        long now = 1_000_000_000_000L;
        long updatedAt = now - 25 * HOUR;
        assertFalse(CredentialRefreshPolicy.shouldAutoRefresh(updatedAt, now - 5 * HOUR, now));
    }

    @Test
    public void staleCredentialPastAttemptGapIsRefreshed() {
        long now = 1_000_000_000_000L;
        long updatedAt = now - 25 * HOUR;
        assertTrue(CredentialRefreshPolicy.shouldAutoRefresh(updatedAt, now - 6 * HOUR, now));
        assertTrue(CredentialRefreshPolicy.shouldAutoRefresh(updatedAt, now - 7 * HOUR, now));
    }

    @Test
    public void neverAttemptedStaleCredentialIsRefreshed() {
        long now = 1_000_000_000_000L;
        assertTrue(CredentialRefreshPolicy.shouldAutoRefresh(now - 24 * HOUR, 0, now));
    }

    @Test
    public void boundariesMatchTheConstants() {
        long now = 2_000_000_000_000L;
        // Exactly at the staleness boundary and never attempted: refresh is allowed.
        assertTrue(CredentialRefreshPolicy.shouldAutoRefresh(now - CredentialRefreshPolicy.STALE_AFTER_MS, 0, now));
        // One millisecond inside the freshness window: not stale yet.
        assertFalse(CredentialRefreshPolicy.shouldAutoRefresh(
            now - CredentialRefreshPolicy.STALE_AFTER_MS + 1, 0, now));
        // Exactly at the attempt gap boundary: allowed.
        assertTrue(CredentialRefreshPolicy.shouldAutoRefresh(
            now - CredentialRefreshPolicy.STALE_AFTER_MS - 1,
            now - CredentialRefreshPolicy.MIN_ATTEMPT_GAP_MS, now));
        // One millisecond inside the gap: blocked.
        assertFalse(CredentialRefreshPolicy.shouldAutoRefresh(
            now - CredentialRefreshPolicy.STALE_AFTER_MS - 1,
            now - CredentialRefreshPolicy.MIN_ATTEMPT_GAP_MS + 1, now));
    }
}
