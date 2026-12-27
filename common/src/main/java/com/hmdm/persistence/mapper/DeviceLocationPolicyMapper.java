/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.hmdm.persistence.mapper;

import com.hmdm.persistence.domain.DeviceLocationPolicy;
import org.apache.ibatis.annotations.*;

public interface DeviceLocationPolicyMapper {
    @Select("SELECT d.id AS deviceId, p.services, p.reporting, p.intervalMinutes, p.telemetryIntervalMinutes " +
            "FROM devices d JOIN device_location_policy p ON p.deviceId=d.id WHERE d.number=#{number}")
    DeviceLocationPolicy get(@Param("number") String number);

    @Insert("INSERT INTO device_location_policy(deviceId, services, reporting, intervalMinutes, telemetryIntervalMinutes, updatedAt) " +
            "SELECT id, #{services}, #{reporting}, #{intervalMinutes,jdbcType=INTEGER}, #{telemetryIntervalMinutes,jdbcType=INTEGER}, " +
            "CURRENT_TIMESTAMP FROM devices WHERE number=#{number} " +
            "ON CONFLICT(deviceId) DO UPDATE SET services=EXCLUDED.services, reporting=EXCLUDED.reporting, " +
            "intervalMinutes=EXCLUDED.intervalMinutes, telemetryIntervalMinutes=EXCLUDED.telemetryIntervalMinutes, updatedAt=CURRENT_TIMESTAMP")
    int upsert(@Param("number") String number, @Param("services") String services, @Param("reporting") String reporting,
               @Param("intervalMinutes") Integer intervalMinutes, @Param("telemetryIntervalMinutes") Integer telemetryIntervalMinutes);

    @Insert("INSERT INTO device_event(deviceNumber,type,ts,detail) VALUES (#{number},'locationPolicyChanged',#{ts},#{detail})")
    int audit(@Param("number") String number, @Param("ts") long ts, @Param("detail") String detail);

}
