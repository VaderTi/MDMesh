/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.persistence.mapper;

import com.hmdm.persistence.domain.AgentCommand;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectKey;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * <p>MyBatis mapper for the opaque agent v1 command queue ({@link AgentCommand}). The server never
 * interprets {@code type}/{@code payload}; this mapper only stores and forwards them.</p>
 */
public interface AgentCommandMapper {

    /** Compare again on write so a late progress message cannot overwrite a result or a newer command. */
    @Update({"UPDATE agentCommand SET detail = #{detail}, " +
            "status = CASE WHEN #{status} = 'accepted' THEN status ELSE #{status} END, " +
            "completedAt = CASE WHEN #{status} = 'accepted' THEN completedAt ELSE #{now} END " +
            "WHERE deviceNumber = #{number} AND id = #{id} AND type = 'config.apply' AND status = 'delivered' " +
            "AND payload = #{payload} AND (#{status} <> 'accepted' OR detail IS DISTINCT FROM #{detail}) " +
            "AND NOT EXISTS (SELECT 1 FROM agentCommand newer WHERE newer.deviceNumber = #{number} " +
            "AND newer.type = 'config.apply' AND newer.id > #{id})"})
    int configProgress(@Param("number") String number, @Param("id") int id, @Param("payload") String payload,
                       @Param("status") String status, @Param("detail") String detail, @Param("now") long now);

    @Update({"UPDATE device_state SET appliedConfigRevision = #{revision}, appliedConfigAt = #{now} " +
            "WHERE deviceNumber = #{number} AND appliedConfigRevision IS DISTINCT FROM #{revision} " +
            "AND NOT EXISTS (SELECT 1 FROM agentCommand newer WHERE newer.deviceNumber = #{number} " +
            "AND newer.type = 'config.apply' AND newer.id > #{id})"})
    void recordAppliedRevision(@Param("number") String number, @Param("id") int id,
                               @Param("revision") String revision, @Param("now") long now);

    /** Compare both the command and its previous snapshot. A concurrent report must be merged again. */
    @Update({"UPDATE agentCommand SET permissionReport = #{detail} " +
            "WHERE deviceNumber = #{number} AND id = #{command.id} AND type = 'config.apply' AND status = 'done' " +
            "AND permissionReport IS NOT DISTINCT FROM #{command.permissionReport,jdbcType=VARCHAR} " +
            "AND EXISTS (SELECT 1 FROM device_state WHERE deviceNumber = #{number} AND appliedConfigRevision = #{revision}) " +
            "AND NOT EXISTS (SELECT 1 FROM agentCommand newer WHERE newer.deviceNumber = #{number} " +
            "AND newer.type = 'config.apply' AND newer.id > #{command.id})"})
    int updatePermissionReport(@Param("number") String number, @Param("command") AgentCommand command,
                               @Param("revision") String revision, @Param("detail") String detail);

    /** Also recognise a package installed outside MDMesh, bounded by the server clock for skewed device timestamps. */
    @Select({"SELECT EXISTS (SELECT 1 FROM agentCommand WHERE deviceNumber = #{number} " +
            "AND type = 'app.install' AND status = 'done' AND completedAt >= #{since} " +
            "AND mdmesh_install_package(payload) = ANY(#{packages,typeHandler=org.apache.ibatis.type.ArrayTypeHandler})) " +
            "OR EXISTS (SELECT 1 FROM device_event WHERE deviceNumber = #{number} AND type = 'appInstalled' " +
            "AND ts >= #{since} AND ts <= #{now} " +
            "AND detail = ANY(#{packages,typeHandler=org.apache.ibatis.type.ArrayTypeHandler}))"})
    boolean installedSince(@Param("number") String number, @Param("packages") String[] packages,
                           @Param("since") long since, @Param("now") long now);

    @Insert({"INSERT INTO agentCommand (deviceNumber, type, payload, requiresCapability, status, createdAt, deliveredAt, " +
            "completedAt, detail, agentVersion, origin, createdBy, createdByLogin, createdAs, configured, androidUserApproved) " +
            "VALUES (#{deviceNumber}, #{type}, #{payload}, #{requiresCapability}, #{status}, #{createdAt}, #{deliveredAt}, " +
            "#{completedAt}, #{detail}, #{agentVersion}, #{origin}, #{createdBy}, #{createdByLogin}, #{createdAs}, " +
            "#{configured}, #{androidUserApproved})"})
    @SelectKey(statement = "SELECT currval('agentcommand_id_seq')", keyColumn = "id", keyProperty = "id",
            before = false, resultType = int.class)
    void insert(AgentCommand command);

