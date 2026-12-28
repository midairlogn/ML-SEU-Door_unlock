package com.midairlogn.seudoorunlock.nfc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.midairlogn.seudoorunlock.CryptoVectors;
import com.midairlogn.seudoorunlock.crypto.CRC8;
import com.midairlogn.seudoorunlock.crypto.KeyDerivation;
import com.midairlogn.seudoorunlock.crypto.RC4;
import com.midairlogn.seudoorunlock.model.DoorResponse;

import org.junit.Test;

import java.util.Arrays;

public class NfcCommandBuilderTest {

    private static final int DEVICE_ID = 259289;
    private static final int PROJECT_ID = 21048;
    private static final String CREDENTIAL_HEX =
        "1122334455667788112233445566778811223344556677881122334455667788";

    @Test
    public void commandFrameLayoutMatchesProtocol() {
        byte[] command = NfcCommandBuilder.buildCommand(DEVICE_ID, CREDENTIAL_HEX, PROJECT_ID);
        assertEquals(40, command.length);
        assertEquals((byte) 0xB1, command[0]);
        assertEquals(0x0D, command[1] & 0xFF);
        assertEquals(36, command[2] & 0xFF);

        byte[] key = KeyDerivation.deriveKey(DEVICE_ID);
        byte[] plain = RC4.encrypt(Arrays.copyOfRange(command, 3, 39), key);
        byte[] expectedPlain = expectedPlainData();
        assertArrayEquals(expectedPlain, plain);
        assertEquals(CRC8.compute(crcInput(command[1], command[2], expectedPlain)),
            command[39] & 0xFF);
    }

    @Test
    public void commandIsDeterministic() {
        byte[] a = NfcCommandBuilder.buildCommand(DEVICE_ID, CREDENTIAL_HEX, PROJECT_ID);
        byte[] b = NfcCommandBuilder.buildCommand(DEVICE_ID, CREDENTIAL_HEX, PROJECT_ID);
        assertArrayEquals(a, b);
    }

    @Test
    public void rejectsCredentialOfWrongLength() {
        assertNull(NfcCommandBuilder.buildCommand(DEVICE_ID, "00FF", PROJECT_ID));
        assertNull(NfcCommandBuilder.buildCommand(DEVICE_ID, "", PROJECT_ID));
    }

    @Test
    public void parsesSuccessResponse() {
        byte[] frame = responseFrame(DEVICE_ID, 0x0D, plainPayload(0, null), false);
        DoorResponse response = NfcCommandBuilder.parseResponse(DEVICE_ID, frame);
        assertTrue(response.isSuccess());
        assertFalse(response.isStaleCredential());
        assertNull(response.updatedCredentialHex);
    }

    @Test
    public void parsesAlreadyOpenAsSuccess() {
        byte[] frame = responseFrame(DEVICE_ID, 0x0D, plainPayload(23, null), false);
        DoorResponse response = NfcCommandBuilder.parseResponse(DEVICE_ID, frame);
        assertTrue(response.isSuccess());
    }

    @Test
    public void extractsRotatedKeyFromLongSuccessFrame() {
        byte[] newKey = CryptoVectors.hex(
            "AABBCCDDEEFF00112233445566778899AABBCCDDEEFF00112233445566778899");
        byte[] frame = responseFrame(DEVICE_ID, 0x0D, plainPayload(0, newKey), false);
        DoorResponse response = NfcCommandBuilder.parseResponse(DEVICE_ID, frame);
        assertTrue(response.isSuccess());
        assertNotNull(response.updatedCredentialHex);
        assertEquals(CryptoVectors.hex(newKey), response.updatedCredentialHex);
    }

    @Test
    public void allZeroKeyPayloadIsNotTreatedAsRotatedKey() {
        byte[] frame = responseFrame(DEVICE_ID, 0x0D, plainPayload(0, new byte[32]), false);
        DoorResponse response = NfcCommandBuilder.parseResponse(DEVICE_ID, frame);
        assertTrue(response.isSuccess());
        assertNull(response.updatedCredentialHex);
    }

    @Test
    public void wrongCommandByteIsNeverSuccessEvenWithValidCrc() {
        byte[] newKey = CryptoVectors.hex(
            "AABBCCDDEEFF00112233445566778899AABBCCDDEEFF00112233445566778899");
        byte[] frame = responseFrame(DEVICE_ID, 0x0C, plainPayload(0, newKey), false);
        DoorResponse response = NfcCommandBuilder.parseResponse(DEVICE_ID, frame);
        assertFalse(response.isSuccess());
        assertFalse(response.isStaleCredential());
        assertNull(response.updatedCredentialHex);
    }

