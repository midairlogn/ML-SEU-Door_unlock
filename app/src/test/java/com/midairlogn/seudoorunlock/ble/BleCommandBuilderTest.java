package com.midairlogn.seudoorunlock.ble;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.midairlogn.seudoorunlock.CryptoVectors;
import com.midairlogn.seudoorunlock.crypto.CRC8;
import com.midairlogn.seudoorunlock.crypto.KeyDerivation;
import com.midairlogn.seudoorunlock.crypto.RC4;
import com.midairlogn.seudoorunlock.model.BleResponse;

import org.junit.Test;

import java.util.Arrays;

public class BleCommandBuilderTest {

    private static final int DEVICE_ID = 1136247;
    private static final int PROJECT_ID = 21048;
    private static final int RAN = 0x11223344;
    private static final String CREDENTIAL_HEX =
        "1122334455667788112233445566778811223344556677881122334455667788";

    @Test
    public void commandFrameLayoutMatchesProtocol() {
        byte[] data = {1, 2, 3, 4};
        byte[] frame = BleCommandBuilder.buildCommand(DEVICE_ID, BleCommandBuilder.CMD_OPEN_DOOR, data);
        assertEquals(20, frame.length);
        assertEquals(0x14, frame[0] & 0xFF);
        assertEquals(0x00, frame[1] & 0xFF);
        assertEquals(BleCommandBuilder.CMD_OPEN_DOOR, frame[2] & 0xFF);

        byte[] plain = RC4.encrypt(Arrays.copyOfRange(frame, 3, 19), KeyDerivation.deriveKey(DEVICE_ID));
        byte[] expected = new byte[16];
        System.arraycopy(data, 0, expected, 0, data.length);
        assertArrayEquals(expected, plain);
        assertEquals(CRC8.compute(expected), frame[19] & 0xFF);
    }

    @Test
    public void shortDataIsZeroPadded() {
        byte[] frame = BleCommandBuilder.buildCommand(DEVICE_ID, BleCommandBuilder.CMD_OPEN_DOOR, new byte[16]);
        byte[] plain = RC4.encrypt(Arrays.copyOfRange(frame, 3, 19), KeyDerivation.deriveKey(DEVICE_ID));
        assertArrayEquals(new byte[16], plain);
    }

    @Test
    public void credentialHeaderAdvertisesFullPayloadLength() {
        byte[] frame = BleCommandBuilder.buildCredentialHeaderForDevice(DEVICE_ID, PROJECT_ID, CREDENTIAL_HEX);
        byte[] plain = RC4.encrypt(Arrays.copyOfRange(frame, 3, 19), KeyDerivation.deriveKey(DEVICE_ID));
        byte[] credential = CryptoVectors.hex(CREDENTIAL_HEX);
        byte[] raw = concat(CryptoVectors.le32(PROJECT_ID), credential);

        assertEquals(raw.length + 4, plain[0] & 0xFF); // 44
        assertEquals(0, plain[1]);
        assertEquals((raw.length + 4 + 14) / 15, plain[2] & 0xFF); // 3 packets
        assertEquals(CRC8.compute(raw), plain[3] & 0xFF);
    }

    @Test
    public void credentialPacketsCarryRanProjectIdAndCredential() {
        byte[][] packets = BleCommandBuilder.buildCredentialPackets(DEVICE_ID, RAN, PROJECT_ID, CREDENTIAL_HEX);
        byte[] credential = CryptoVectors.hex(CREDENTIAL_HEX);
        byte[] payload = concat(CryptoVectors.le32(RAN),
            concat(CryptoVectors.le32(PROJECT_ID), credential));

        assertEquals((payload.length + 14) / 15, packets.length);
        byte[] key = KeyDerivation.deriveKey(DEVICE_ID);
        for (int i = 0; i < packets.length; i++) {
            assertEquals(20, packets[i].length);
            assertEquals(BleCommandBuilder.CMD_CREDENTIAL_PACKET, packets[i][2] & 0xFF);
            byte[] plain = RC4.encrypt(Arrays.copyOfRange(packets[i], 3, 19), key);
            assertEquals(i, plain[0] & 0xFF);
            int offset = i * 15;
            int len = Math.min(15, payload.length - offset);
            assertArrayEquals(Arrays.copyOfRange(payload, offset, offset + len),
                Arrays.copyOfRange(plain, 1, 1 + len));
            assertEquals(CRC8.compute(plain), packets[i][19] & 0xFF);
        }
    }

    @Test
    public void openDoorPlainDataIsAllZero() {
        byte[] frame = BleCommandBuilder.buildOpenDoor(DEVICE_ID);
        assertEquals(BleCommandBuilder.CMD_OPEN_DOOR, frame[2] & 0xFF);
        byte[] plain = RC4.encrypt(Arrays.copyOfRange(frame, 3, 19), KeyDerivation.deriveKey(DEVICE_ID));
        assertArrayEquals(new byte[16], plain);
    }

    @Test
    public void refetchCarriesDeviceIdLittleEndian() {
        byte[] frame = BleCommandBuilder.buildCredentialRefetch(DEVICE_ID, DEVICE_ID);
        assertEquals(BleCommandBuilder.CMD_CREDENTIAL_REFETCH, frame[2] & 0xFF);
        byte[] plain = RC4.encrypt(Arrays.copyOfRange(frame, 3, 19), KeyDerivation.deriveKey(DEVICE_ID));
        assertArrayEquals(CryptoVectors.le32(DEVICE_ID), Arrays.copyOfRange(plain, 0, 4));
    }

    @Test
    public void parseResponseRoundTrip() {
        int ran = 0xAABBCCDD;
        byte[] plain = new byte[16];
        plain[0] = 0; // result code success
        plain[4] = (byte) ran;
        plain[5] = (byte) (ran >> 8);
        plain[6] = (byte) (ran >> 16);
        plain[7] = (byte) (ran >> 24);

        byte[] key = KeyDerivation.deriveKey(DEVICE_ID);
        byte[] encrypted = RC4.encrypt(plain, key);
        byte[] frame = new byte[20];
        frame[0] = 0x14;
        frame[1] = 0x00;
        frame[2] = (byte) BleCommandBuilder.CMD_CREDENTIAL_HEADER;
        System.arraycopy(encrypted, 0, frame, 3, 16);
        frame[19] = (byte) CRC8.compute(plain);

        BleResponse response = BleCommandBuilder.parseResponse(DEVICE_ID, frame);
        assertTrue(response.crcValid);
        assertEquals(BleCommandBuilder.CMD_CREDENTIAL_HEADER, response.commandType);
        assertEquals(0, response.getResultCode());
        assertEquals(ran, response.getRandom());
        assertTrue(response.isSuccess());
    }

    @Test
    public void parseResponseRejectsBadReservedByte() {
        byte[] frame = new byte[20];
        frame[1] = 0x01;
        BleResponse response = BleCommandBuilder.parseResponse(DEVICE_ID, frame);
        assertFalse(response.crcValid);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
