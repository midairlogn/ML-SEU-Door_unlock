package com.midairlogn.seudoorunlock.nfc;

import static org.junit.Assert.assertEquals;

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
}
