/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.google.common.net.HostAndPort;
import com.google.common.net.InetAddresses;
import org.ini4j.Ini;
import org.ini4j.Profile;

import javax.crypto.KeyAgreement;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.security.spec.XECPublicKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** The portable Android subset of wg-quick. Validation errors never contain values from the input. */
public final class WireGuardConfig {
    private static final Set<String> INTERFACE_KEYS = Set.of("privatekey", "address", "dns", "mtu", "listenport");
    private static final Set<String> PEER_KEYS = Set.of("publickey", "presharedkey", "allowedips", "endpoint", "persistentkeepalive");
    private static final Set<String> LIST_KEYS = Set.of("address", "dns", "allowedips");
    private final String content;
    private final List<String> endpoints;
    private final List<String> addresses;
    private final String devicePublicKey;

    private WireGuardConfig(String content, List<String> endpoints, List<String> addresses, String devicePublicKey) {
        this.content = content;
        this.endpoints = endpoints;
        this.addresses = addresses;
        this.devicePublicKey = devicePublicKey;
    }

    public String content() { return content; }
    public List<String> endpoints() { return endpoints; }
    public List<String> addresses() { return addresses; }
    public String devicePublicKey() { return devicePublicKey; }

    public static WireGuardConfig parse(String text) {
        return parse(load(text), null);
    }

    static WireGuardConfig parseKeepingKeys(String text, String saved) {
        return parse(load(text), load(saved));
    }

    /** Only the allowlisted editor fields cross the API boundary. */
    static Map<String, Object> editableSettings(String saved) {
        Ini ini = load(saved);
        Profile.Section iface = ini.get("interface");
        Map<String, String> interfaceFields = new LinkedHashMap<>();
        copy(interfaceFields, "Address", list(iface, "address"));
        copy(interfaceFields, "DNS", list(iface, "dns"));
        copy(interfaceFields, "MTU", iface.get("mtu"));
        copy(interfaceFields, "ListenPort", iface.get("listenport"));
        List<Map<String, Object>> peers = new ArrayList<>();
        for (Profile.Section peer : ini.getAll("peer")) {
            Map<String, String> fields = new LinkedHashMap<>();
            copy(fields, "PublicKey", peer.get("publickey"));
            copy(fields, "AllowedIPs", list(peer, "allowedips"));
            copy(fields, "PersistentKeepalive", peer.get("persistentkeepalive"));
            if (peer.containsKey("endpoint")) {
                HostAndPort endpoint = validateEndpoint(peer.get("endpoint"));
                fields.put("ServerAddress", endpoint.getHost());
                fields.put("ServerPort", String.valueOf(endpoint.getPort()));
            }
            peers.add(Map.of("fields", fields, "hasPresharedKey", peer.containsKey("presharedkey")));
        }
        return Map.of("interfaceFields", interfaceFields, "peers", peers,
                "devicePublicKey", publicKey(key(iface, "privatekey", true)));
    }

    private static void copy(Map<String, String> fields, String name, String value) {
        if (value != null) fields.put(name, value);
    }

    private static Ini load(String text) {
        require(text != null && !text.isBlank() && text.length() <= 16_384, "invalidConfig");
        Ini ini = new Ini();
        ini.getConfig().setInclude(false);
        ini.getConfig().setEscape(false);
        ini.getConfig().setEscapeNewline(false);
        ini.getConfig().setTree(false);
        ini.getConfig().setMultiSection(true);
        ini.getConfig().setMultiOption(true);
        ini.getConfig().setLowerCaseOption(true);
        ini.getConfig().setLowerCaseSection(true);
        ini.getConfig().setStrictOperator(true);
        try {
            ini.load(new StringReader(text.replaceFirst("^\\uFEFF", "").lines().map(line -> line.split("#", 2)[0])
                    .collect(Collectors.joining("\n"))));
        } catch (IOException | RuntimeException e) {
            throw new WireGuardProblem("invalidConfig");
        }
        require(ini.keySet().equals(Set.of("interface", "peer")) && ini.length("interface") == 1
                && ini.length("peer") >= 1 && ini.length("peer") <= 16, "invalidSections");
        return ini;
    }

