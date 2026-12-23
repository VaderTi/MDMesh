/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.persistence.mapper;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import lombok.ToString;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface WireGuardMapper {
    @Data
    class Profile {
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

    @Data
    class Assignment {
        private String id;
        private String profileId;
        private String deviceNumber;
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

    @Select("SELECT id, customerId, name, endpoints, addresses, devicePublicKey, defaultLocked " +
            "FROM wg_profiles WHERE customerId = #{customer} ORDER BY name, id")
    List<Profile> profiles(int customer);

    @Select("SELECT id, customerId, name, endpoints, addresses, devicePublicKey, defaultLocked " +
            "FROM wg_profiles WHERE customerId = #{customer} AND id = #{id}")
    Profile profileSummary(@Param("customer") int customer, @Param("id") String id);

    @Select("SELECT * FROM wg_profiles WHERE customerId = #{customer} AND id = #{id}")
    Profile profile(@Param("customer") int customer, @Param("id") String id);

    @Select("SELECT * FROM wg_profiles WHERE customerId = #{customer} AND id = #{id} FOR UPDATE")
    Profile lockProfile(@Param("customer") int customer, @Param("id") String id);

    @Insert("INSERT INTO wg_profiles (id, customerId, name, endpoints, addresses, devicePublicKey, defaultLocked, ciphertext) " +
            "VALUES (#{id}, #{customerId}, #{name}, #{endpoints}, #{addresses}, #{devicePublicKey}, #{defaultLocked}, #{ciphertext})")
    void insertProfile(Profile profile);

    @Update("UPDATE wg_profiles SET name = #{name}, endpoints = #{endpoints}, addresses = #{addresses}, " +
            "devicePublicKey = #{devicePublicKey,jdbcType=VARCHAR}, " +
            "defaultLocked = #{defaultLocked}, ciphertext = COALESCE(#{ciphertext,jdbcType=VARCHAR}, ciphertext) " +
            "WHERE customerId = #{customerId} AND id = #{id}")
    int updateProfile(Profile profile);

    @Delete("DELETE FROM wg_profiles WHERE customerId = #{customer} AND id = #{id} " +
            "AND NOT EXISTS (SELECT 1 FROM wg_assignments WHERE profileId = #{id})")
    int deleteProfile(@Param("customer") int customer, @Param("id") String id);

    @Select("SELECT number FROM devices WHERE number = #{number} AND wipedAt IS NULL FOR UPDATE")
    String lockDevice(String number);

    @Select("SELECT d.number FROM devices d JOIN deviceGroups dg ON dg.deviceId = d.id " +
            "JOIN groups g ON g.id = dg.groupId AND g.customerId = d.customerId " +
            "WHERE d.customerId = #{customer} AND g.id = #{group} ORDER BY d.number LIMIT 101")
    List<String> groupDevices(@Param("customer") int customer, @Param("group") int group);

    @Select("SELECT a.*, c.status AS commandStatus FROM wg_assignments a LEFT JOIN agentCommand c ON c.id = a.commandId " +
            "WHERE a.deviceNumber = #{number} ORDER BY a.name, a.id")
    List<Assignment> assignments(String number);

    @Select("SELECT a.*, c.status AS commandStatus FROM wg_assignments a JOIN devices d ON d.number = a.deviceNumber " +
            "LEFT JOIN agentCommand c ON c.id = a.commandId WHERE d.customerId = #{customer} ORDER BY a.deviceNumber, a.name, a.id")
    List<Assignment> fleet(int customer);

    @Select("SELECT EXISTS (SELECT 1 FROM agentCommand WHERE deviceNumber = #{number} " +
            "AND type LIKE 'vpn.wg.%' AND status IN ('pending', 'delivered'))")
    boolean busy(String number);

    @Insert("INSERT INTO wg_assignments (id, profileId, deviceNumber, name, endpoints, addresses) " +
            "VALUES (#{id}, #{profileId}, #{deviceNumber}, #{name}, #{endpoints}, #{addresses}) ON CONFLICT DO NOTHING")
    int insertAssignment(Assignment assignment);

    @Update("UPDATE wg_assignments SET commandId = #{commandId} WHERE id = #{id}")
    void attachCommand(@Param("id") String id, @Param("commandId") int commandId);

    @Update("UPDATE wg_assignments SET locked = #{locked}, active = #{active}, wantedUp = #{wantedUp}, lastHandshakeSec = #{lastHandshakeSec}, " +
            "rxBytes = #{rxBytes}, txBytes = #{txBytes}, lastError = #{lastError}, reportedAt = #{reportedAt}, " +
            "name = #{name}, endpoints = #{endpoints}, addresses = #{addresses} WHERE id = #{id}")
    void report(Assignment assignment);

    @Delete("DELETE FROM wg_assignments WHERE id = #{id} AND NOT locked")
    int remove(String id);

    @Update("UPDATE agentCommand SET status = #{status}, detail = #{detail}, completedAt = #{now} " +
            "WHERE id = #{id} AND deviceNumber = #{number} AND status = 'delivered' AND type LIKE 'vpn.wg.%'")
    int complete(@Param("number") String number, @Param("id") int id, @Param("status") String status,
                 @Param("detail") String detail, @Param("now") long now);

    @Insert("INSERT INTO wg_audit (customerId, deviceNumber, profileId, tunnelId, action, actorId, actorLogin, ts) " +
            "VALUES (#{customer}, #{number}, #{profile}, #{tunnel}, #{action}, #{actorId}, #{actorLogin}, #{now})")
    void audit(@Param("customer") int customer, @Param("number") String number, @Param("profile") String profile,
               @Param("tunnel") String tunnel, @Param("action") String action, @Param("actorId") Integer actorId,
               @Param("actorLogin") String actorLogin, @Param("now") long now);
}
