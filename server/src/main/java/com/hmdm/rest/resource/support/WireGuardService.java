/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.DeviceDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.mapper.AgentCommandMapper;
import com.hmdm.persistence.domain.WireGuardAssignment;
import com.hmdm.persistence.domain.WireGuardProfile;
import com.hmdm.persistence.mapper.WireGuardMapper;
import com.hmdm.security.Actor;
import com.hmdm.util.AgentCapabilityTokens;
import org.mybatis.guice.transactional.Transactional;

import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.hmdm.rest.resource.support.WireGuardConfig.require;

@Singleton
public class WireGuardService {
    public static final String CAPABILITY = "vpn.wireguard";
    public static final String PREFIX = "vpn.wg.";
    private static final int MAX_ASSIGNMENTS = 24;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> FAILURES = Set.of("tunnel_locked", "tunnel_conflict", "tunnel_missing",
            "management_route_overlap", "management_dns_unavailable", "endpoint_dns_unavailable", "rollback_checkin_timeout",
            "rollback_backend_error", "rollback_failed", "vpn_permission_required", "vpn_unavailable",
            "invalid_config", "invalid_payload", "tunnel_must_be_up", "storage_unavailable", "enrollment_changed");

    private final WireGuardMapper db;
    private final AgentCommandMapper queue;
    private final AgentCommandDAO commands;
    private final DeviceDAO devices;
    private final WireGuardSecrets secrets;

    @Inject
    public WireGuardService(WireGuardMapper db, AgentCommandMapper queue, AgentCommandDAO commands, DeviceDAO devices,
                            WireGuardSecrets secrets) {
        this.db = db;
        this.queue = queue;
        this.commands = commands;
        this.devices = devices;
        this.secrets = secrets;
    }

    public static boolean command(String type) {
        return type != null && type.startsWith(PREFIX);
    }

    public List<WireGuardProfile> profiles(int customer) {
        return db.profiles(customer);
    }

    public WireGuardProfile profile(int customer, String id) {
        WireGuardProfile profile = db.profileSummary(customer, id);
        require(profile != null, "profileUnavailable");
        return profile;
    }

    public Map<String, Object> profileSettings(int customer, String id) {
        WireGuardProfile profile = db.profile(customer, id);
        require(profile != null, "profileUnavailable");
        return WireGuardConfig.editableSettings(secrets.decrypt(profileBinding(customer, id), profile.getCiphertext()));
    }

    public List<WireGuardAssignment> assignments(int customer, String device) {
        if (device != null) {
            require(devices.getAccessibleDeviceByNumber(device) != null, "deviceUnavailable");
            return db.assignments(device);
        }
        Set<String> allowed = devices.getDeviceNumbersAccessibleToUser();
        return db.fleet(customer).stream().filter(row -> allowed.contains(row.getDeviceNumber())).toList();
    }

    public List<String> group(int customer, int id) {
        require(devices.areGroupsUsableByUser(List.of(id)), "deviceUnavailable");
        Set<String> allowed = devices.getDeviceNumbersAccessibleToUser();
        List<String> numbers = db.groupDevices(customer, id).stream().filter(allowed::contains).toList();
        require(!numbers.isEmpty() && numbers.size() <= 100, "invalidGroup");
        return numbers;
    }

    public void checkGroupProfiles(int customer, List<String> ids) {
        Set<String> keys = new HashSet<>();
        Set<String> addresses = new HashSet<>();
        for (String id : ids) {
            WireGuardProfile profile = db.profile(customer, id);
            require(profile != null, "profileUnavailable");
            String config = secrets.decrypt(profileBinding(customer, id), profile.getCiphertext());
            // These are canonical lines from WireGuardConfig. Never reuse a device identity inside a group.
            String key = config.lines().filter(line -> line.startsWith("PrivateKey = ")).findFirst().orElseThrow();
            require(keys.add(key), "duplicateGroupIdentity");
            for (String address : profile.getAddresses().split(", ")) {
                require(addresses.add(com.google.common.net.InetAddresses.toAddrString(
                        com.google.common.net.InetAddresses.forString(address.split("/", 2)[0]))), "duplicateGroupIdentity");
            }
        }
    }