    private static WireGuardConfig parse(Ini ini, Ini saved) {
        Profile.Section iface = ini.get("interface");
        fields(iface, INTERFACE_KEYS);
        String privateKey = key(saved == null ? iface : saved.get("interface"), "privatekey", true);
        StringBuilder config = new StringBuilder("[Interface]\nPrivateKey = ").append(privateKey);
        List<String> addresses = networks(list(iface, "address"), true);
        append(config, "Address", String.join(", ", addresses));
        if (iface.containsKey("dns")) {
            String dns = list(iface, "dns");
            for (String value : values(dns)) {
                require(InetAddresses.isInetAddress(value) || dnsName(value), "invalidDns");
            }
            append(config, "DNS", dns);
        }
        number(iface, "mtu", "MTU", 576, 65535, config);
        number(iface, "listenport", "ListenPort", 0, 65535, config);

        List<String> endpoints = new ArrayList<>();
        Set<String> peers = new HashSet<>();
        Map<String, String> presharedKeys = new LinkedHashMap<>();
        if (saved != null) {
            for (Profile.Section peer : saved.getAll("peer")) {
                if (peer.containsKey("presharedkey")) {
                    presharedKeys.put(peer.get("publickey"), key(peer, "presharedkey", true));
                }
            }
        }
        for (Profile.Section peer : ini.getAll("peer")) {
            fields(peer, PEER_KEYS);
            String publicKey = key(peer, "publickey", true);
            require(peers.add(publicKey), "duplicatePeer");
            config.append("\n\n[Peer]");
            append(config, "PublicKey", publicKey);
            String preshared = key(peer, "presharedkey", false);
            append(config, "PresharedKey", preshared == null ? presharedKeys.get(publicKey) : preshared);
            List<String> allowed = networks(list(peer, "allowedips"), false);
            if (!allowed.isEmpty()) append(config, "AllowedIPs", String.join(", ", allowed));
            if (peer.containsKey("endpoint")) {
                String endpoint = peer.get("endpoint");
                validateEndpoint(endpoint);
                endpoints.add(endpoint);
                append(config, "Endpoint", endpoint);
            }
            number(peer, "persistentkeepalive", "PersistentKeepalive", 0, 65535, config);
        }
        config.append('\n');
        require(config.length() <= 16_384, "invalidConfig");
        return new WireGuardConfig(config.toString(), List.copyOf(endpoints), List.copyOf(addresses), publicKey(privateKey));
    }

    private static String publicKey(String privateKey) {
        byte[] scalar = Base64.getDecoder().decode(privateKey);
        try {
            NamedParameterSpec curve = NamedParameterSpec.X25519;
            KeyFactory factory = KeyFactory.getInstance("X25519");
            KeyAgreement agreement = KeyAgreement.getInstance("X25519");
            agreement.init(factory.generatePrivate(new XECPrivateKeySpec(curve, scalar)));
            // X25519 with the standard base point produces the WireGuard public key bytes.
            agreement.doPhase(factory.generatePublic(new XECPublicKeySpec(curve, BigInteger.valueOf(9))), true);
            return Base64.getEncoder().encodeToString(agreement.generateSecret());
        } catch (GeneralSecurityException ex) {
            throw new WireGuardProblem("publicKeyUnavailable");
        } finally {
            Arrays.fill(scalar, (byte) 0);
        }
    }

    private static void fields(Profile.Section section, Set<String> accepted) {
        for (String name : section.keySet()) {
            require(accepted.contains(name) && (LIST_KEYS.contains(name) || section.length(name) == 1), "invalidField");
        }
    }

    private static String list(Profile.Section section, String name) {
        return section.containsKey(name) ? String.join(", ", section.getAll(name)) : null;
    }

    private static String key(Profile.Section section, String name, boolean mandatory) {
        String value = section.get(name);
        if (!mandatory && value == null) return null;
        require(value != null && value.matches("[A-Za-z0-9+/]{43}="), "invalidKey");
        byte[] decoded = Base64.getDecoder().decode(value);
        require(decoded.length == 32 && Base64.getEncoder().encodeToString(decoded).equals(value), "invalidKey");
        return value;
    }

    private static List<String> values(String value) {
        return List.of(value.split(",", -1)).stream().map(String::strip).toList();
    }

    private static List<String> networks(String value, boolean mandatory) {
        if (value == null && !mandatory) return List.of();
        require(value != null, "invalidAddress");
        List<String> networks = values(value);
        for (String network : networks) {
            String[] parts = network.split("/", -1);
            require(parts.length <= 2 && InetAddresses.isInetAddress(parts[0]), "invalidAddress");
            if (parts.length == 2) {
                integer(parts[1], 0, parts[0].contains(":") ? 128 : 32, "invalidAddress");
            }
        }
        return networks;
    }

    private static HostAndPort validateEndpoint(String endpoint) {
        HostAndPort address;
        try {
            address = HostAndPort.fromString(endpoint).requireBracketsForIPv6();
        } catch (IllegalArgumentException e) {
            throw new WireGuardProblem("invalidEndpoint");
        }
        require(address.hasPort() && address.getPort() > 0
                && (InetAddresses.isInetAddress(address.getHost()) || dnsName(address.getHost())), "invalidEndpoint");
        return address;
    }

    private static boolean dnsName(String value) {
        return value.length() <= 253 && value.matches("(?i)[a-z0-9](?:[a-z0-9-]*[a-z0-9])?"
                + "(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*\\.?");
    }

    private static void number(Profile.Section section, String key, String field, int from, int to, StringBuilder out) {
        if (section.containsKey(key)) append(out, field, String.valueOf(integer(section.get(key), from, to, "invalidNumber")));
    }

    private static int integer(String value, int from, int to, String problem) {
        require(value != null && value.matches("[0-9]{1,5}"), problem);
        int number = Integer.parseInt(value);
        require(number >= from && number <= to, problem);
        return number;
    }

    private static void append(StringBuilder config, String key, String value) {
        if (value != null) config.append('\n').append(key).append(" = ").append(value);
    }

    static void require(boolean valid, String problem) {
        if (!valid) throw new WireGuardProblem(problem);
    }
}
