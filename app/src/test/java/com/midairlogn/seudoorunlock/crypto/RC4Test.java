package com.midairlogn.seudoorunlock.crypto;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import com.midairlogn.seudoorunlock.CryptoVectors;

import org.junit.Test;

public class RC4Test {

    @Test
    public void matchesPublishedRc4Vectors() {
        // Classic published RC4 test vectors, independent of this project.
        assertArrayEquals(CryptoVectors.hex("BBF316E8D940AF0AD3"),
            RC4.encrypt(CryptoVectors.hex("506C61696E74657874"), CryptoVectors.hex("4B6579")));
        assertArrayEquals(CryptoVectors.hex("1021BF0420"),
            RC4.encrypt(CryptoVectors.hex("7065646961"), CryptoVectors.hex("57696B69")));
    }

    @Test
    public void encryptionWithDerivedKeyMatchesSpecVector() {
        byte[] key = CryptoVectors.hex("65525CDFD5EB19CCD2BC0D64BA7A7932");
        byte[] plain = CryptoVectors.hex("000102030405060708090A0B0C0D0E0F");
        assertArrayEquals(CryptoVectors.hex("FFF78B0878350D4D61514E9F3BED4B02"),
            RC4.encrypt(plain, key));
    }

    @Test
    public void encryptionIsSelfInverting() {
        byte[] key = KeyDerivation.deriveKey(1136247);
        byte[] plain = new byte[36];
        for (int i = 0; i < plain.length; i++) {
            plain[i] = (byte) (i * 7 + 3);
        }
        assertArrayEquals(plain, RC4.encrypt(RC4.encrypt(plain, key), key));
    }

    @Test
    public void keyIndexedModuloItsLength() {
        // The same first-byte key repeated must behave like a single-byte key.
        byte[] single = new byte[]{0x42};
        byte[] repeated = new byte[16];
        java.util.Arrays.fill(repeated, (byte) 0x42);
        byte[] plain = "0123456789ABCDEF".getBytes();
        assertArrayEquals(RC4.encrypt(plain, single), RC4.encrypt(plain, repeated));
    }
}
