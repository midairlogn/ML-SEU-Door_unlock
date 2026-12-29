package com.midairlogn.seudoorunlock.nfc;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class NfcUriValidationTest {

    @Test
    public void acceptsExactDoorLockHostOverHttpAndHttps() {
        assertTrue(NfcUnlockManager.isDoorLockUri("https", "uc-zhuli.whxinna.com"));
        assertTrue(NfcUnlockManager.isDoorLockUri("http", "uc-zhuli.whxinna.com"));
        assertTrue(NfcUnlockManager.isDoorLockUri("HTTPS", "UC-ZHULI.WHXINNA.COM"));
    }

    @Test
    public void rejectsUnrelatedHostsAndSubdomains() {
        assertFalse(NfcUnlockManager.isDoorLockUri("https", "example.com"));
        assertFalse(NfcUnlockManager.isDoorLockUri("https", "evil-uc-zhuli.whxinna.com"));
        assertFalse(NfcUnlockManager.isDoorLockUri("https", "uc-zhuli.whxinna.com.evil.com"));
        assertFalse(NfcUnlockManager.isDoorLockUri("https", "sub.uc-zhuli.whxinna.com"));
    }

    @Test
    public void rejectsNonHttpSchemesAndNulls() {
        assertFalse(NfcUnlockManager.isDoorLockUri("ftp", "uc-zhuli.whxinna.com"));
        assertFalse(NfcUnlockManager.isDoorLockUri("javascript", "uc-zhuli.whxinna.com"));
        assertFalse(NfcUnlockManager.isDoorLockUri(null, "uc-zhuli.whxinna.com"));
        assertFalse(NfcUnlockManager.isDoorLockUri("https", null));
    }
}
