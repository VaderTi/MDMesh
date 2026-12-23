/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdm.rest.json.agent.AgentCommand;
import org.junit.Test;

import java.nio.file.Path;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class WireGuardConfigTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONFIG_SECRET = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";

    @Test
    public void sharedCommandHasBothPeersAndStablePayload() throws Exception {
        JsonNode vector = JSON.readTree(Path.of("../proto/vectors/wireguard.json").toFile());
        JsonNode wire = vector.path("command");
        AgentCommand command = JSON.treeToValue(wire, AgentCommand.class);
        assertEquals(WireGuardService.CAPABILITY, command.getRequiresCapability());
        assertEquals("vpn.wg.apply", command.getType());
        assertEquals(wire.path("payload"), JSON.valueToTree(command).path("payload"));
        WireGuardConfig config = WireGuardConfig.parse(command.getPayload().path("configContent").asText());
        assertEquals(List.of("vpn.example.test:51820", "[2001:db8::1]:51820"), config.endpoints());
        assertEquals(List.of("10.77.0.2/32", "fd66::2/128"), config.addresses());
        assertEquals(config.content(), WireGuardConfig.parse(config.content()).content());
        String repeated = config.content().replace("10.77.0.2/32, fd66::2/128", "10.77.0.2/32\nAddress = fd66::2/128");
        assertEquals(config.addresses(), WireGuardConfig.parse(repeated).addresses());
    }

    @Test
    public void derivesTheDevicePublicKeyFromTheSavedPrivateKey() throws Exception {
        String config = JSON.readTree(Path.of("../proto/vectors/wireguard.json").toFile())
                .at("/command/payload/configContent").asText();
        HexFormat hex = HexFormat.of();
        byte[] privateKey = hex.parseHex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
        byte[] publicKey = hex.parseHex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a");
        String supplied = config.replace(CONFIG_SECRET, Base64.getEncoder().encodeToString(privateKey));
        assertEquals(Base64.getEncoder().encodeToString(publicKey), WireGuardConfig.parse(supplied).devicePublicKey());
    }

    @Test
    public void rejectsUnknownFieldsAndMasksValuesInTheError() throws Exception {
        String config = JSON.readTree(Path.of("../proto/vectors/wireguard.json").toFile())
                .at("/command/payload/configContent").asText();
        assertProblem("invalidField", config.replace("Address =", "PreUp ="));
        assertProblem("invalidKey", config.replace(CONFIG_SECRET, "secret-input"));
        assertProblem("invalidEndpoint", config.replace("51820", "65536"));
        assertProblem("invalidAddress", config.replace("10.77.0.0/24", "10.77.0.0/33"));
        assertProblem("invalidSections", config.replace("[Peer]", "[Interface]"));
    }

    @Test
    public void encryptsWithFreshNoncesAndAuthenticatesTheBinding() {
        WireGuardSecrets secrets = new WireGuardSecrets(Base64.getEncoder().encodeToString(new byte[32]));
        String ciphertext = secrets.encrypt("profile-a", CONFIG_SECRET);
        assertFalse(ciphertext.contains(CONFIG_SECRET));
        assertNotEquals(ciphertext, secrets.encrypt("profile-a", CONFIG_SECRET));
        assertEquals(CONFIG_SECRET, secrets.decrypt("profile-a", ciphertext));
        assertThrows(WireGuardProblem.class, () -> secrets.decrypt("profile-b", ciphertext));
        assertThrows(WireGuardProblem.class, () -> new WireGuardSecrets("bad").encrypt("profile-a", CONFIG_SECRET));
    }

    private static void assertProblem(String code, String config) {
        WireGuardProblem error = assertThrows(WireGuardProblem.class, () -> WireGuardConfig.parse(config));
        assertEquals("error.wireguard." + code, error.getMessage());
        assertFalse(error.getMessage().contains(CONFIG_SECRET));
        assertTrue(error.getCause() == null);
    }
}