    /** Serialize legacy uninstalls with scoped operations. Historic uninstalls can have duplicate open rows. */
    @Select("SELECT 1 FROM devices WHERE number = #{number} FOR UPDATE")
    Integer lockAppChanges(@Param("number") String number);

    @Select("SELECT EXISTS (SELECT 1 FROM agentCommand WHERE deviceNumber = #{deviceNumber} " +
            "AND status IN ('pending','delivered') AND ((type = 'app.uninstall' OR type LIKE 'users.apps.%') " +
            "AND mdmesh_install_package(payload) = mdmesh_install_package(#{payload}) " +
            "OR type = 'apps.permissions' AND #{type} LIKE 'users.apps.permissions.%' " +
            "OR type LIKE 'users.apps.permissions.%' AND #{type} = 'apps.permissions'))")
    boolean appChangePending(AgentCommand command);

    @Select("SELECT NOT EXISTS (SELECT 1 FROM android_user_apps WHERE deviceNumber = #{command.deviceNumber} " +
            "AND serialNumber = #{serial} AND collectedAt = #{collectedAt}) OR EXISTS (" +
            "SELECT 1 FROM agentCommand WHERE deviceNumber = #{command.deviceNumber} AND type = #{command.type} " +
            "AND androidUserApproved AND CASE WHEN mdmesh_install_package(payload) = mdmesh_install_package(#{command.payload}) " +
            "THEN payload::json ->> 'serialNumber' = CAST(#{serial} AS text) " +
            "AND (payload::json ->> 'overrideInventoryCollectedAt' = CAST(#{collectedAt} AS text) " +
            "OR completedAt >= #{collectedAt}) ELSE FALSE END)")
    boolean userAppOverrideAlreadyObserved(@Param("command") AgentCommand command, @Param("serial") int serial,
                                           @Param("collectedAt") long collectedAt);

    /**
     * A self-update can kill the process before it acknowledges delivery. Match the snapshot on the
     * command, never today's config pin. For older server installs with no catalog entry, accept
     * only the exact custom build code. A conflicting catalog code vetoes even a snapshot.
     * Rollout payloads carry runAfterInstall and have their own ACK.
     * Guard the JSON cast with the same safe package extractor as the open-install index.
     */
    @Update({"UPDATE agentCommand SET status = 'done', completedAt = #{receivedAt}, agentVersion = #{version}, " +
            "detail = 'agent reports version ' || #{version} " +
            "WHERE deviceNumber = #{deviceNumber} AND type = 'app.install' AND status = 'delivered' " +
            "AND deliveredAt < #{receivedAt} AND mdmesh_install_package(payload) = 'com.mdmesh.agent' " +
            "AND (agentVersion = #{version} OR (agentVersion IS NULL AND origin = 'server')) " +
            "AND CASE WHEN mdmesh_install_package(payload) = 'com.mdmesh.agent' THEN " +
            "  (payload::json -> 'runAfterInstall') IS NULL AND " +
            "  (payload::json -> 'versionCode')::text ~ '^[1-9][0-9]*$' AND (" +
            "    SELECT CASE WHEN count(*) = 0 THEN agentCommand.agentVersion IS NOT NULL " +
            "      OR (agentCommand.payload::json -> 'versionCode')::text = #{customCode,jdbcType=VARCHAR} " +
            "      ELSE min(v.versionCode) = max(v.versionCode) AND " +
            "           min(v.versionCode)::text = (agentCommand.payload::json -> 'versionCode')::text END " +
            "    FROM applicationVersions v JOIN applications a ON a.id = v.applicationId " +
            "    JOIN customers c ON c.id = a.customerId " +
            "    WHERE a.pkg = 'com.mdmesh.agent' AND (a.customerId = #{customerId} OR c.master) " +
            "    AND v.version = #{version}) " +
            "ELSE FALSE END"})
    int confirmAgentInstall(@Param("deviceNumber") String deviceNumber, @Param("customerId") Integer customerId,
                            @Param("version") String version, @Param("receivedAt") long receivedAt,
                            @Param("customCode") String customCode);

