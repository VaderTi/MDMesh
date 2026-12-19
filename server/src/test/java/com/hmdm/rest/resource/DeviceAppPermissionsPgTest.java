/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.notification.AgentWakeHub;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.DeviceDAO;
import com.hmdm.persistence.UnsecureDAO;
import com.hmdm.persistence.domain.Device;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.json.agent.AgentCapabilities;
import com.hmdm.rest.json.agent.AgentCheckInRequest;
import com.hmdm.rest.json.agent.AgentCheckInResponse;
import com.hmdm.rest.json.agent.AgentCommand;
import com.hmdm.rest.json.agent.AgentCommandResult;
import com.hmdm.rest.json.agent.AgentDeviceState;
import com.hmdm.rest.json.agent.ConfigSyncSummary;
import com.hmdm.rest.json.agent.DesiredConfig;
import com.hmdm.rest.resource.support.AppReconciler;
import com.hmdm.rest.resource.support.ConfigReconciler;
import com.hmdm.rest.resource.support.DevicePermissionPolicy;
import com.hmdm.rest.resource.support.InstallHashes;
import com.hmdm.rest.resource.support.KioskLockoutAlert;
import com.hmdm.security.SecurityContext;
import com.hmdm.testsupport.Fakes;
import com.hmdm.testsupport.PgDatabase;
import com.hmdm.util.CryptoUtil;
import org.junit.*;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.Assert.*;

/** Exercise the private API through the production transactions and into the documents used at check-in. */
public class DeviceAppPermissionsPgTest {
    @ClassRule public static final PgDatabase DB = new PgDatabase("device_permissions_");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CAMERA = "android.permission.CAMERA";
    private static final String MIC = "android.permission.RECORD_AUDIO";
    private static final String COARSE = "android.permission.ACCESS_COARSE_LOCATION";
    private static final String FINE = "android.permission.ACCESS_FINE_LOCATION";
    private static final String BG = "android.permission.ACCESS_BACKGROUND_LOCATION";
    private static final String PKG = "org.example.photos";
    private static final String CAPS = "{\"device\":[\"configApply\"],\"appManagement\":[\"runtimePermissions\"]}";

    private final List<String> wakes = new CopyOnWriteArrayList<>();
    private int customer, user, config, app, version;
    private String a, b;
    private AgentWakeHub previousHub;
    private DeviceAppPermissionsResource api;
    private ConfigReconciler reconciler;

    @Before public void setup() throws Exception {
        previousHub = AgentWakeHub.INSTANCE;
        customer = DB.customer();
        user = DB.user(customer, PgDatabase.ORG_ADMIN, true);
        login();
        config = DB.configuration(customer, "warehouse");
        app = DB.scalar("INSERT INTO applications(pkg, name, customerId) VALUES ('" + PKG + "', 'Photos', "
                + customer + ") RETURNING id");
        version = DB.scalar("INSERT INTO applicationVersions(applicationId, version, requestedPermissions) VALUES ("
                + app + ", '1.0', '" + CAMERA + "," + MIC + "," + COARSE + ",android.permission.INTERNET') RETURNING id");
        DB.sql("UPDATE applications SET latestVersion=" + version + " WHERE id=" + app,
                "INSERT INTO configurationApplications(configurationId, applicationId, applicationVersionId, action, "
                        + "remove, showIcon) VALUES (" + config + "," + app + "," + version + ",1,false,true)",
                "INSERT INTO configurationAppPermissions(configurationId,applicationId,permission,state) VALUES ("
                        + config + "," + app + ",'" + CAMERA + "','grant')");
        a = enroll("a");
        b = enroll("b");
        api = new DeviceAppPermissionsResource(DB.get(DevicePermissionService.class), new AgentWakeHub(null) {
            @Override public void wake(String number, String kind) { wakes.add(number); }
        });
        reconciler = new ConfigReconciler(DB.get(UnsecureDAO.class), DB.get(AgentCommandDAO.class), Fakes.noExtensionPoints());
    }

