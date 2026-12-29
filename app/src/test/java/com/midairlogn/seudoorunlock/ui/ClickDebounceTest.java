package com.midairlogn.seudoorunlock.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ClickDebounceTest {

    @Test
    public void firstCallIsAlwaysAllowedIncludingZeroTimestamp() {
        ClickDebounce debounce = new ClickDebounce(500L);
        assertTrue(debounce.allow(0L));
    }

    @Test
    public void callsWithinIntervalAreRejected() {
        ClickDebounce debounce = new ClickDebounce(500L);
        assertTrue(debounce.allow(1000L));
        assertFalse(debounce.allow(1000L));
        assertFalse(debounce.allow(1250L));
        assertFalse(debounce.allow(1499L));
    }

    @Test
    public void callAtOrAfterIntervalIsAllowedAndUpdatesWindow() {
        ClickDebounce debounce = new ClickDebounce(500L);
        assertTrue(debounce.allow(1000L));
        assertTrue(debounce.allow(1500L));
        assertFalse(debounce.allow(1800L));
        assertTrue(debounce.allow(2000L));
    }

    @Test
    public void resetAllowsImmediateNextCall() {
        ClickDebounce debounce = new ClickDebounce(500L);
        assertTrue(debounce.allow(1000L));
        assertFalse(debounce.allow(1100L));
        debounce.reset();
        assertTrue(debounce.allow(1100L));
    }

    @Test
    public void negativeIntervalClampsToZero() {
        ClickDebounce debounce = new ClickDebounce(-100L);
        assertTrue(debounce.allow(100L));
        assertTrue(debounce.allow(100L));
    }
}