    /** Ends the device's open app.install of the app {@code payload} installs as 'expired' with {@code detail}: a
     *  late device result still overwrites it ({@link #markResultWithTime}). @return rows ended, 0 or 1. */
    @Update({"UPDATE agentCommand SET status = 'expired', completedAt = #{now}, detail = #{detail} " +
            "WHERE deviceNumber = #{deviceNumber} AND type = 'app.install' AND status IN ('pending','delivered') " +
            "AND mdmesh_install_package(payload) = mdmesh_install_package(#{payload})"})
    int supersedeOpenInstall(@Param("deviceNumber") String deviceNumber, @Param("payload") String payload,
                             @Param("now") long now, @Param("detail") String detail);

    @Select({"SELECT * FROM agentCommand WHERE deviceNumber = #{deviceNumber} AND status = 'pending' ORDER BY id"})
    List<AgentCommand> listPending(@Param("deviceNumber") String deviceNumber);

    /** Whether {@link #listPending} would return any row, without reading the rows (one index probe). */
    @Select({"SELECT EXISTS(SELECT 1 FROM agentCommand WHERE deviceNumber = #{deviceNumber} AND status = 'pending')"})
    boolean hasPending(@Param("deviceNumber") String deviceNumber);

    // A disconnected socket may have claimed a batch without delivering the reply. Configuration
    // uses its own revision reconciliation, never a direct replay of a claimed operation.
    @Select("SELECT EXISTS(SELECT 1 FROM agentCommand WHERE deviceNumber = #{number} " +
            "AND (status = 'pending' OR (status = 'delivered' AND (socketDelivery OR type = 'config.apply'))))")
    boolean hasPendingOrUnconfirmed(@Param("number") String number);

    @Select({"SELECT * FROM agentCommand WHERE deviceNumber = #{deviceNumber} AND id = #{id}"})
    AgentCommand findByDeviceAndId(@Param("deviceNumber") String deviceNumber, @Param("id") Integer id);

    /**
     * Atomically claim a pending command for delivery. Returns the row as THIS caller claimed it, or null if a
     * concurrent check-in already did — so a command is delivered to exactly one check-in, with the payload it held when
     * claimed. A select that writes: affectData marks the session dirty, so the transaction commits it.
     */
    @Select(affectData = true, value = {"UPDATE agentCommand SET status = 'delivered', deliveredAt = #{deliveredAt} " +
            "WHERE id = #{id} AND status = 'pending' RETURNING *"})
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    AgentCommand claimForDelivery(@Param("id") Integer id, @Param("deliveredAt") Long deliveredAt);

    @Select(affectData = true, value = {"UPDATE agentCommand SET status = 'delivered', deliveredAt = #{at}, socketDelivery = TRUE " +
            "WHERE id = #{id} AND deviceNumber = #{number} AND status = 'pending' AND type = #{type} RETURNING *"})
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    AgentCommand claimSocket(@Param("number") String number, @Param("id") int id,
                             @Param("type") String type, @Param("at") long at);

    // Require the full AgentCommand.wireId(). A recycled database id cannot confirm a later command.
    @Update("UPDATE agentCommand SET socketDelivery = FALSE " +
            "WHERE deviceNumber = #{number} AND socketDelivery AND status = 'delivered' " +
            "AND (id::text || '-' || createdAt::text) = ANY(#{wireIds,typeHandler=org.apache.ibatis.type.ArrayTypeHandler})")
    void confirmSocket(@Param("number") String number, @Param("wireIds") String[] wireIds);

    // Check-ins are serial. Only retry safe commands missing a receipt after their previous exchange.
    @Update("UPDATE agentCommand SET status = 'pending', deliveredAt = NULL, socketDelivery = FALSE " +
            "WHERE deviceNumber = #{number} AND socketDelivery AND status = 'delivered' AND deliveredAt <= #{before}")
    void recoverSocket(@Param("number") String number, @Param("before") long before);

    /** Deliver the checked payload only if the row is still the one we validated. */
    @Select(affectData = true, value = {"UPDATE agentCommand SET status = 'delivered', deliveredAt = #{at}, " +
            "payload = #{payload,jdbcType=VARCHAR} WHERE id = #{command.id} AND deviceNumber = #{command.deviceNumber} " +
            "AND status = 'pending' AND type = #{command.type} " +
            "AND payload IS NOT DISTINCT FROM #{command.payload,jdbcType=VARCHAR} RETURNING *"})
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    AgentCommand claimChecked(@Param("command") AgentCommand command, @Param("at") long at,
                              @Param("payload") String payload);