    private String enroll(String prefix) throws Exception {
        String number = prefix + customer;
        DB.sql("INSERT INTO devices(number,customerId,configurationId,lastUpdate,agentSecretHash,agentCapabilities)"
                + " VALUES ('" + number + "'," + customer + "," + config + ",0,'"
                + CryptoUtil.getSHA256String("secret-" + number) + "','" + CAPS + "')");
        return number;
    }

    private void login() {
        SecurityContext.init(Fakes.user(user, customer, "edit_devices", "configurations"));
    }

    @After public void cleanup() {
        SecurityContext.release();
        AgentWakeHub.INSTANCE = previousHub;
    }

    private DevicePermissionPolicy view(Response result) {
        assertEquals(result.getMessage(), Response.ResponseStatus.OK, result.getStatus());
        return (DevicePermissionPolicy) result.getData();
    }

    private DevicePermissionPolicy read() { return view(api.read(a)); }

    private ObjectNode target(DevicePermissionPolicy before) {
        return JSON.createObjectNode().put("version", before.version).put("applicationId", app).put("packageName", PKG);
    }

    private String edit(DevicePermissionPolicy before, String name, String state) {
        return target(before).put("permission", name).put("state", state).toString();
    }

    private DesiredConfig document(String number) {
        return reconciler.currentDocument(DB.get(DeviceDAO.class).getAccessibleDeviceByNumber(number));
    }

    /** Both check-ins go through device authentication, the real command queue and the delivery transaction. */
    private void sync(String number, DesiredConfig expected) throws Exception {
        AgentResource agent = new AgentResource(DB.get(UnsecureDAO.class), null, DB.get(AgentCommandDAO.class),
                reconciler, new AppReconciler(null, null, null, null), new AgentCheckInLimitsTest.NoopRequeuer(),
                new InstallHashes(null, null), new KioskLockoutAlert(null, null, null), null);
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setDeviceId(number);
        req.setCapabilities(new AgentCapabilities(JSON.readTree(CAPS)));
        String authorization = "Bearer secret-" + number;
        Response first = agent.checkin(authorization, null, req);
        assertEquals(first.getMessage(), Response.ResponseStatus.OK, first.getStatus());
        List<AgentCommand> commands = ((AgentCheckInResponse) first.getData()).getCommands();
        assertEquals(1, commands.size());
        AgentCommand apply = commands.get(0);
        assertEquals("config.apply", apply.getType());
        assertEquals(expected.getRevision(), apply.getPayload().get("revision").asText());
        assertEquals(JSON.valueToTree(expected.getAppPermissions()), apply.getPayload().get("appPermissions"));
        AgentCommandResult result = new AgentCommandResult();
        result.setCommandId(apply.getCommandId());
        result.setStatus("done");
        req.setResults(List.of(result));
        AgentDeviceState state = new AgentDeviceState();
        state.setAppliedConfigRevision(expected.getRevision());
        req.setState(state);
        Response second = agent.checkin(authorization, null, req);
        assertEquals(second.getMessage(), Response.ResponseStatus.OK, second.getStatus());
        assertTrue(((AgentCheckInResponse) second.getData()).getCommands().isEmpty());
    }

