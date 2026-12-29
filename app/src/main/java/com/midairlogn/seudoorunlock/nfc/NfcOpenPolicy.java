package com.midairlogn.seudoorunlock.nfc;

/**
 * Timing and retry policy for door-lock open attempts.
 *
 * <p>The intent dispatch channel receives one quick attempt (the platform's NDEF pre-read
 * and presence checks interfere with custom commands there, so retries rarely help).
 * Everything that reaches the reader-mode channel gets the full retry budget. A stale
 * credential reported by the lock is refreshed and the command is re-sent within the same
 * tag session, up to {@link #MAX_OPEN_ROUNDS} rounds (first attempt + one lock-provided
 * key + one online refresh).
 */
public final class NfcOpenPolicy {

    /** Lock result code meaning the lock is busy and the same command may be retried. */
    public static final int RESULT_BUSY = 3;

    /** Open rounds: first attempt, then one retry after a refreshed credential. */
    public static final int MAX_OPEN_ROUNDS = 3;

    public static final int COMMAND_TIMEOUT_MS = 1500;
    public static final int INTENT_TIMEOUT_MS = 1200;
    public static final int COMMAND_ATTEMPTS = 3;
    public static final int INTENT_ATTEMPTS = 1;
    public static final int RETRY_GAP_MS = 200;

    /**
     * Presence checks probe the tag between commands and can disturb a long custom
     * exchange; a longer interval leaves the field undisturbed while the lock acts.
     */
    public static final int PRESENCE_CHECK_DELAY_MS = 1000;

    /**
     * Recovery after a communication failure: toggling the reader off and on forces the
     * NFC stack to re-evaluate the tag that is still in the field (most stacks do not
     * re-report an already-present tag on their own).
     */
    public static final int RECOVERY_ROUNDS = 3;
    public static final int RECOVERY_TOGGLE_GAP_MS = 180;
    public static final int RECOVERY_DISCOVERY_TIMEOUT_MS = 1000;

    /**
     * Suppresses duplicate tag discoveries right after a successful unlock so a phone
     * still resting against the lock does not trigger a second attempt that fails as
     * the lock actuates or as the user pulls the phone away.
     */
    public static final long POST_SUCCESS_COOLDOWN_MS = 3_000L;

    private NfcOpenPolicy() {}

    public static int commandTimeoutMs(NfcTagSource source, int round) {
        if (source == NfcTagSource.INTENT && round == 0) {
            return INTENT_TIMEOUT_MS;
        }
        return COMMAND_TIMEOUT_MS;
    }

    public static int attemptsFor(NfcTagSource source, int round) {
        if (source == NfcTagSource.INTENT && round == 0) {
            return INTENT_ATTEMPTS;
        }
        return COMMAND_ATTEMPTS;
    }

    public static boolean isInPostSuccessCooldown(long lastSuccessUptimeMs, long nowUptimeMs) {
        if (lastSuccessUptimeMs <= 0L || nowUptimeMs < lastSuccessUptimeMs) {
            return false;
        }
        return nowUptimeMs - lastSuccessUptimeMs < POST_SUCCESS_COOLDOWN_MS;
    }

    public static boolean shouldIgnoreDuplicateIntent(int deviceId, int lastSuccessDeviceId,
                                                      long lastSuccessUptimeMs, long nowUptimeMs) {
        return deviceId != 0
            && deviceId == lastSuccessDeviceId
            && isInPostSuccessCooldown(lastSuccessUptimeMs, nowUptimeMs);
    }
}