    @Update({"UPDATE agentCommand SET status = 'expired', detail = #{reason}, completedAt = #{now} " +
            "WHERE id = #{command.id} AND deviceNumber = #{command.deviceNumber} AND type = 'config.apply' " +
            "AND status = 'pending' AND payload IS NOT DISTINCT FROM #{command.payload,jdbcType=VARCHAR}"})
    int supersedeConfig(@Param("command") AgentCommand command, @Param("reason") String reason, @Param("now") long now);

    /**
     * Record a terminal result, but only if the command isn't already GENUINELY terminal — first
     * real result wins; a late/duplicate ack can't overwrite a done/failed (+ its detail). A
     * device-reported result DOES overwrite 'expired': expiry is the server's guess, the device's
     * report is the truth (a slow install may complete after the lazy expiry flipped it).
     * Ownership rides the WHERE (id + deviceNumber) so no pre-SELECT is needed.
     */
    @Update({"UPDATE agentCommand SET status = #{status}, detail = #{detail}, completedAt = #{completedAt} " +
            "WHERE id = #{id} AND deviceNumber = #{deviceNumber} " +
            "AND type NOT IN ('users.apps.permissions.scan','users.apps.permissions.set','users.apps.permissions.inventory') " +
            "AND type NOT LIKE 'vpn.wg.%' " +
            "AND status NOT IN ('done','failed','unsupported') AND NOT (androidUserApproved AND #{status} = 'accepted')"})
    int markResultWithTime(@Param("deviceNumber") String deviceNumber, @Param("id") Integer id,
                            @Param("status") String status, @Param("detail") String detail,
                            @Param("completedAt") Long completedAt);

    @Update("UPDATE agentCommand SET status = #{status}, completedAt = #{at}, detail = NULL, permissionReport = #{report} " +
            "WHERE deviceNumber = #{command.deviceNumber} AND id = #{command.id} AND status = 'delivered' " +
            "AND type = 'users.apps.permissions.inventory' AND payload = #{command.payload} AND androidUserApproved")
    int finishPermissionInventory(@Param("command") AgentCommand command, @Param("status") String status,
                                  @Param("at") long at, @Param("report") String report);

    @Select("SELECT c.* FROM agentCommand c JOIN devices d ON d.number = c.deviceNumber " +
            "WHERE d.id = #{deviceId} AND c.type = 'users.apps.permissions.inventory' AND c.androidUserApproved " +
            "AND c.status = 'done' AND c.permissionReport IS NOT NULL " +
            "AND c.payload::jsonb ->> 'serialNumber' = CAST(#{serial} AS text) ORDER BY c.id DESC LIMIT 1")
    AgentCommand permissionInventory(@Param("deviceId") int deviceId, @Param("serial") int serial);
    /** A late or duplicate result must never replace a newer snapshot or complete an undelivered command. */
    @Update("UPDATE agentCommand SET status = #{status}, completedAt = #{at}, detail = NULL " +
            "WHERE deviceNumber = #{command.deviceNumber} AND id = #{command.id} AND status = 'delivered' " +
            "AND type = #{command.type} AND payload = #{command.payload} AND androidUserApproved")
    int finishUserPermission(@Param("command") AgentCommand command, @Param("status") String status, @Param("at") long at);

    /**
     * The server refuses a command it has not handed out: 'failed' with the reason, but only while it is still pending.
     * One a concurrent check-in already delivered ({@link #claimForDelivery}) is on the device, whose result counts.
     */
    @Update({"UPDATE agentCommand SET status = 'failed', detail = #{detail}, completedAt = #{completedAt} " +
            "WHERE id = #{id} AND deviceNumber = #{deviceNumber} AND status = 'pending'"})
    int failPending(@Param("deviceNumber") String deviceNumber, @Param("id") Integer id,
                    @Param("detail") String detail, @Param("completedAt") Long completedAt);