    @Test public void overridesOnlyOnePairAndSyncCountsBothDocuments() throws Exception {
        DevicePermissionPolicy start = read();
        assertTrue(start.canEdit && start.supported);
        assertEquals(3, start.apps.get(0).requestedPermissions.size());
        String shared = document(b).getRevision();
        assertEquals(shared, document(a).getRevision());
        DevicePermissionPolicy pin = view(api.update(a, edit(start, CAMERA, "grant")));
        assertFalse(pin.changed);
        assertNotEquals(start.version, pin.version);
        assertEquals(shared, document(a).getRevision());
        assertTrue(wakes.isEmpty());
        assertEquals(DevicePermissionService.STALE, api.update(a, edit(start, CAMERA, "deny")).getMessage());
        DB.sql("UPDATE configurationAppPermissions SET state='deny' WHERE configurationId=" + config);
        assertEquals(DevicePermissionService.STALE, api.update(a, edit(pin, CAMERA, "inherit")).getMessage());
        assertEquals("grant", read().apps.get(0).effective.get(CAMERA));
        assertEquals("deny", view(api.read(b)).apps.get(0).effective.get(CAMERA));
        DevicePermissionPolicy mic = view(api.update(a, edit(read(), MIC, "deny")));
        assertTrue(mic.changed);
        assertEquals(List.of(a), wakes);
        assertEquals(mic.version, read().version);
        DesiredConfig first = document(a), second = document(b);
        assertEquals(mic.apps.get(0).effective, first.getAppPermissions().get(0).getPermissions());
        assertFalse(second.getAppPermissions().get(0).getPermissions().containsKey(MIC));
        assertNotEquals(first.getRevision(), second.getRevision());
        sync(a, first);
        sync(b, second);
        AgentAdminResource admin = new AgentAdminResource(null, DB.get(AgentCommandDAO.class), DB.get(UnsecureDAO.class),
                DB.get(DeviceDAO.class), null, null, reconciler, null, null);
        ConfigSyncSummary summary = (ConfigSyncSummary) ((List<?>) admin.getSyncSummary().getData()).get(0);
        assertEquals(2, summary.getInSync());
        DevicePermissionPolicy reset = view(api.update(a, edit(mic, CAMERA, "inherit")));
        assertEquals("deny", reset.apps.get(0).effective.get(CAMERA));
        view(api.update(a, edit(reset, MIC, "inherit")));
        assertEquals(second.getRevision(), document(a).getRevision());
        sync(a, second);
        assertEquals(List.of(a, a, a), wakes);
        assertEquals(1, DB.scalar("SELECT count(*) FROM configurationAppPermissions WHERE configurationId=" + config));
    }

    @Test public void locationPinsFutureMembersAndResetsAllKeys() throws Exception {
        String change = target(read()).put("locationMode", "foreground").put("precise", false).toString();
        DevicePermissionPolicy location = view(api.update(a, change));
        assertEquals("grant", location.apps.get(0).overrides.get(COARSE));
        assertEquals("deny", location.apps.get(0).overrides.get(FINE));
        assertEquals("deny", location.apps.get(0).overrides.get(BG));
        DB.sql("UPDATE applicationVersions SET requestedPermissions='" + FINE + "," + BG + "' WHERE id=" + version,
                "INSERT INTO configurationAppPermissions(configurationId,applicationId,permission,state) VALUES ("
                        + config + "," + app + ",'" + BG + "','grant')");
        assertEquals("deny", read().apps.get(0).effective.get(BG));
        String reset = target(read()).put("locationMode", "inherit").put("precise", false).toString();
        DevicePermissionPolicy after = view(api.update(a, reset));
        assertEquals("grant", after.apps.get(0).effective.get(BG));
        assertTrue(read().apps.get(0).overrides.isEmpty());
    }

