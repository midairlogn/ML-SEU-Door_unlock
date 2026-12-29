package com.midairlogn.seudoorunlock.nfc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class NfcOpenPolicyTest {

    @Test
    public void intentChannelFailsFastOnFirstRound() {
        assertEquals(NfcOpenPolicy.INTENT_TIMEOUT_MS,
            NfcOpenPolicy.commandTimeoutMs(NfcTagSource.INTENT, 0));
        assertEquals(NfcOpenPolicy.INTENT_ATTEMPTS,
            NfcOpenPolicy.attemptsFor(NfcTagSource.INTENT, 0));
    }

    @Test
    public void readerModeChannelGetsFullBudget() {
        assertEquals(NfcOpenPolicy.COMMAND_TIMEOUT_MS,
            NfcOpenPolicy.commandTimeoutMs(NfcTagSource.READER_MODE, 0));
        assertEquals(NfcOpenPolicy.COMMAND_ATTEMPTS,
            NfcOpenPolicy.attemptsFor(NfcTagSource.READER_MODE, 0));
    }

    @Test
    public void laterRoundsOnAnyChannelGetFullBudget() {
        for (NfcTagSource source : NfcTagSource.values()) {
            for (int round = 1; round < NfcOpenPolicy.MAX_OPEN_ROUNDS; round++) {
                assertEquals(NfcOpenPolicy.COMMAND_TIMEOUT_MS,
                    NfcOpenPolicy.commandTimeoutMs(source, round));
                assertEquals(NfcOpenPolicy.COMMAND_ATTEMPTS,
                    NfcOpenPolicy.attemptsFor(source, round));
            }
        }
    }

    @Test
    public void recoveryChannelGetsFullBudget() {
        assertEquals(NfcOpenPolicy.COMMAND_TIMEOUT_MS,
            NfcOpenPolicy.commandTimeoutMs(NfcTagSource.RECOVERY, 0));
        assertEquals(NfcOpenPolicy.COMMAND_ATTEMPTS,
            NfcOpenPolicy.attemptsFor(NfcTagSource.RECOVERY, 0));
    }

    @Test
    public void postSuccessCooldownSuppressesWithinWindow() {
        assertFalse(NfcOpenPolicy.isInPostSuccessCooldown(0L, 1_000L));
        assertTrue(NfcOpenPolicy.isInPostSuccessCooldown(1_000L, 1_000L));
        assertTrue(NfcOpenPolicy.isInPostSuccessCooldown(1_000L, 3_999L));
        assertFalse(NfcOpenPolicy.isInPostSuccessCooldown(1_000L, 4_000L));
        assertFalse(NfcOpenPolicy.isInPostSuccessCooldown(2_000L, 1_000L));
    }

    @Test
    public void duplicateIntentIgnoredOnlyForSameDoorWithinCooldown() {
        assertTrue(NfcOpenPolicy.shouldIgnoreDuplicateIntent(1234, 1234, 1_000L, 2_000L));
        assertFalse(NfcOpenPolicy.shouldIgnoreDuplicateIntent(5678, 1234, 1_000L, 2_000L));
        assertFalse(NfcOpenPolicy.shouldIgnoreDuplicateIntent(0, 0, 1_000L, 2_000L));
        assertFalse(NfcOpenPolicy.shouldIgnoreDuplicateIntent(1234, 1234, 1_000L, 4_000L));
    }
}
