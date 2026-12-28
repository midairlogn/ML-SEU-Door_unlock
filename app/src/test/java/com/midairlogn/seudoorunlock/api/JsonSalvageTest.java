package com.midairlogn.seudoorunlock.api;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class JsonSalvageTest {

    private static final String DIRTY_PAYLOAD = "{\n"
        + "  \"accommodation\": {\n"
        + "    \"building_name\": \"桃园\" \u0002 dirty\",  \n"
        + "    \"floor_name\": \"5\",\n"
        + "    \"room_name\": \"512\"\n"
        + "  },\n"
        + "  \"door_lock\": {\n"
        + "    \"device_id\": 259289,\n"
        + "    \"ble_mac\": \"AA:BB:CC:DD:EE:FF\",\n"
        + "    \"credential\": \"1122334455667788112233445566778811223344556677881122334455667788\",\n"
        + "    \"credential_id\": 1234\n"
        + "  }\n"
        + "}";

    @Test
    public void extractsStringFieldFromDirtyPayload() {
        assertEquals(
            "1122334455667788112233445566778811223344556677881122334455667788",
            JsonSalvage.findString(DIRTY_PAYLOAD, "credential", "chain_key"));
    }

    @Test
    public void extractsIntegerFieldFromDirtyPayload() {
        assertEquals(259289, JsonSalvage.findPositiveInt(DIRTY_PAYLOAD, "device_id", "deviceId"));
        assertEquals(1234, JsonSalvage.findPositiveInt(DIRTY_PAYLOAD, "credential_id", "credentialId"));
    }

    @Test
    public void keysAreSearchedInOrder() {
        assertEquals(259289,
            JsonSalvage.findPositiveInt("{\"a\": 1, \"device_id\": 259289, \"deviceId\": 7}",
                "device_id", "deviceId"));
    }

    @Test
    public void absentKeysYieldDefaults() {
        assertEquals("", JsonSalvage.findString("{\"a\": 1}", "missing"));
        assertEquals(0, JsonSalvage.findPositiveInt("{\"a\": \"x\"}", "missing"));
        assertEquals("", JsonSalvage.findString(null, "missing"));
        assertEquals(0, JsonSalvage.findPositiveInt("", "missing"));
    }

    @Test
    public void nonPositiveIntegersAreRejected() {
        assertEquals(0, JsonSalvage.findPositiveInt("{\"device_id\": -5}", "device_id"));
        assertEquals(0, JsonSalvage.findPositiveInt("{\"device_id\": 0}", "device_id"));
    }

    @Test
    public void quotedKeyNameDoesNotMatchSuffixOfLongerKey() {
        // "server_id" must not satisfy a lookup for "id".
        assertEquals("", JsonSalvage.findString("{\"server_id\": 20104}", "id"));
        assertEquals(0, JsonSalvage.findPositiveInt("{\"server_id\": 20104}", "id"));
    }

    @Test
    public void escapedValuesAreUnescaped() {
        assertEquals("a\"b\\c/d", JsonSalvage.findString("{\"k\": \"a\\\"b\\\\c\\/d\"}", "k"));
    }
}