    /**
     * Two-tier lazy expiry: PENDING ages by creation time, but DELIVERED ages by delivery time
     * with its own (longer) leash — the device already holds a delivered command, and expiring it
     * by createdAt was killing slow in-flight installs at the 60-minute mark. A pending one held back because the
     * device's agent doesn't report its requiresCapability (not among {@code tokens}) gets {@code missing} and that
     * capability as its detail.
     */
    @Update({"UPDATE agentCommand SET status = 'expired', completedAt = #{now}, " +
            "detail = CASE WHEN status = 'pending' AND requiresCapability <> '' AND NOT (requiresCapability = " +
            "ANY(#{tokens,typeHandler=org.apache.ibatis.type.ArrayTypeHandler})) " +
            "THEN #{missing} || requiresCapability ELSE detail END " +
            "WHERE deviceNumber = #{deviceNumber} AND (" +
            "(status = 'pending' AND createdAt < #{pendingCutoff}) OR " +
            "(status = 'delivered' AND deliveredAt IS NOT NULL AND deliveredAt < #{deliveredCutoff}))"})
    void expireStale(@Param("deviceNumber") String deviceNumber, @Param("pendingCutoff") long pendingCutoff,
                     @Param("deliveredCutoff") long deliveredCutoff, @Param("now") long now,
                     @Param("tokens") String[] tokens, @Param("missing") String missing);

    /**
     * End the device's DELIVERED commands of {@code type} handed out before {@code deliveredBefore} (the arrival of
     * a check-in that carried no result for them): see {@code ConfigReconcileDecision.ABANDONED_DETAIL}. 'expired',
     * so a late device result still overwrites it ({@link #markResultWithTime}).
     */
    @Update({"UPDATE agentCommand SET status = 'expired', completedAt = #{now}, detail = #{detail} " +
            "WHERE deviceNumber = #{deviceNumber} AND type = #{type} AND status = 'delivered' " +
            "AND deliveredAt IS NOT NULL AND deliveredAt < #{deliveredBefore}"})
    int abandonDelivered(@Param("deviceNumber") String deviceNumber, @Param("type") String type,
                         @Param("deliveredBefore") long deliveredBefore, @Param("now") long now,
                         @Param("detail") String detail);

    @Select({"SELECT * FROM agentCommand WHERE deviceNumber = #{deviceNumber} AND createdAt >= #{since} " +
            "ORDER BY id DESC LIMIT #{limit}"})
    List<AgentCommand> listHistory(@Param("deviceNumber") String deviceNumber,
                                   @Param("since") long since, @Param("limit") int limit);

    @Select({"SELECT COUNT(*) FROM agentCommand WHERE deviceNumber = #{deviceNumber} AND type = #{type} AND status IN ('pending','delivered')"})
    int countOpenOfType(@Param("deviceNumber") String deviceNumber, @Param("type") String type);

    /** Only a pending row: one already delivered ({@link #claimForDelivery}) is never changed under the device. */
    @Update({"UPDATE agentCommand SET payload = #{payload} WHERE deviceNumber = #{deviceNumber} AND type = #{type} " +
            "AND status = 'pending' AND payload IS DISTINCT FROM #{payload}"})
    int refreshPending(@Param("deviceNumber") String deviceNumber, @Param("type") String type,
                       @Param("payload") String payload);

    @Select({"SELECT * FROM agentCommand WHERE deviceNumber = #{deviceNumber} AND type = #{type} ORDER BY id DESC LIMIT 1"})
    AgentCommand findLatestOfType(@Param("deviceNumber") String deviceNumber, @Param("type") String type);

    @Select({"SELECT * FROM agentCommand WHERE deviceNumber = #{deviceNumber} AND type = #{type} ORDER BY id DESC LIMIT #{limit}"})
    List<AgentCommand> listLatestOfType(@Param("deviceNumber") String deviceNumber, @Param("type") String type,
                                        @Param("limit") int limit);

    @Select({"SELECT * FROM agentCommand WHERE deviceNumber = #{deviceNumber} AND (type IN ('app.install','app.uninstall') " +
            "OR CASE WHEN type = 'users.apps.uninstall' AND androidUserApproved AND status = 'done' THEN " +
            "(payload::json -> 'serialNumber')::text = '0' ELSE FALSE END) " +
            "ORDER BY id DESC LIMIT #{limit}"})
    List<AgentCommand> listLatestAppCommands(@Param("deviceNumber") String deviceNumber, @Param("limit") int limit);
}
