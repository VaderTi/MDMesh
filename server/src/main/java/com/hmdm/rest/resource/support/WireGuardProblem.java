/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

/** A public error suffix. Never attach rejected configuration values. */
public final class WireGuardProblem extends RuntimeException {
    public WireGuardProblem(String code) {
        super("error.wireguard." + code);
    }
}
