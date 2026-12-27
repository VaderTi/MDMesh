/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.persistence.domain;

import lombok.Data;

@Data
public class WireGuardAssignment {
    private String id;
    private String profileId;
    private String deviceNumber;
    private String deviceDescription;
    private String name;
    private String endpoints;
    private String addresses;
    private boolean locked;
    private boolean active;
    private boolean wantedUp;
    private Long lastHandshakeSec;
    private Long rxBytes;
    private Long txBytes;
    private String lastError;
    private Long reportedAt;
    private Integer commandId;
    private String commandStatus;
}
