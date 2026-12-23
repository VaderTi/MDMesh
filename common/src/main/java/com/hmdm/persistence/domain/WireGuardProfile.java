/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.persistence.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import lombok.ToString;

@Data
public class WireGuardProfile {
    private String id;
    private int customerId;
    private String name;
    private String endpoints;
    private String addresses;
    private String devicePublicKey;
    private boolean defaultLocked;
    @ToString.Exclude
    @JsonIgnore
    private String ciphertext;
}
