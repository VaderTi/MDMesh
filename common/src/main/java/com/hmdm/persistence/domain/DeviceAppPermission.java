/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.hmdm.persistence.domain;

import lombok.Getter;
import lombok.Setter;

/** One explicitly pinned permission. No row means inherit from the current configuration. */
@Getter @Setter
public class DeviceAppPermission extends ManagedAppPermission {
    private Integer deviceId;
    private String packageName;
}
