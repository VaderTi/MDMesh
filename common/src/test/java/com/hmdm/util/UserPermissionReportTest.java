/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.rest.json.agent.CommandHistoryView;
import org.junit.Before;
import org.junit.Test;

import java.io.File;

import static org.junit.Assert.*;

public class UserPermissionReportTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AgentCommand command = new AgentCommand();
    private ObjectNode report;

    @Before public void fixture() throws Exception {
        JsonNode vector = json.readTree(new File("../proto/vectors/user-app-permissions.json"));
        command.setType(CommandPayloads.USER_PERMISSION_SET);
        command.setPayload(vector.path("set").toString());
        command.setRequiresCapability(UserPermissionReport.CAPABILITY);
        command.setAndroidUserApproved(true);
        report = (ObjectNode) vector.get("report");
    }

    @Test public void validReportIsBoundToOneInstallationAndNeverInHistory() {
        command.setDetail(report.toString());
        assertEquals(report, UserPermissionReport.validated(command, command.getDetail()));
        CommandHistoryView view = CommandHistoryView.from(command, true);
        assertEquals("org.example.notes", view.getSubject());
        assertEquals(Integer.valueOf(12), view.getSerialNumber());
        assertNull(view.getDetail());
        for (String key : new String[]{"serialNumber", "packageName", "versionCode", "firstInstallTime", "signerSha256"}) {
            assertNull(UserPermissionReport.validated(command, report.deepCopy().put(key, "different").toString()));
        }
        command.setAndroidUserApproved(false);
        assertNull(UserPermissionReport.validated(command, report.toString()));
    }

    @Test public void permissionEvidenceIsOptionalAndSurvivesOnlyWithKnownTypes() {
        ObjectNode row = (ObjectNode) report.path("permissions").get(0);
        row.put("fixed", true).put("ambiguous", true).put("origin", "user").put("restriction", "android");
        assertEquals(report, UserPermissionReport.validated(command, report.toString()));
        row.put("origin", "unknown").put("granted", true).put("appOp", "ignored");
        assertNull(UserPermissionReport.validated(command, report.toString()));
        row.put("origin", "invented");
        assertNull(UserPermissionReport.validated(command, report.toString()));
        row.put("origin", "unknown").put("fixed", "false");
        assertNull(UserPermissionReport.validated(command, report.toString()));
    }

    @Test public void malformedOrExcessiveResultsCannotReplaceReports() {
        assertNull(UserPermissionReport.validated(command, report + " trailing"));
        ObjectNode invalid = report.deepCopy();
        invalid.withArray("permissions").add(invalid.path("permissions").get(0));
        assertNull(UserPermissionReport.validated(command, invalid.toString()));
        invalid = report.deepCopy();
        ((ObjectNode) invalid.path("permissions").get(0)).remove("canGrant");
        assertNull(UserPermissionReport.validated(command, invalid.toString()));
        invalid = report.deepCopy();
        ((ObjectNode) invalid.path("results").get(0)).put("permission", "unrequested");
        assertNull(UserPermissionReport.validated(command, invalid.toString()));
        ObjectNode partial = report.deepCopy();
        ((ObjectNode) partial.path("results").get(0)).put("reason", "failed");
        assertNull(UserPermissionReport.validated(command, partial.toString()));
        ObjectNode changed = report.deepCopy();
        ((ObjectNode) changed.path("permissions").get(0)).put("policy", "grant");
        assertNull(UserPermissionReport.validated(command, changed.toString()));
        changed.withArray("permissions").removeAll();
        assertNull(UserPermissionReport.validated(command, changed.toString()));
        ((ObjectNode) partial.path("results").get(0)).put("status", "failed").put("reason", "blocked");
        assertEquals(partial, UserPermissionReport.validated(command, partial.toString()));
        partial.put("private", "must be stripped");
        assertFalse(UserPermissionReport.validated(command, partial.toString()).has("private"));
    }

    @Test public void retainedBackgroundGrantNeedsEvidenceOfForegroundRestriction() {
        ((ObjectNode) report.path("permissions").get(3)).put("granted", true).put("ambiguous", true).put("origin", "user");
        assertEquals(report, UserPermissionReport.validated(command, report.toString()));
        ((ObjectNode) report.path("permissions").get(1)).put("appOp", "allowed");
        assertNull(UserPermissionReport.validated(command, report.toString()));
    }

    @Test public void alwaysLocationNeedsAnEffectiveForegroundPermissionWithoutForegroundOnlyAppOp() throws Exception {
        ObjectNode payload = (ObjectNode) json.readTree(command.getPayload());
        ((ObjectNode) payload.path("changes").get(1)).put("locationMode", "always");
        command.setPayload(payload.toString());
        ((ObjectNode) report.path("permissions").get(3)).put("policy", "grant").put("rule", "grant").put("granted", true);
        assertNull(UserPermissionReport.validated(command, report.toString()));
        ((ObjectNode) report.path("permissions").get(1)).put("appOp", "allowed");
        assertEquals(report, UserPermissionReport.validated(command, report.toString()));
    }

    @Test public void aScanCanBeEmptyAndAppOpsAreOptionalButValidated() throws Exception {
        JsonNode vector = json.readTree(new File("../proto/vectors/user-app-permissions.json"));
        command.setType(CommandPayloads.USER_PERMISSION_SCAN);
        command.setPayload(vector.path("scan").toString());
        report.putArray("results");
        report.putArray("permissions");
        assertEquals(report, UserPermissionReport.validated(command, report.toString()));
        ObjectNode item = report.withArray("permissions").addObject().put("name", "android.permission.CAMERA")
                .put("policy", "unknown").put("canGrant", false);
        assertEquals(report, UserPermissionReport.validated(command, report.toString()));
        item.put("appOp", "unsupported-mode");
        assertNull(UserPermissionReport.validated(command, report.toString()));
    }
}
