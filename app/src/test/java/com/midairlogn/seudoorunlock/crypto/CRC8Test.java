package com.midairlogn.seudoorunlock.crypto;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class CRC8Test {

    @Test
    public void tableFingerprintHolds() {
        // compute({1}) walks the table once from the zero state: TABLE[1] must be 94.
        assertEquals(94, CRC8.compute(new byte[]{1}));
    }

    @Test
    public void emptyInputYieldsInitialValue() {
        assertEquals(0, CRC8.compute(new byte[0]));
        assertEquals(0, CRC8.compute(new byte[]{0}));
    }

    @Test
    public void matchesSpecVector() {
        assertEquals(74, CRC8.compute(new byte[]{0x0D, 0x24, 0x01, 0x02, 0x03}));
    }

    @Test
    public void multiArrayComputeEqualsConcatenation() {
        byte[] a = {0x0D, 0x24};
        byte[] b = {0x01, 0x02, 0x03};
        byte[] joined = new byte[a.length + b.length];
        System.arraycopy(a, 0, joined, 0, a.length);
        System.arraycopy(b, 0, joined, a.length, b.length);
        assertEquals(CRC8.compute(joined), CRC8.compute(a, b));
    }
}
