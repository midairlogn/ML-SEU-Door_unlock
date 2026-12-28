package com.midairlogn.seudoorunlock;

/**
 * Shared test helpers. The expected values in the test classes were produced by an
 * independent implementation of the written protocol spec, not by the app code.
 */
public final class CryptoVectors {

    private CryptoVectors() {}

    public static byte[] hex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    public static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString().toUpperCase();
    }

    /** 4-byte little-endian encoding of an int. */
    public static byte[] le32(int value) {
        return new byte[]{
            (byte) (value & 0xFF),
            (byte) ((value >> 8) & 0xFF),
            (byte) ((value >> 16) & 0xFF),
            (byte) ((value >> 24) & 0xFF)
        };
    }
}