    @Transactional
    public WireGuardProfile save(int customer, String id, JsonNode body) {
        require(body != null && body.isObject(), "invalidRequest");
        WireGuardProfile profile;
        boolean creating = id == null;
        boolean keepKeys = flag(body, "preserveKeys", false);
        require(!keepKeys || !creating && body.has("configContent"), "invalidRequest");
        if (creating) {
            profile = new WireGuardProfile();
            profile.setId(UUID.randomUUID().toString());
            profile.setCustomerId(customer);
        } else {
            profile = db.lockProfile(customer, id);
            require(profile != null, "profileUnavailable");
        }
        String name = body.path("name").asText("").strip();
        require(!name.isEmpty() && name.length() <= 80 && name.codePoints().noneMatch(Character::isISOControl), "invalidName");
        profile.setName(name);
        profile.setDefaultLocked(flag(body, "locked", profile.isDefaultLocked()));
        if (creating || body.has("configContent")) {
            String text = body.path("configContent").textValue();
            WireGuardConfig config = keepKeys
                    ? WireGuardConfig.parseKeepingKeys(text,
                            secrets.decrypt(profileBinding(customer, id), profile.getCiphertext()))
                    : WireGuardConfig.parse(text);
            profile.setEndpoints(String.join(", ", config.endpoints()));
            profile.setAddresses(String.join(", ", config.addresses()));
            profile.setDevicePublicKey(config.devicePublicKey());
            profile.setCiphertext(secrets.encrypt(profileBinding(customer, profile.getId()), config.content()));
        } else {
            profile.setCiphertext(null);
        }
        if (creating) db.insertProfile(profile);
        else db.updateProfile(profile);
        audit(customer, null, profile.getId(), null, creating ? "create" : "update");
        profile.setCiphertext(null);
        return profile;
    }

    @Transactional
    public void delete(int customer, String profile) {
        require(db.lockProfile(customer, profile) != null, "profileUnavailable");
        require(db.deleteProfile(customer, profile) == 1, "profileAssigned");
        audit(customer, null, profile, null, "delete");
    }

    @Transactional
    public String reveal(int customer, String id) {
        WireGuardProfile profile = db.profile(customer, id);
        require(profile != null, "profileUnavailable");
        String clear = secrets.decrypt(profileBinding(customer, id), profile.getCiphertext());
        audit(customer, null, id, null, "reveal");
        return clear;
    }

    @Transactional
    public int dispatch(int customer, String number, String tunnelId, String action, JsonNode body) {
        Device device = devices.getAccessibleDeviceByNumber(number);
        require(device != null && device.getCustomerId() == customer && db.lockDevice(number) != null, "deviceUnavailable");
        require(AgentCapabilityTokens.flatten(commands.getDeviceCapabilities(number)).contains(CAPABILITY), "unsupported");
        require(!db.busy(number), "commandPending");

        List<WireGuardAssignment> rows = db.assignments(number);
        ObjectNode payload = JSON.createObjectNode();
        WireGuardAssignment selected = null;
        String type;
        if ("apply".equals(action)) {
            require(body != null && body.isObject(), "invalidRequest");
            String id = body.path("profileId").textValue();
            WireGuardProfile profile = id == null ? null : db.lockProfile(customer, id);
            require(profile != null, "profileUnavailable");
            selected = rows.stream().filter(row -> profile.getId().equals(row.getProfileId())).findFirst().orElse(null);
            require(tunnelId == null || selected != null && tunnelId.equals(selected.getId()), "tunnelUnavailable");
            boolean locked = selected == null ? flag(body, "locked", profile.isDefaultLocked()) : selected.isLocked();
            if (selected != null && body.has("locked")) {
                require(flag(body, "locked", locked) == locked, "explicitLockRequired");
            }
            boolean start = locked || selected != null && selected.isWantedUp() || flag(body, "autoStart", true);
            int timeout = timeout(body);
            if (selected == null) {
                require(rows.size() < MAX_ASSIGNMENTS, "tunnelLimit");
                selected = new WireGuardAssignment();
                selected.setId(UUID.randomUUID().toString());
                selected.setProfileId(id);
                selected.setDeviceNumber(number);
                selected.setName(profile.getName());
                selected.setEndpoints(profile.getEndpoints());
                selected.setAddresses(profile.getAddresses());
                require(db.insertAssignment(selected) == 1, "profileAssigned");
            }
            if (start) checkConflict(rows, selected.getId());
            String clear = secrets.decrypt(profileBinding(customer, id), profile.getCiphertext());
            payload.put("ciphertext", secrets.encrypt(commandBinding(customer, number, selected.getId()), clear));
            payload.put("name", profile.getName());
            payload.put("endpoints", profile.getEndpoints());
            payload.put("addresses", profile.getAddresses());
            payload.put("locked", locked);
            payload.put("autoStart", start);
            payload.put("rollbackTimeoutSec", timeout);
            type = "apply";
        } else if ("status".equals(action)) {
            type = "status";
        } else {
            selected = rows.stream().filter(row -> row.getId().equals(tunnelId)).findFirst().orElse(null);
            require(selected != null, "tunnelUnavailable");
            switch (action) {
                case "up":
                    checkConflict(rows, selected.getId());
                    payload.put("state", "up");
                    payload.put("rollbackTimeoutSec", timeout(body));
                    type = "set_state";
                    break;
                case "down":
                case "remove":
                    require(!selected.isLocked(), "tunnelLocked");
                    payload.put("state", "down");
                    type = "remove".equals(action) ? "remove" : "set_state";
                    break;
                case "lock":
                case "unlock":
                    if ("lock".equals(action)) {
                        require(selected.isActive(), "tunnelMustBeUp");
                        checkConflict(rows, selected.getId());
                    }
                    payload.put("locked", "lock".equals(action));
                    type = "set_lock";
                    break;
                default:
                    throw new WireGuardProblem("invalidAction");
            }
        }

        if (selected != null) payload.put("tunnelId", selected.getId());
        AgentCommand command = new AgentCommand();
        command.setType(PREFIX + type);
        command.setPayload(payload.toString());
        command.setDeviceNumber(number);
        command.setRequiresCapability(CAPABILITY);
        command.setCreatedAt(System.currentTimeMillis());
        command.setStatus("pending");
        command.recordActor(Actor.current());
        queue.insert(command);
        if (selected != null) db.attachCommand(selected.getId(), command.getId());
        audit(customer, number, selected == null ? null : selected.getProfileId(),
                selected == null ? null : selected.getId(), action);
        return command.getId();
    }

