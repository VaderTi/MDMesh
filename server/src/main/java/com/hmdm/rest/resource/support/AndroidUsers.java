/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.DeviceState;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** A serial belongs to one enrollment. Never use a transient Android user ID or an editable label as a target. */
public final class AndroidUsers {
    public static final String CREATE = "users.create";
    public static final String REMOVE = "users.remove";
    public static final String CAPABILITY = "device.androidUsers";
    public static final String INVALID = "error.agent.androidUsers.invalid";
    public static final String UNSAFE = "error.agent.androidUsers.unsafe";
    public static final String UNAVAILABLE = "error.agent.androidUsers.unavailable";
    public static final String BUSY = "error.agent.androidUsers.busy";
    public static final int TTL_SECONDS = 900;
    public static final long MAX_AGE = TTL_SECONDS * 1000L;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> STATES = new HashSet<>(Arrays.asList("foreground", "background", "stopped", "unknown"));

    private AndroidUsers() {}

    public static boolean command(String type) {
        return CREATE.equals(type) || REMOVE.equals(type);
    }

    /** Reject unpaired surrogates, control characters and overlong fields before storing a name or queuing it. */
    public static String name(JsonNode value, boolean allowEmpty) {
        String text = printable(value, 64);
        return text == null || (!allowEmpty && text.isEmpty()) ? null : text;
    }

    static String printable(JsonNode value, int limit) {
        if (value == null || !value.isTextual()) return null;
        String raw = value.textValue();
        if (raw.length() > limit ||
                raw.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE)) {
            return null;
        }
        return raw.trim();
    }

    public static int serial(JsonNode value) {
        return value != null && value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0
                ? value.intValue() : -1;
    }

    static boolean timestamp(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0
                && value.longValue() < 253402300800000L;
    }

    /** Whitelist fields. Aliases, receipt time and permissions are owned by the server, never by a reporting phone. */
    public static ObjectNode snapshot(JsonNode telemetry) {
        if (telemetry == null) return null;
        JsonNode input = telemetry.path("androidUsers");
        JsonNode users = input.path("users");
        if (!input.path("complete").isBoolean() || !input.path("complete").booleanValue()
                || !timestamp(input.path("collectedAt")) || !users.isArray() || users.size() > 256) return null;
        ObjectNode result = JSON.createObjectNode().put("collectedAt", input.get("collectedAt").longValue())
                .put("complete", true);
        ArrayNode entries = result.putArray("users");
        Set<Integer> seen = new HashSet<>();
        boolean foreground = false;
        for (JsonNode user : users) {
            int serial = serial(user.get("serialNumber"));
            String type = serial == 0 ? "owner" : "secondary";
            String session = user.path("sessionState").asText();
            boolean current = "foreground".equals(session);
            if (serial < 0 || !seen.add(serial) || !type.equals(user.path("type").asText())
                    || !STATES.contains(session) || (current && foreground)) return null;
            foreground |= current;
            ObjectNode entry = entries.addObject().put("serialNumber", serial).put("type", type)
                    .put("sessionState", session).put("canRemove", serial > 0 && !current
                            && user.path("canRemove").isBoolean() && user.get("canRemove").booleanValue());
            if (user.path("canManageApps").booleanValue() && !"stopped".equals(session)) {
                entry.put("canManageApps", true);
            }
            String createdName = name(user.get("createdName"), false);
            if (createdName != null) entry.put("createdName", createdName);
            if (timestamp(user.path("lastActivityAt"))) entry.put("lastActivityAt", user.get("lastActivityAt").longValue());
        }
        return seen.contains(0) ? result : null;
    }

    static ObjectNode parse(String text) {
        if (text == null) return null;
        try {
            JsonNode object = JSON.readTree(text);
            return object != null && object.isObject() ? (ObjectNode) object : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    public static ObjectNode view(DeviceState state, boolean supported, long now) {
        ObjectNode inventory = state == null ? null : parse(state.getAndroidUsers());
        if (inventory == null || !inventory.path("users").isArray() || state.getAndroidUsersAt() == null) {
            ObjectNode empty = JSON.createObjectNode().put("complete", false).put("canManage", false);
            empty.putArray("users");
            return empty;
        }
        long reportedAt = state.getAndroidUsersAt();
        boolean current = state.isAndroidUsersComplete() && reportedAt <= now && reportedAt >= now - MAX_AGE;
        inventory.put("reportedAt", reportedAt).put("complete", state.isAndroidUsersComplete())
                .put("canManage", supported && current);
        ObjectNode aliases = parse(state.getAndroidUserAliases());
        for (JsonNode entry : inventory.get("users")) {
            String id = entry.path("serialNumber").asText();
            if (aliases != null && aliases.has(id)) ((ObjectNode) entry).put("alias", aliases.get(id).asText());
        }
        return inventory;
    }

    /** Build the only payload the agent may receive. Never forward a raw administrative request. */
    public static ObjectNode payload(String command, JsonNode request, JsonNode inventory) {
        if (request == null || !request.isObject() || inventory == null) return null;
        if (CREATE.equals(command)) {
            String name = name(request.get("name"), false);
            return name == null ? null : JSON.createObjectNode().put("name", name);
        }
        int target = serial(request.get("serialNumber"));
        if (!REMOVE.equals(command) || target <= 0 || serial(request.get("confirmSerialNumber")) != target) return null;
        for (JsonNode user : inventory.path("users")) {
            if (serial(user.get("serialNumber")) == target && user.path("canRemove").booleanValue()
                    && "secondary".equals(user.path("type").asText()) && !"foreground".equals(user.path("sessionState").asText())) {
                return JSON.createObjectNode().put("serialNumber", target).put("confirmSerialNumber", target);
            }
        }
        return null;
    }

    /** Recheck against this very check-in before claiming. A previous report cannot authorize deletion. */
    public static boolean deliverable(AgentCommand command, ObjectNode inventory, long now) {
        Long issued = command.getCreatedAt();
        if (!command.isAndroidUserApproved() || issued == null || issued <= now - MAX_AGE || issued > now
                || !CAPABILITY.equals(command.getRequiresCapability()) || inventory == null) return false;
        ObjectNode body = parse(command.getPayload());
        return body != null && body.equals(payload(command.getType(), body, inventory));
    }
}
