/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.hmdm.persistence;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.hmdm.persistence.domain.DeviceLocationPolicy;
import com.hmdm.persistence.mapper.DeviceLocationPolicyMapper;
import org.mybatis.guice.transactional.Transactional;

@Singleton
public class DeviceLocationPolicyDAO {
    private final DeviceLocationPolicyMapper mapper;
    @Inject public DeviceLocationPolicyDAO(DeviceLocationPolicyMapper mapper) { this.mapper = mapper; }
    public DeviceLocationPolicy get(String number) { return mapper.get(number); }
    @Transactional public void save(String number, String services, String reporting, Integer intervalMinutes,
                                    Integer telemetryIntervalMinutes, String actor) {
        mapper.upsert(number, services, reporting, intervalMinutes, telemetryIntervalMinutes);
        mapper.audit(number, System.currentTimeMillis(), "services=" + services + ", reporting=" + reporting
                + ", intervalMinutes=" + (intervalMinutes == null ? "inherit" : intervalMinutes)
                + ", telemetryIntervalMinutes=" + (telemetryIntervalMinutes == null ? "inherit" : telemetryIntervalMinutes)
                + ", actor=" + actor);
    }
}
