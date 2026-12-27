/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.hmdm.persistence.domain;

import lombok.Getter;
import lombok.Setter;

/** Per-device choices. An absent row inherits settings from the assigned configuration. */
@Getter @Setter
public class DeviceLocationPolicy {
    private Integer deviceId;
    private String services;
    private String reporting;
    private Integer intervalMinutes;
    private Integer telemetryIntervalMinutes;
}
