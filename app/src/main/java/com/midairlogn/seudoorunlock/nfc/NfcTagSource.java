package com.midairlogn.seudoorunlock.nfc;

/**
 * Where a tag event came from. The intent dispatch channel pre-reads NDEF and keeps
 * presence checks running against the tag, and cold starts add latency, so the lock
 * frequently will not answer commands there. Tags arriving through that channel are
 * given a single fast attempt; failure then falls over to a clean reader-mode channel
 * instead of burning retries on a channel that is fighting the platform.
 */
public enum NfcTagSource {
    INTENT,
    READER_MODE,
    /** Tag re-reported by the reader-mode channel after a recovery toggle. */
    RECOVERY
}
