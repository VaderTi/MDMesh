/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.util.DesiredConfigBuilder;

import java.io.IOException;
import java.util.*;

/** Permission outcomes from the latest config.apply and subsequent package installations. */
public final class PermissionReports {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String MISSING = "failed: app not installed";
    private static final String DEFERRED = "deferred: app not installed";
    private static final Set<String> READINGS = Set.of("applied", "not-requested", "unsupported", DEFERRED);

    private PermissionReports() {}

    public enum Retry { NORMAL, WAIT_FOR_INSTALL, RETRY_NOW, RECOVERED }

    private static JsonNode failedOutcomes(AgentCommand latest, String revision, String agentVersion) {
        if (latest == null || !"failed".equals(latest.getStatus()) || latest.getDeliveredAt() == null
                || latest.getAgentVersion() == null || agentVersion == null || agentVersion.trim().isEmpty()
                || latest.getDetail() == null || !latest.getDetail().contains("app not installed")) return null;
        JsonNode detail = document(latest.getDetail(), revision);
        return detail != null && detail.path("outcomes").isObject() ? detail.get("outcomes") : null;
    }

    /** A local retry can finish the whole document, including a failure outside the missing app's rules. */
    public static boolean recovered(AgentCommand latest, String revision, String agentVersion) {
        JsonNode outcomes = failedOutcomes(latest, revision, agentVersion);
        if (outcomes == null || !agentVersion.equals(latest.getAgentVersion())) return false;
        for (String key : packages(latest, revision).keySet()) {
            String value = outcomes.path(key).textValue();
            if (MISSING.equals(value) || DEFERRED.equals(value)) return true;
        }
        return false;
    }

    /** Old agents failed the command for a missing package. Only pause an unambiguous missing-only failure. */
    public static Retry retry(AgentCommandDAO dao, AgentCommand latest, String revision, String applied,
                              String agentVersion, long now) {
        JsonNode outcomes = failedOutcomes(latest, revision, agentVersion);
        if (outcomes == null) return Retry.NORMAL;
        Map<String, String> packages = packages(latest, revision);
        Set<String> missing = new HashSet<>();
        Iterator<Map.Entry<String, JsonNode>> results = outcomes.fields();
        while (results.hasNext()) {
            Map.Entry<String, JsonNode> entry = results.next();
            String value = entry.getValue().textValue();
            if (value == null) return Retry.NORMAL;
            if (MISSING.equals(value)) {
                String pkg = packages.get(entry.getKey());
                if (pkg == null) return Retry.NORMAL;
                missing.add(pkg);
            } else if (!READINGS.contains(value) && (!value.startsWith("deferred: ")
                    || "deferred: install pending".equals(value))) return Retry.NORMAL;
        }
        if (missing.isEmpty()) return Retry.NORMAL;
        // The baseline version is from the last successful apply. Compare against this failed attempt instead.
        if (!agentVersion.equals(latest.getAgentVersion())) return Retry.RETRY_NOW;
        // A later install can finish the saved document locally, with no second config.apply.
        if (revision.equals(applied)) return Retry.RECOVERED;
        return dao.installedSince(latest.getDeviceNumber(), missing, latest.getDeliveredAt(), now)
                ? Retry.RETRY_NOW : Retry.WAIT_FOR_INSTALL;
    }

    /**
     * Apply only permission changes to the status snapshot, never to the immutable command result.
     * Consume invalid or stale input. Only an outstanding result or a concurrent write calls for a retry.
     */
    public static boolean accept(AgentCommandDAO dao, String number, String applied, JsonNode update, int limit) {
        JsonNode changes = update.path("outcomes");
        if (applied == null || !applied.equals(update.path("revision").textValue())
                || !changes.isObject() || changes.size() == 0 || !update.path("commandId").isTextual()
                || update.toString().length() > limit) return true;
        AgentCommand latest = dao.findLatestOfType(number, DesiredConfigBuilder.COMMAND_TYPE);
        if (latest == null || latest.getDeliveredAt() == null ||
                !String.valueOf(latest.getId()).equals(update.get("commandId").textValue())) return true;
        if ("delivered".equals(latest.getStatus())) return false;
        if (!"done".equals(latest.getStatus())) return true;
        String old = latest.getPermissionReport() == null ? latest.getDetail() : latest.getPermissionReport();
        JsonNode detail = document(old, applied);
        if (detail == null || !detail.path("outcomes").isObject()) return true;
        ObjectNode outcomes = (ObjectNode) detail.get("outcomes");
        Map<String, String> packages = packages(latest, applied);
        Iterator<Map.Entry<String, JsonNode>> updates = changes.fields();
        while (updates.hasNext()) {
            Map.Entry<String, JsonNode> entry = updates.next();
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (!packages.containsKey(key) || !outcomes.path(key).isTextual() || !value.isTextual()
                    || !READINGS.contains(outcomes.get(key).textValue()) || !READINGS.contains(value.textValue())) return true;
            outcomes.set(key, value);
        }
        String merged = detail.toString();
        return merged.length() > limit || merged.equals(old) || dao.updatePermissionReport(number, latest, applied, merged);
    }

    /** Use the delivered rule keys, not a split on dots in package or permission names. */
    private static Map<String, String> packages(AgentCommand command, String revision) {
        JsonNode payload = document(command.getPayload(), revision);
        Map<String, String> packages = new HashMap<>();
        if (payload != null) for (JsonNode rule : payload.path("appPermissions")) {
            String pkg = rule.path("packageName").textValue();
            if (pkg == null || pkg.isEmpty()) continue;
            rule.path("permissions").fieldNames().forEachRemaining(name ->
                    packages.put("appPermissions." + pkg + "." + name, pkg));
        }
        return packages;
    }

    private static JsonNode document(String json, String revision) {
        if (json == null || revision == null) return null;
        try {
            JsonNode doc = JSON.readTree(json);
            return doc != null && revision.equals(doc.path("revision").textValue()) ? doc : null;
        } catch (IOException ignored) {
            return null;
        }
    }
}