    @Test public void deliveryWaitsForAnEditAndChecksTheCommittedRules() throws Exception {
        Device device = DB.get(DeviceDAO.class).getAccessibleDeviceByNumber(a);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection c = DB.connect(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("SELECT id FROM devices WHERE id=" + device.getId() + " FOR UPDATE");
            Future<?> delivery = pool.submit(() -> reconciler.withDeliveryPolicy(device, doc -> {
                assertEquals("deny", doc.getAppPermissions().get(0).getPermissions().get(CAMERA));
                return null;
            }));
            DB.awaitLockWaits(1, delivery);
            assertFalse(delivery.isDone());
            s.execute("INSERT INTO deviceAppPermissions(deviceId,applicationId,packageName,permission,state) VALUES ("
                    + device.getId() + "," + app + ",'" + PKG + "','" + CAMERA + "','deny')");
            c.commit();
            delivery.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void moveKeepsASamePackagePinAndResetReleasesTheLastRule() throws Exception {
        DevicePermissionPolicy pin = view(api.update(a, edit(read(), CAMERA, "deny")));
        int other = DB.configuration(customer, "other");
        DB.sql("INSERT INTO configurationApplications(configurationId,applicationId,applicationVersionId,action,remove,"
                + "showIcon) VALUES (" + other + "," + app + "," + version + ",1,false,true)",
                "UPDATE devices SET configurationId=" + other + " WHERE number='" + a + "'");
        assertEquals(DevicePermissionService.STALE, api.update(a, edit(pin, CAMERA, "inherit")).getMessage());
        assertEquals("deny", read().apps.get(0).effective.get(CAMERA));
        view(api.update(a, edit(read(), CAMERA, "inherit")));
        assertTrue(document(a).getAppPermissions().isEmpty());
        assertEquals("grant", document(b).getAppPermissions().get(0).getPermissions().get(CAMERA));
    }

    @Test public void locationRollsBackEveryRowWhenOneWriteFails() throws Exception {
        DB.sql("ALTER TABLE deviceAppPermissions ADD CONSTRAINT test_reject_fine CHECK (applicationId <> " + app
                + " OR permission <> '" + FINE + "')");
        try {
            String request = target(read()).put("locationMode", "deny").put("precise", false).toString();
            assertThrows(RuntimeException.class, () -> api.update(a, request));
            assertTrue(read().apps.get(0).overrides.isEmpty());
            assertTrue(wakes.isEmpty());
        } finally {
            DB.sql("ALTER TABLE deviceAppPermissions DROP CONSTRAINT test_reject_fine");
        }
    }

    @Test public void protectsTheAgentAndAcceptsNewRuntimeNamesConfirmedByBothApkAndScan() throws Exception {
        String uwb = "android.permission.UWB_RANGING";
        String scan = "{\"apps\":[{\"pkg\":\"" + PKG + "\",\"permissions\":[{\"name\":\"" + uwb + "\"}]}]}";
        DB.sql("UPDATE applicationVersions SET requestedPermissions='" + uwb + "' WHERE id=" + version,
                "INSERT INTO agentCommand(deviceNumber,type,payload,status,createdAt,detail) VALUES ('" + a
                        + "','apps.permissions','{}','done',0,'" + scan + "')");
        view(api.update(a, edit(read(), uwb, "deny")));
        DB.sql("UPDATE applications SET pkg='com.mdmesh.agent' WHERE id=" + app);
        assertTrue(read().apps.get(0).inactive);
        String agent = edit(read(), uwb, "grant").replace(PKG, "com.mdmesh.agent");
        assertEquals(DevicePermissionService.INVALID, api.update(a, agent).getMessage());
        view(api.update(a, edit(read(), uwb, "inherit")));
        assertTrue(read().apps.isEmpty());
    }

    @Test public void rejectsInvalidOrUnrequestedChangesAndUsesScanOnlyForUnknownManifest() throws Exception {
        String scan = "{\"apps\":[{\"pkg\":\"" + PKG + "\",\"permissions\":[{\"name\":\"" + MIC + "\"}]}]}";
        DB.sql("INSERT INTO agentCommand(deviceNumber,type,payload,status,createdAt,detail) VALUES ('" + a
                + "','apps.permissions','{}','done',0,'" + scan + "')",
                "UPDATE applicationVersions SET requestedPermissions='' WHERE id=" + version);
        DevicePermissionPolicy v = read();
        for (String invalid : List.of("{}", "null", edit(v, MIC, "deny"), edit(v, CAMERA, "default"),
                edit(v, COARSE, "grant"), edit(v, MIC, "grant").replace(PKG, "other"),
                target(v).put("locationMode", "always").put("precise", true).toString())) {
            assertEquals(DevicePermissionService.INVALID, api.update(a, invalid).getMessage());
        }
        DB.sql("UPDATE applicationVersions SET requestedPermissions=null WHERE id=" + version);
        assertTrue(view(api.read(b)).apps.get(0).requestedPermissions.isEmpty());
        view(api.update(a, edit(read(), MIC, "deny")));
        DB.sql("UPDATE devices SET agentCapabilities='{}' WHERE number='" + a + "'",
                "DELETE FROM agentCommand WHERE deviceNumber='" + a + "'");
        assertFalse(read().supported);
        assertEquals(DevicePermissionService.INVALID, api.update(a, edit(read(), MIC, "grant")).getMessage());
        view(api.update(a, edit(read(), MIC, "inherit")));
        assertTrue(read().apps.get(0).overrides.isEmpty());
    }

    @Test public void inactiveBindingCanBeClearedAndNeverMovesToRenamedPackage() throws Exception {
        view(api.update(a, edit(read(), CAMERA, "deny")));
        DB.sql("UPDATE configurationApplications SET action=4 WHERE configurationId=" + config);
        assertTrue(read().apps.get(0).inactive);
        assertTrue(document(a).getAppPermissions().isEmpty());
        assertEquals(DevicePermissionService.INVALID, api.update(a, edit(read(), CAMERA, "grant")).getMessage());
        DB.sql("UPDATE configurationApplications SET action=1 WHERE configurationId=" + config);
        assertEquals("deny", document(a).getAppPermissions().get(0).getPermissions().get(CAMERA));
        DB.sql("UPDATE applications SET pkg='org.example.new' WHERE id=" + app);
        assertTrue(read().apps.stream().allMatch(row -> row.conflict));
        assertEquals("grant", document(a).getAppPermissions().get(0).getPermissions().get(CAMERA));
        DevicePermissionPolicy cleared = view(api.update(a, edit(read(), CAMERA, "inherit")));
        assertFalse(cleared.changed);
        assertEquals(1, cleared.apps.size());
        assertFalse(cleared.apps.get(0).conflict);
    }

    @Test public void permissionChecksAreRepeatedOnWrite() throws Exception {
        String request = edit(read(), CAMERA, "deny");
        SecurityContext.init(Fakes.user(user, customer, "configurations"));
        assertFalse(read().canEdit);
        denied(api.update(a, request));
        SecurityContext.init(Fakes.user(user, customer, "edit_devices"));
        denied(api.read(a));
        denied(api.update(a, request));
        SecurityContext.init(Fakes.user(DB.user(customer, PgDatabase.ORG_ADMIN, false), customer, "configurations", "edit_devices"));
        denied(api.update(a, request));
        int other = DB.customer();
        SecurityContext.init(Fakes.user(DB.user(other, PgDatabase.ORG_ADMIN, true), other, "configurations", "edit_devices"));
        denied(api.read(a));
        denied(api.update(a, request));
        login();
        DB.sql("UPDATE users SET allConfigAvailable=false WHERE id=" + user);
        denied(api.read(a));
        denied(api.update(a, request));
        DB.sql("UPDATE users SET allConfigAvailable=true WHERE id=" + user,
                "UPDATE devices SET wipedAt=1 WHERE number='" + a + "'");
        denied(api.update(a, request));
        assertTrue(wakes.isEmpty());
    }

    private void denied(Response result) {
        assertEquals(Response.PERMISSION_DENIED().getMessage(), result.getMessage());
        assertEquals(Response.ResponseStatus.ERROR, result.getStatus());
    }

    @Test public void concurrentEditorsCannotOverwriteOneAnotherAndDeviceDeletionCascades() throws Exception {
        DevicePermissionPolicy start = read();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier ready = new CyclicBarrier(2);
        List<Future<Response>> results = new ArrayList<>();
        try {
            for (String name : List.of(CAMERA, MIC)) results.add(pool.submit(() -> {
                login();
                try {
                    ready.await(10, TimeUnit.SECONDS);
                    return api.update(a, edit(start, name, "deny"));
                } finally {
                    SecurityContext.release();
                }
            }));
            int successful = 0;
            for (Future<Response> future : results) {
                Response result = future.get(30, TimeUnit.SECONDS);
                if (result.getStatus() == Response.ResponseStatus.OK) successful++;
                else assertEquals(DevicePermissionService.STALE, result.getMessage());
            }
            assertEquals(1, successful);
            assertEquals(1, read().apps.get(0).overrides.size());
        } finally {
            pool.shutdownNow();
        }
        DB.sql("DELETE FROM devices WHERE number='" + a + "'");
        assertEquals(0, DB.scalar("SELECT count(*) FROM deviceAppPermissions WHERE applicationId=" + app));
        enroll("a");
        assertTrue(read().apps.get(0).overrides.isEmpty());
        assertNotEquals(start.version, read().version);
    }
}