    private static void checkConflict(List<WireGuardAssignment> rows, String tunnel) {
        require(rows.stream().noneMatch(row -> !row.getId().equals(tunnel) && (row.isWantedUp() || row.isActive() || row.isLocked())),
                "tunnelConflict");
    }

    private static boolean flag(JsonNode body, String key, boolean fallback) {
        if (!body.has(key)) return fallback;
        require(body.get(key).isBoolean(), "invalidRequest");
        return body.get(key).booleanValue();
    }

    private static int timeout(JsonNode body) {
        if (body == null || !body.has("rollbackTimeoutSec")) return 30;
        JsonNode node = body.get("rollbackTimeoutSec");
        require(node.isIntegralNumber() && node.canConvertToInt() && node.asInt() >= 5 && node.asInt() <= 120, "invalidTimeout");
        return node.asInt();
    }

    /** Called after auth, transport and capability gates. The clear string exists only in the response object. */
    public JsonNode delivery(Device device, AgentCommand command) {
        JsonNode stored = parse(command.getPayload());
        require(stored.isObject(), "invalidRequest");
        if (!(PREFIX + "apply").equals(command.getType())) return stored;
        String tunnel = stored.path("tunnelId").asText();
        ObjectNode payload = ((ObjectNode) stored).deepCopy();
        payload.put("configContent", secrets.decrypt(commandBinding(device.getCustomerId(), device.getNumber(), tunnel),
                payload.remove("ciphertext").textValue()));
        payload.remove("addresses");
        payload.remove("endpoints");
        return payload;
    }

    /** Results only affect the current delivered command. Never retain device-supplied strings in history. */
    @Transactional
    public boolean result(Device device, int id, String status, String detail, long now) {
        String number = device.getNumber();
        AgentCommand command = commands.findByDeviceAndId(number, id);
        if (command == null || !command(command.getType())) return false;
        if (!"delivered".equals(command.getStatus()) || "accepted".equals(status) || db.lockDevice(number) == null) return true;
        JsonNode outcome = parse(detail);
        JsonNode payload = parse(command.getPayload());
        String code = outcome.path("error").asText();
        String error = "done".equals(status) ? null : FAILURES.contains(code) ? code
                : "unsupported".equals(status) ? "unsupported" : "command_failed";
        JsonNode snapshots = outcome.path("tunnels");
        if ("done".equals(status) && (!snapshots.isArray() || snapshots.size() > MAX_ASSIGNMENTS)) {
            status = "failed";
            error = "invalid_report";
        }
        String tunnel = payload.path("tunnelId").asText();
        boolean apply = (PREFIX + "apply").equals(command.getType());
        boolean lock = (PREFIX + "set_lock").equals(command.getType());
        boolean remove = (PREFIX + "remove").equals(command.getType());
        if ("done".equals(status) && ((apply || lock)
                && !validLock(reported(snapshots, tunnel), payload.path("locked").asBoolean())
                || remove && reported(snapshots, tunnel) != null)) {
            status = "failed";
            error = "invalid_report";
        }
        if (db.complete(number, id, status, error, now) != 1) return true;
        for (WireGuardAssignment assignment : db.assignments(number)) {
            boolean target = assignment.getId().equals(tunnel) && Objects.equals(assignment.getCommandId(), id);
            if (target && "done".equals(status) && remove) {
                db.remove(tunnel);
                continue;
            }
            if (target && "done".equals(status)) {
                if (apply || lock) assignment.setLocked(payload.path("locked").asBoolean());
                if (apply) {
                    assignment.setName(payload.path("name").asText());
                    assignment.setAddresses(payload.path("addresses").asText());
                    assignment.setEndpoints(payload.path("endpoints").asText());
                    assignment.setWantedUp(payload.path("autoStart").asBoolean());
                } else if ((PREFIX + "set_state").equals(command.getType())) {
                    assignment.setWantedUp("up".equals(payload.path("state").asText()));
                }
                assignment.setLastError(null);
            }
            boolean updated = snapshot(assignment, reported(snapshots, assignment.getId()), now);
            if (target && error != null) {
                assignment.setLastError(error);
                if (error.startsWith("rollback_")) {
                    audit(device.getCustomerId(), number, assignment.getProfileId(), tunnel, error);
                }
            }
            if (target || updated) db.report(assignment);
        }
        return true;
    }