    @Test
    public void keyUpdateFrameCarriesTheRotatedKey() {
        byte[] newKey = CryptoVectors.hex(
            "00112233445566778899AABBCCDDEEFF00112233445566778899AABBCCDDEEFF");
        byte[] frame = responseFrame(DEVICE_ID, 0x0D, plainPayload(27, newKey), false);
        DoorResponse response = NfcCommandBuilder.parseResponse(DEVICE_ID, frame);
        assertFalse(response.isSuccess());
        assertTrue(response.isStaleCredential());
        assertEquals(CryptoVectors.hex(newKey), response.updatedCredentialHex);
    }

    @Test
    public void expiredAndExhaustedFramesAreStaleButNeverCarryAKey() {
        byte[] noise = CryptoVectors.hex(
            "DEADBEEFDEADBEEFDEADBEEFDEADBEEFDEADBEEFDEADBEEFDEADBEEFDEADBEEF");
        for (int code : new int[]{24, 25, 27}) {
            byte[] frame = responseFrame(DEVICE_ID, 0x0D, plainPayload(code, noise), false);
            DoorResponse response = NfcCommandBuilder.parseResponse(DEVICE_ID, frame);
            assertFalse("code " + code + " must not be success", response.isSuccess());
            assertTrue("code " + code + " must be stale", response.isStaleCredential());
            if (code != 27) {
                assertNull("code " + code + " must not carry a key", response.updatedCredentialHex);
            }
        }
    }

    @Test
    public void corruptedCrcIsNeverSuccessAndNeverCarriesAKey() {
        byte[] newKey = CryptoVectors.hex(
            "AABBCCDDEEFF00112233445566778899AABBCCDDEEFF00112233445566778899");
        byte[] frame = responseFrame(DEVICE_ID, 0x0D, plainPayload(0, newKey), true);
        DoorResponse response = NfcCommandBuilder.parseResponse(DEVICE_ID, frame);
        assertFalse(response.isSuccess());
        assertFalse(response.isStaleCredential());
        assertNull(response.updatedCredentialHex);
    }

    @Test
    public void garbageFrameIsRejected() {
        DoorResponse shortFrame = NfcCommandBuilder.parseResponse(DEVICE_ID, new byte[]{(byte) 0xB1, 0x0D});
        assertFalse(shortFrame.isSuccess());
        assertFalse(shortFrame.isStaleCredential());

        byte[] frame = responseFrame(DEVICE_ID, 0x0D, plainPayload(0, null), false);
        frame[0] = 0x00;
        DoorResponse parsed = NfcCommandBuilder.parseResponse(DEVICE_ID, frame);
        assertFalse(parsed.isSuccess());
    }

    // --- helpers ---

    private static byte[] expectedPlainData() {
        byte[] credential = CryptoVectors.hex(CREDENTIAL_HEX);
        byte[] plain = new byte[4 + credential.length];
        System.arraycopy(CryptoVectors.le32(PROJECT_ID), 0, plain, 0, 4);
        System.arraycopy(credential, 0, plain, 4, credential.length);
        return plain;
    }

    private static byte[] crcInput(byte commandByte, byte lengthByte, byte[] plain) {
        byte[] input = new byte[2 + plain.length];
        input[0] = commandByte;
        input[1] = lengthByte;
        System.arraycopy(plain, 0, input, 2, plain.length);
        return input;
    }

    /** Builds a wire-valid response frame for the given device and plaintext payload. */
    private static byte[] responseFrame(int deviceId, int commandByte, byte[] plain, boolean corruptCrc) {
        byte[] key = KeyDerivation.deriveKey(deviceId);
        byte[] encrypted = RC4.encrypt(plain, key);
        byte[] frame = new byte[3 + encrypted.length + 1];
        frame[0] = (byte) 0xB1;
        frame[1] = (byte) commandByte;
        frame[2] = (byte) encrypted.length;
        System.arraycopy(encrypted, 0, frame, 3, encrypted.length);
        int crc = CRC8.compute(crcInput(frame[1], frame[2], plain));
        frame[frame.length - 1] = (byte) (corruptCrc ? crc + 1 : crc);
        return frame;
    }

    private static byte[] plainPayload(int resultCode, byte[] tailAfterResultCode) {
        int size = 16 + (tailAfterResultCode != null ? tailAfterResultCode.length : 0);
        byte[] plain = new byte[size];
        plain[3] = (byte) resultCode;
        if (tailAfterResultCode != null) {
            System.arraycopy(tailAfterResultCode, 0, plain, 4, tailAfterResultCode.length);
        }
        return plain;
    }
}
