/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.google.inject.Singleton;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

@Singleton
public final class WireGuardSecrets {
    private static final int NONCE_SIZE = 12;
    private static final String VERSION = "v1.";
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    public WireGuardSecrets() {
        this(System.getenv("MDMESH_WIREGUARD_KEY"));
    }

    WireGuardSecrets(String encodedKey) {
        byte[] decoded = null;
        try {
            if (encodedKey != null) decoded = Base64.getDecoder().decode(encodedKey.strip());
        } catch (IllegalArgumentException ignored) {
            // Report the same configuration error without exposing any part of the key.
        }
        key = decoded != null && decoded.length == 32 ? new SecretKeySpec(decoded, "AES") : null;
    }

    public String encrypt(String binding, String content) {
        WireGuardConfig.require(key != null, "keyUnavailable");
        byte[] nonce = new byte[NONCE_SIZE];
        random.nextBytes(nonce);
        byte[] ciphertext = crypt(Cipher.ENCRYPT_MODE, nonce, binding, content.getBytes(StandardCharsets.UTF_8));
        return VERSION + Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + ciphertext.length)
                .put(nonce).put(ciphertext).array());
    }

    public String decrypt(String binding, String ciphertext) {
        WireGuardConfig.require(key != null, "keyUnavailable");
        WireGuardConfig.require(ciphertext != null && ciphertext.startsWith(VERSION), "secretUnavailable");
        try {
            ByteBuffer input = ByteBuffer.wrap(Base64.getDecoder().decode(ciphertext.substring(VERSION.length())));
            WireGuardConfig.require(input.remaining() >= NONCE_SIZE + 16, "secretUnavailable");
            byte[] nonce = new byte[NONCE_SIZE];
            input.get(nonce);
            byte[] data = new byte[input.remaining()];
            input.get(data);
            return new String(crypt(Cipher.DECRYPT_MODE, nonce, binding, data), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new WireGuardProblem("secretUnavailable");
        }
    }

    private byte[] crypt(int mode, byte[] nonce, String binding, byte[] data) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(("mdmesh:wg:" + binding).getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw new WireGuardProblem("secretUnavailable");
        }
    }
}