    @Transactional
    public void telemetry(String number, JsonNode snapshots, long receivedAt) {
        if (snapshots == null || !snapshots.isArray() || snapshots.isEmpty() || snapshots.size() > MAX_ASSIGNMENTS
                || db.lockDevice(number) == null || db.busy(number)) return;
        for (WireGuardAssignment assignment : db.assignments(number)) {
            JsonNode report = reported(snapshots, assignment.getId());
            if (!snapshot(assignment, report, receivedAt)) continue;
            // A stopped backend may still be restoring. Only an explicit intent from an unlocked
            // agent profile can change the desired state, and only outside a console command.
            JsonNode wantedUp = report.path("wantedUp");
            if (!assignment.isLocked() && validLock(report, false) && wantedUp.isBoolean()
                    && (wantedUp.booleanValue() || !assignment.isActive())) {
                assignment.setWantedUp(wantedUp.booleanValue());
            }
            db.report(assignment);
        }
    }

    private static JsonNode reported(JsonNode snapshots, String id) {
        if (snapshots.isArray()) {
            for (JsonNode candidate : snapshots) {
                if (id.equals(candidate.path("tunnelId").textValue())) return candidate;
            }
        }
        return null;
    }

    private static boolean validLock(JsonNode report, boolean expected) {
        return report != null && report.path("locked").isBoolean() && report.path("locked").booleanValue() == expected;
    }

    private static boolean snapshot(WireGuardAssignment assignment, JsonNode report, long now) {
        if (report == null || assignment.getReportedAt() != null && assignment.getReportedAt() >= now) return false;
        String state = report.path("state").asText();
        if (!"up".equals(state) && !"down".equals(state)) return false;
        assignment.setActive("up".equals(state));
        assignment.setLastHandshakeSec(metric(report, "lastHandshakeSec"));
        assignment.setRxBytes(metric(report, "rxBytes"));
        assignment.setTxBytes(metric(report, "txBytes"));
        assignment.setReportedAt(now);
        String error = report.path("lastError").asText();
        if (FAILURES.contains(error)) assignment.setLastError(error);
        if (report.path("locked").isBoolean() && !validLock(report, assignment.isLocked())) {
            assignment.setLastError("lock_state_mismatch");
        }
        return true;
    }

    private static Long metric(JsonNode report, String field) {
        JsonNode value = report.path(field);
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 ? value.longValue() : null;
    }

    private static JsonNode parse(String input) {
        if (input != null && input.length() <= 32_768) {
            try {
                JsonNode node = JSON.readTree(input);
                if (node != null && node.isObject()) return node;
            } catch (Exception ignored) {
                // Invalid input is reported through a stable code.
            }
        }
        return JSON.createObjectNode();
    }

    private void audit(int customer, String number, String profile, String tunnel, String action) {
        Actor actor = Actor.current();
        db.audit(customer, number, profile, tunnel, action, actor.getUserId(), actor.getLogin(), System.currentTimeMillis());
    }

    private static String profileBinding(int customer, String id) {
        return customer + ":profile:" + id;
    }

    private static String commandBinding(int customer, String device, String tunnel) {
        return customer + ":device:" + device + ":" + tunnel;
    }
}
