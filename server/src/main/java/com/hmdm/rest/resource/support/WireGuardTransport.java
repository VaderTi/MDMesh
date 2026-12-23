/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.hmdm.security.LoginThrottle;
import com.hmdm.util.ClientAddress;
import com.hmdm.util.SecureTransport;

import javax.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

@Singleton
public final class WireGuardTransport {
    private final Set<String> proxies;
    private final boolean privateProxy;

    @Inject
    public WireGuardTransport(@Named("proxy.addresses") String addresses,
                              @Named(LoginThrottle.PRIVATE_PEERS_ARE_PROXIES) boolean privateProxy) {
        this.proxies = Arrays.stream(addresses.split(",")).map(String::strip).collect(Collectors.toSet());
        this.privateProxy = privateProxy;
    }

    public boolean secure(HttpServletRequest request, javax.servlet.ServletContext context) {
        if (request == null || !SecureTransport.isHttps(context)) return false;
        if (request.isSecure()) return true;
        String peer = request.getRemoteAddr();
        boolean trusted = ClientAddress.isTrustedProxy(peer, proxies, privateProxy);
        return trusted && "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto"));
    }
}
