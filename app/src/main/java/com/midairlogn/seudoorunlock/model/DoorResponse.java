package com.midairlogn.seudoorunlock.model;

public class DoorResponse {

    /** Subcommand of the unlock frame, echoed back in the response's command byte. */
    public static final int COMMAND_UNLOCK = 0x0D;

    public final int commandId;
    public final int payloadSize;
    public final int resultCode;
    public final boolean crcValid;
    public final byte[] rawPayload;
    public final String updatedCredentialHex;

    public DoorResponse(int commandId, int payloadSize, int resultCode,
                        boolean crcValid, byte[] rawPayload) {
        this(commandId, payloadSize, resultCode, crcValid, rawPayload, null);
    }

    public DoorResponse(int commandId, int payloadSize, int resultCode,
                        boolean crcValid, byte[] rawPayload, String updatedCredentialHex) {
        this.commandId = commandId;
        this.payloadSize = payloadSize;
        this.resultCode = resultCode;
        this.crcValid = crcValid;
        this.rawPayload = rawPayload;
        this.updatedCredentialHex = updatedCredentialHex;
    }

    /**
     * A frame only counts as an unlocked/open door when the CRC verifies, the command
     * byte echoes the unlock subcommand, and the lock reports success (0) or that the
     * door was already open (23). Frames failing any of those checks must never be
     * treated as success and must never contribute a rotated key.
     */
    public boolean isSuccess() {
        return crcValid && commandId == COMMAND_UNLOCK && (resultCode == 0 || resultCode == 23);
    }

    /**
     * The lock refused the presented credential because it expired (24), the offline
     * counter is exhausted (25), or it rotated to a key we do not hold (27). The same
     * command can be re-sent once the credential is refreshed.
     */
    public boolean isStaleCredential() {
        return crcValid && commandId == COMMAND_UNLOCK
            && (resultCode == 24 || resultCode == 25 || resultCode == 27);
    }

    public String getErrorMessage() {
        if (!crcValid) {
            return "Response CRC check failed";
        }
        switch (resultCode) {
            case 0: return "Success";
            case 1: return "CRC check error";
            case 2: return "ISN random error";
            case 3: return "Busy";
            case 7: return "No key set";
            case 10: return "Authentication failed";
            case 11: return "Invalid parameter";
            case 12: return "User deleted";
            case 13: return "Random verification failed";
            case 14: return "Project ID mismatch";
            case 20: return "User info not found";
            case 21: return "Key type mismatch";
            case 22: return "Admin random mismatch";
            case 23: return "Door already open";
            case 24: return "Expired";
            case 25: return "Offline count exhausted";
            case 26: return "Credential update failed";
            case 27: return "Need to update key";
            case 255: return "Unknown command";
            default: return "Error code: " + resultCode;
        }
    }
}
