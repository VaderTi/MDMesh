/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.notification.AgentWakeHub;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.ApplicationDAO;
import com.hmdm.persistence.ConfigurationDAO;
import com.hmdm.persistence.ConfigurationFileDAO;
import com.hmdm.rest.resource.support.ApkHashResolver;
import com.hmdm.rest.resource.support.ConfigAppInstaller;
import com.hmdm.persistence.DeviceDAO;
import com.hmdm.persistence.UnsecureDAO;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceAppOverride;
import com.hmdm.persistence.domain.DeviceSearchRequest;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.json.view.devicelist.DeviceListView;
import com.hmdm.rest.json.agent.AgentCapabilities;
import com.hmdm.rest.json.agent.AgentCheckInRequest;
import com.hmdm.rest.json.agent.AgentCheckInResponse;
import com.hmdm.rest.json.agent.AgentCommand;
import com.hmdm.rest.json.agent.AgentCommandResult;
import com.hmdm.rest.json.agent.AgentDeviceState;
import com.hmdm.rest.json.agent.ConfigStatusView;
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
import com.hmdm.util.CommandPayloads;
import org.junit.*;

import java.io.File;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    private ObjectNode change(String name, String state) {
        return JSON.createObjectNode().put("applicationId", app).put("packageName", PKG)
                .put("permission", name).put("state", state);
    }

    private ObjectNode location(String mode) {
        return JSON.createObjectNode().put("applicationId", app).put("packageName", PKG)
                .put("locationMode", mode).put("precise", false);
    }

    private String batch(DevicePermissionPolicy before, ObjectNode... changes) {
        ObjectNode request = JSON.createObjectNode().put("version", before.version);
        request.putArray("changes").addAll(List.of(changes));
        return request.toString();
    }

    private DesiredConfig document(String number) {
        return reconciler.currentDocument(DB.get(DeviceDAO.class).getAccessibleDeviceByNumber(number));
    }

    @Test public void appOverridesReplaceProfileActionsOnlyForTheTargetDeviceAndOwner() throws Exception {
        DB.sql("UPDATE applicationVersions SET versionCode=4 WHERE id=" + version,
                "UPDATE configurationApplications SET action=4 WHERE configurationId=" + config);
        UnsecureDAO dao = DB.get(UnsecureDAO.class);
        int deviceId = DB.get(DeviceDAO.class).getAccessibleDeviceByNumber(a).getId();
        String shared = document(b).getRevision();
        assertEquals(List.of(PKG), document(a).getAppUninstallPackages());

        DeviceAppOverride row = new DeviceAppOverride();
        row.setDeviceId(deviceId);
        row.setPackageName(PKG);
        row.setSerialNumber(12);
        row.setMode("uninstall");
        dao.saveAppOverride(row);
        assertEquals(shared, document(a).getRevision());

        row.setSerialNumber(0);
        row.setMode("unmanaged");
        dao.saveAppOverride(row);
        assertNull(document(a).getAppUninstallPackages());
        assertEquals(shared, document(b).getRevision());
        assertEquals(List.of("unmanaged", "uninstall"), dao.getAppOverrides(new Integer[]{deviceId})
                .stream().map(DeviceAppOverride::getMode).collect(java.util.stream.Collectors.toList()));

        row.setMode("install");
        row.setApplicationId(app);
        row.setVersionId(version);
        row.setVersionCode(4);
        dao.saveAppOverride(row);
        assertNull(document(a).getAppUninstallPackages());
        assertEquals(Integer.valueOf(version), dao.overrideApplication(row).getUsedVersionId());
        assertEquals("grant", document(a).getAppPermissions().get(0).getPermissions().get(CAMERA));
        assertEquals(List.of(PKG), document(b).getAppUninstallPackages());

        row.setMode("inherit");
        dao.saveAppOverride(row);
        assertEquals(shared, document(a).getRevision());
        assertEquals(12, dao.getAppOverrides(new Integer[]{deviceId}).get(0).getSerialNumber());

        DB.sql("UPDATE configurationApplications SET action=1 WHERE configurationId=" + config);
        row.setMode("uninstall");
        dao.saveAppOverride(row);
        assertEquals(List.of(PKG), document(a).getAppUninstallPackages());
        assertTrue(document(a).getAppPermissions().isEmpty());
        assertNull(document(b).getAppUninstallPackages());
    }

    @Test public void secondaryOverrideQueuesAtMostOneAttemptPerInventory() throws Exception {
        AgentCommandDAO dao = DB.get(AgentCommandDAO.class);
        DB.sql("INSERT INTO device_state(deviceNumber,updatedAt) VALUES ('" + a + "',100)",
                "INSERT INTO android_user_apps(deviceNumber,serialNumber,collectedAt,apps) VALUES ('"
                        + a + "',12,100,'[]')");
        com.hmdm.persistence.domain.AgentCommand command = new com.hmdm.persistence.domain.AgentCommand();
        command.setDeviceNumber(a);
        command.setType(CommandPayloads.USER_UNINSTALL);
        command.setStatus("pending");
        command.setCreatedAt(101L);
        command.setAndroidUserApproved(true);
        ObjectNode payload = JSON.createObjectNode().put("serialNumber", 12).put("packageName", PKG)
                .put("overrideInventoryCollectedAt", 100);
        command.setPayload(payload.toString());
        assertFalse(dao.insertUserAppOverride(command, 12, 99));
        assertTrue(dao.insertUserAppOverride(command, 12, 100));
        assertFalse(dao.insertUserAppOverride(command, 12, 100));
        assertTrue(dao.failPending(a, command.getId(), "test", 102L));
        assertFalse(dao.insertUserAppOverride(command, 12, 100));

        DB.sql("UPDATE android_user_apps SET collectedAt=103 WHERE deviceNumber='" + a + "' AND serialNumber=12");
        command.setCreatedAt(104L);
        command.setPayload(payload.put("overrideInventoryCollectedAt", 103).toString());
        assertTrue(dao.insertUserAppOverride(command, 12, 103));
    }

    private AgentCheckInRequest request(String number) throws Exception {
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setDeviceId(number);
        req.setCapabilities(new AgentCapabilities(JSON.readTree(CAPS)));
        return req;
    }

    private AgentCheckInResponse checkIn(AgentCheckInRequest req) {
        AgentResource agent = new AgentResource(DB.get(UnsecureDAO.class), null, DB.get(AgentCommandDAO.class),
                reconciler, new AppReconciler(null, null, null, null), new AgentCheckInLimitsTest.NoopRequeuer(),
                new InstallHashes(null, null), new KioskLockoutAlert(null, null, null), null);
        Response response = agent.checkin("Bearer secret-" + req.getDeviceId(), null, req);
        assertEquals(response.getMessage(), Response.ResponseStatus.OK, response.getStatus());
        return (AgentCheckInResponse) response.getData();
    }

    private AgentAdminResource admin() {
        AgentAdminResource resource = new AgentAdminResource(null, DB.get(AgentCommandDAO.class), DB.get(UnsecureDAO.class),
                DB.get(DeviceDAO.class), new AgentWakeHub(DB.get(AgentCommandDAO.class)) {
                    @Override public void wake(String number, String kind) { }
                }, new ConfigAppInstaller(DB.get(UnsecureDAO.class), DB.get(AgentCommandDAO.class), null,
                        new ApkHashResolver(".", "https://mdm.example")), reconciler, null, null);
        try {
            java.lang.reflect.Field field = AgentAdminResource.class.getDeclaredField("applicationDAO");
            field.setAccessible(true);
            field.set(resource, DB.get(ApplicationDAO.class));
            field = AgentAdminResource.class.getDeclaredField("locationPolicyDAO");
            field.setAccessible(true);
            field.set(resource, DB.get(com.hmdm.persistence.DeviceLocationPolicyDAO.class));
        } catch (Exception e) { throw new AssertionError(e); }
        return resource;
    }

    @Test public void usersInstallReplacesRemovalAndResetCancelsUndeliveredApk() throws Exception {
        SecurityContext.release();
        SecurityContext.init(Fakes.user(user, customer, "edit_devices", "configurations", "applications"));
        DB.sql("UPDATE applicationVersions SET versionCode=77,url='https://cdn.example/app.apk',apkHash=repeat('a',64) WHERE id=" + version,
                "UPDATE configurationApplications SET action=4 WHERE configurationId=" + config,
                "UPDATE devices SET agentCapabilities='{\"device\":[\"androidUsers\",\"androidUserApps\"]}' WHERE number='" + a + "'",
                "INSERT INTO device_state(deviceNumber,updatedAt,androidUsersAt,androidUsersComplete,androidUsers) VALUES ('"
                        + a + "',1," + System.currentTimeMillis() + ",true,'{\"users\":[{\"type\":\"owner\",\"serialNumber\":0,"
                        + "\"sessionState\":\"foreground\",\"canManageApps\":true}]}')");
        AgentAdminResource resource = admin();
        ObjectNode change = JSON.createObjectNode().put("confirmSerialNumber", 0).put("mode", "install")
                .put("packageName", PKG).put("applicationId", app).put("versionId", version)
                .put("versionCode", 77).put("confirmSharedUpdate", true);
        Response result = resource.updateAndroidAppPolicy(a, 0, change);
        assertEquals(result.getMessage(), Response.ResponseStatus.OK, result.getStatus());
        AgentCommandDAO commands = DB.get(AgentCommandDAO.class);
        assertNull(document(a).getAppUninstallPackages());
        assertEquals(List.of(PKG), document(b).getAppUninstallPackages());
        assertTrue(commands.listPending(a).stream().anyMatch(c -> "app.install".equals(c.getType())));
        assertTrue(commands.listEvents(a, 0, 100).stream().anyMatch(e -> "appOverrideChanged".equals(e.getType())));
        assertEquals(Response.ResponseStatus.OK, resource.updateAndroidAppPolicy(a, 0,
                change.put("mode", "inherit").put("confirmRemoval", true)).getStatus());
        assertEquals(List.of(PKG), document(a).getAppUninstallPackages());
        assertTrue(commands.listPending(a).isEmpty());
    }

    @Test public void deviceLocationPolicyPersistsAuditsReconcilesAndStaysScoped() {
        AgentAdminResource resource = admin();
        assertEquals("off", document(a).getLocation().getMode()); // profile is Do Not Track
        AgentAdminResource.LocationPolicyRequest enabled = new AgentAdminResource.LocationPolicyRequest();
        enabled.services = "on";
        enabled.reporting = "active";
        assertNotEquals(Response.ResponseStatus.OK, resource.putLocationPolicy(a, enabled).getStatus());
        enabled.confirmTracking = true;
        enabled.setTelemetryIntervalMinutes(30);
        assertEquals(Response.ResponseStatus.OK, resource.putLocationPolicy(a, enabled).getStatus());

        com.hmdm.persistence.domain.DeviceLocationPolicy saved = DB.get(UnsecureDAO.class).getDeviceLocationPolicy(
                DB.get(DeviceDAO.class).getAccessibleDeviceByNumber(a).getId());
        assertNotNull(saved);
        assertEquals("on", saved.getServices());
        assertEquals(Integer.valueOf(30), saved.getTelemetryIntervalMinutes());
        assertEquals("active", saved.getReporting());
        assertEquals("active", document(a).getLocation().getMode());
        assertEquals("off", document(b).getLocation().getMode());
        assertTrue(DB.get(AgentCommandDAO.class).listEvents(a, 0, 100).stream()
                .anyMatch(event -> "locationPolicyChanged".equals(event.getType())));

        AgentAdminResource.LocationPolicyRequest inherited = new AgentAdminResource.LocationPolicyRequest();
        inherited.services = "inherit";
        inherited.setTelemetryIntervalMinutes(null);
        inherited.reporting = "inherit";
        assertEquals(Response.ResponseStatus.OK, resource.putLocationPolicy(a, inherited).getStatus());
        saved = DB.get(UnsecureDAO.class).getDeviceLocationPolicy(DB.get(DeviceDAO.class).getAccessibleDeviceByNumber(a).getId());
        assertEquals("inherit", saved.getServices());
        assertNull(saved.getTelemetryIntervalMinutes());
        assertEquals("inherit", saved.getReporting());
        assertEquals("off", document(a).getLocation().getMode());
        assertEquals("off", document(b).getLocation().getMode());
    }

    private ConfigSyncSummary summary() {
        return (ConfigSyncSummary) ((List<?>) admin().getSyncSummary().getData()).get(0);
    }

    @Test public void searchBySyncReturnsTheOfflineMismatchAndItsConfiguration() throws Exception {
        DB.sql("INSERT INTO device_state(deviceNumber,updatedAt,appliedConfigRevision) VALUES ('"
                + b + "', 1, 'old')");
        assertEquals(1, summary().getOutOfSync());
        DeviceResource resource = new DeviceResource(DB.get(DeviceDAO.class), DB.get(ConfigurationDAO.class), null,
                DB.get(ConfigurationFileDAO.class), null, DB.get(UnsecureDAO.class), null);
        resource.setConfigReconciler(reconciler);
        DeviceSearchRequest request = new DeviceSearchRequest();
        request.setSync(DeviceSearchRequest.SyncFilter.OUT_OF_SYNC);
        request.setConfigurationId(config);
        Response response = resource.getAllDevices(request);
        assertEquals(Response.ResponseStatus.OK, response.getStatus());
        DeviceListView view = (DeviceListView) response.getData();
        assertEquals(1L, (long) view.getDevices().getTotalItemsCount());
        assertEquals(1, view.getDevices().getItems().size());
        assertEquals(b, view.getDevices().getItems().get(0).getNumber());
        assertTrue(view.getConfigurations().containsKey(config));
    }

    private ConfigStatusView status() {
        return (ConfigStatusView) admin().getConfigStatus(a).getData();
    }

    /** Both check-ins go through device authentication, the real command queue and the delivery transaction. */
    private void sync(String number, DesiredConfig expected) throws Exception {
        AgentCheckInRequest req = request(number);
        List<AgentCommand> commands = checkIn(req).getCommands();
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
        assertTrue(checkIn(req).getCommands().isEmpty());
    }

    private static final String KEY = "appPermissions." + PKG + "." + CAMERA;

    private AgentCheckInRequest apply(String number, String versionName) throws Exception {
        AgentCheckInRequest req = request(number);
        req.setState(new AgentDeviceState());
        req.getState().setAgentVersion(versionName);
        AgentCommand command = checkIn(req).getCommands().get(0);
        AgentCommandResult ack = new AgentCommandResult();
        ack.setCommandId(command.getCommandId());
        req.setResults(List.of(ack));
        return req;
    }

    @Test public void lateInstallUpdatesLiveStatusAndSummaryWithoutChangingCommandHistory() throws Exception {
        ObjectNode vector = (ObjectNode) JSON.readTree(new File("../proto/vectors/deferred-permissions.json"));
        AgentCheckInRequest req = apply(a, "1.2.3");
        AgentCommandResult ack = req.getResults().get(0);
        String revision = document(a).getRevision();
        ObjectNode waiting = ((ObjectNode) vector.get("waiting")).put("revision", revision);
        ((ObjectNode) waiting.get("outcomes")).put("kiosk", "applied");
        ObjectNode installed = ((ObjectNode) vector.get("installed")).put("revision", revision)
                .put("commandId", ack.getCommandId());
        ack.setStatus("done");
        ack.setDetail(waiting.toString());
        req.getState().setAppliedConfigRevision(revision);
        AgentCheckInRequest early = request(a);
        early.setState(req.getState());
        early.setPermissionOutcomes(installed);
        assertEquals(Boolean.FALSE, checkIn(early).getPermissionOutcomesAccepted());
        assertTrue(checkIn(req).getCommands().isEmpty());
        req.setResults(null);
        assertTrue(status().isInSync());
        assertEquals(1, summary().getDeferred());
        AgentCommandDAO dao = DB.get(AgentCommandDAO.class);
        com.hmdm.persistence.domain.AgentCommand before = dao.findLatestOfType(a, "config.apply");
        DB.sql("UPDATE agentCommand SET completedAt=1 WHERE id=" + Integer.parseInt(ack.getCommandId().split("-", 2)[0]));
        assertTrue(checkIn(req).getCommands().isEmpty());

        ObjectNode unknown = installed.deepCopy();
        ((ObjectNode) unknown.get("outcomes")).put("kiosk", "unsupported");
        ObjectNode invalid = installed.deepCopy();
        ((ObjectNode) invalid.get("outcomes")).put(KEY, "failed: not a reading");
        AgentCheckInRequest omitted = request(a);
        omitted.setPermissionOutcomes(installed);
        assertTrue(checkIn(omitted).getCommands().isEmpty());
        assertEquals(waiting.toString(), status().getLastCommand().getDetail());
        for (ObjectNode bad : List.of(unknown, invalid, installed.deepCopy().put("revision", "other"),
                installed.deepCopy().put("commandId", "0"), JSON.createObjectNode(),
                installed.deepCopy().put("extra", "x".repeat(AgentResource.MAX_RESULT_DETAIL_CHARS)))) {
            req.setPermissionOutcomes(bad);
            assertTrue(checkIn(req).getCommands().isEmpty());
            assertEquals(waiting.toString(), status().getLastCommand().getDetail());
        }
        req.setPermissionOutcomes(installed);
        assertEquals(Boolean.TRUE, checkIn(req).getPermissionOutcomesAccepted());
        assertTrue(checkIn(req).getCommands().isEmpty()); // the previous response could have been lost
        ObjectNode current = waiting.deepCopy();
        ((ObjectNode) current.get("outcomes")).put(KEY, "applied");
        assertEquals(current, JSON.readTree(status().getLastCommand().getDetail()));
        assertEquals(0, summary().getDeferred());
        assertEquals(1, summary().getInSync());
        assertEquals(waiting.toString(), dao.findLatestOfType(a, "config.apply").getDetail());
        assertFalse(dao.updatePermissionReport(a, before, revision, waiting.toString())); // stale concurrent writer
        assertFalse(dao.updatePermissionReport(b, dao.findLatestOfType(a, "config.apply"), revision, waiting.toString()));

        // A reapply by the next agent can have the same revision. An earlier command's result cannot update it.
        req.setPermissionOutcomes(null);
        req.getState().setAgentVersion("1.2.4");
        AgentCommand next = checkIn(req).getCommands().get(0);
        ack.setCommandId(next.getCommandId());
        req.setResults(List.of(ack));
        req.setPermissionOutcomes(installed);
        assertTrue(checkIn(req).getCommands().isEmpty());
        assertEquals(1, summary().getDeferred());
        installed.put("commandId", next.getCommandId());
        assertEquals(Boolean.TRUE, checkIn(req).getPermissionOutcomesAccepted());
        assertEquals(0, summary().getDeferred());
    }

    private AgentCheckInRequest missing(String number, boolean mixed) throws Exception {
        AgentCheckInRequest req = apply(number, "1.2.3");
        AgentCommandResult ack = req.getResults().get(0);
        ObjectNode report = JSON.createObjectNode().put("revision", document(number).getRevision());
        report.putObject("outcomes").put(KEY, "failed: app not installed")
                .put("kiosk", mixed ? "failed: lost owner" : "applied");
        ack.setStatus("failed");
        ack.setDetail(report.toString());
        assertTrue(checkIn(req).getCommands().isEmpty());
        DB.sql("UPDATE agentCommand SET completedAt=1 WHERE id=" + Integer.parseInt(ack.getCommandId().split("-", 2)[0]));
        req.setResults(null);
        return req;
    }

    @Test public void oldAgentPausesOnlyForMissingAppsAndResumesForTheExactInstall() throws Exception {
        AgentCheckInRequest req = missing(a, false);
        assertEquals(Boolean.TRUE, status().getAwaitingAppInstall());
        assertFalse(status().isInSync());
        assertEquals("failed", status().getLastCommand().getStatus());
        assertTrue(checkIn(request(a)).getCommands().isEmpty()); // a check-in without state keeps the pause
        assertTrue(checkIn(req).getCommands().isEmpty());
        assertEquals(1, checkIn(missing(b, true)).getCommands().size());

        long now = System.currentTimeMillis();
        DB.sql("INSERT INTO agentCommand(deviceNumber,type,payload,status,createdAt,completedAt) VALUES "
                + "('" + a + "','app.install','{\"packageName\":\"other\"}','done',1," + now + "),"
                + "('" + b + "','app.install','{\"packageName\":\"" + PKG + "\"}','done',1," + now + ")");
        assertTrue(checkIn(req).getCommands().isEmpty());
        DB.sql("INSERT INTO agentCommand(deviceNumber,type,payload,status,createdAt,completedAt) VALUES "
                + "('" + a + "','app.install','{\"packageName\":\"" + PKG + "\"}','done',1," + now + ")");
        assertEquals("config.apply", checkIn(req).getCommands().get(0).getType());
        assertNull(status().getAwaitingAppInstall());
    }

    @Test public void aLegacyAgentCanFinishTheDocumentLocallyAfterInstallation() throws Exception {
        AgentCheckInRequest req = missing(a, false);
        DB.sql("UPDATE device_state SET configAgentVersion='older' WHERE deviceNumber='" + a + "'");
        assertTrue(checkIn(req).getCommands().isEmpty());
        assertEquals(Boolean.TRUE, status().getAwaitingAppInstall());
        req.getState().setAppliedConfigRevision(document(a).getRevision());
        assertTrue(checkIn(req).getCommands().isEmpty());
        assertTrue(status().isInSync());
        assertNull(status().getLastCommand());
        assertNull(status().getAwaitingAppInstall());
        AgentCommandDAO dao = DB.get(AgentCommandDAO.class);
        assertEquals("1.2.3", dao.getState(a).getConfigAgentVersion());
        assertEquals("failed", dao.findLatestOfType(a, "config.apply").getStatus());
    }

    @Test public void aMixedFailureStaysVisibleUntilTheWholeDocumentIsApplied() throws Exception {
        AgentCheckInRequest req = apply(a, "1.2.3");
        AgentCommandResult ack = req.getResults().get(0);
        String revision = document(a).getRevision();
        ObjectNode report = JSON.createObjectNode().put("revision", revision);
        report.putObject("outcomes").put(KEY, "deferred: app not installed").put("kiosk", "failed: lost owner");
        ack.setStatus("failed");
        ack.setDetail(report.toString());
        assertTrue(checkIn(req).getCommands().isEmpty());
        assertFalse(status().isInSync());
        assertNull(status().getAwaitingAppInstall());
        assertEquals(report.toString(), status().getLastCommand().getDetail());
        req.setResults(null);
        req.getState().setAppliedConfigRevision(revision);
        assertTrue(checkIn(req).getCommands().isEmpty());
        assertTrue(status().isInSync());
        assertNull(status().getLastCommand());
        assertEquals(0, summary().getDeferred());
        assertEquals(report.toString(), DB.get(AgentCommandDAO.class).findLatestOfType(a, "config.apply").getDetail());
    }

    @Test public void oldAgentPauseEndsOnPackageEventOrAgentUpgrade() throws Exception {
        AgentCheckInRequest req = missing(a, false);
        DB.sql("INSERT INTO device_event(deviceNumber,type,ts,detail) VALUES ('" + a + "','appInstalled',"
                + System.currentTimeMillis() + ",'" + PKG + "')");
        assertEquals(1, checkIn(req).getCommands().size());
        AgentCheckInRequest other = missing(b, false);
        other.getState().setAgentVersion("1.2.4");
        assertEquals(1, checkIn(other).getCommands().size());
    }

    @Test public void protocolUpgradeWithoutAVersionNameChangeCanDeferTheLegacyFailure() throws Exception {
        AgentCheckInRequest req = missing(a, false);
        req.setProtocolVersion("1.20");
        assertTrue(checkIn(req).getCommands().isEmpty());
        req.setProtocolVersion("1.21");
        AgentCommand next = checkIn(req).getCommands().get(0);
        String revision = document(a).getRevision();
        ObjectNode report = JSON.createObjectNode().put("revision", revision);
        report.putObject("outcomes").put(KEY, "deferred: app not installed");
        AgentCommandResult ack = new AgentCommandResult();
        ack.setCommandId(next.getCommandId());
        ack.setStatus("done");
        ack.setDetail(report.toString());
        req.setResults(List.of(ack));
        req.getState().setAppliedConfigRevision(revision);
        assertTrue(checkIn(req).getCommands().isEmpty());
        req.setResults(null);
        DB.sql("UPDATE agentCommand SET completedAt=1 WHERE id=" + Integer.parseInt(ack.getCommandId().split("-", 2)[0]));
        assertTrue(checkIn(req).getCommands().isEmpty());
        assertTrue(status().isInSync());
        assertNull(status().getAwaitingAppInstall());
        assertEquals(1, summary().getDeferred());
    }

    @Test public void manualRetryAndNewPolicyBypassLegacyPause() throws Exception {
        AgentCheckInRequest req = missing(a, false);
        assertEquals(ConfigReconciler.Retry.QUEUED, reconciler.retryNow(
                DB.get(DeviceDAO.class).getAccessibleDeviceByNumber(a), System.currentTimeMillis()));
        assertEquals(1, checkIn(req).getCommands().size());
        AgentCheckInRequest other = missing(b, false);
        DB.sql("UPDATE configurationAppPermissions SET state='deny' WHERE configurationId=" + config);
        assertEquals(1, checkIn(other).getCommands().size());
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
        assertEquals(2, summary().getInSync());
        DevicePermissionPolicy reset = view(api.update(a, edit(mic, CAMERA, "inherit")));
        assertEquals("deny", reset.apps.get(0).effective.get(CAMERA));
        view(api.update(a, edit(reset, MIC, "inherit")));
        assertEquals(second.getRevision(), document(a).getRevision());
        sync(a, second);
        assertEquals(List.of(a, a, a), wakes);
        assertEquals(1, DB.scalar("SELECT count(*) FROM configurationAppPermissions WHERE configurationId=" + config));
    }

    @Test public void oneBatchAcrossAppsProducesOneRevisionAndOneWake() throws Exception {
        String pkg = "org.example.recorder";
        int other = DB.scalar("INSERT INTO applications(pkg,name,customerId) VALUES ('" + pkg + "','Recorder',"
                + customer + ") RETURNING id");
        int v = DB.scalar("INSERT INTO applicationVersions(applicationId,version,requestedPermissions) VALUES ("
                + other + ",'1','" + MIC + "') RETURNING id");
        DB.sql("INSERT INTO configurationApplications(configurationId,applicationId,applicationVersionId,action,remove,"
                + "showIcon) VALUES (" + config + "," + other + "," + v + ",1,false,true)");
        ObjectNode recorder = change(MIC, "deny").put("applicationId", other).put("packageName", pkg);
        String shared = document(b).getRevision();
        String request = batch(read(), change(CAMERA, "grant"), change(MIC, "grant"), location("deny"), recorder);
        DevicePermissionPolicy saved = view(api.update(a, request));
        assertTrue(saved.changed);
        assertEquals(saved.version, read().version);
        assertEquals(DevicePermissionService.STALE, api.update(a, request).getMessage());
        assertEquals(List.of(a), wakes);
        DesiredConfig result = document(a);
        assertEquals(2, result.getAppPermissions().size());
        result.getAppPermissions().forEach(row -> assertEquals(PKG.equals(row.getPackageName())
                ? Map.of(CAMERA, "grant", MIC, "grant", COARSE, "deny", FINE, "deny", BG, "deny")
                : Map.of(MIC, "deny"), row.getPermissions()));
        assertEquals(shared, document(b).getRevision());
        sync(a, result);

        DevicePermissionPolicy reset = view(api.update(a, batch(saved, change(MIC, "inherit"), location("inherit"),
                recorder.put("state", "inherit"))));
        assertTrue(reset.changed);
        assertEquals(shared, document(a).getRevision());
        assertFalse(view(api.update(a, batch(reset, change(CAMERA, "inherit"), change(MIC, "inherit")))).changed);
        assertTrue(read().apps.stream().allMatch(row -> row.overrides.isEmpty()));
        assertEquals(List.of(a, a), wakes);
    }

    @Test public void invalidBatchNeverSavesAnEarlierEdit() {
        DevicePermissionPolicy v = read();
        ObjectNode first = change(CAMERA, "deny");
        for (String request : List.of(batch(v), batch(v, first, first), batch(v, first, change(MIC, "default")),
                batch(v, first, change(MIC, "grant").put("version", v.version)),
                batch(v, first, change(MIC, "grant").put("applicationId", String.valueOf(app))),
                batch(v, first, change(MIC, "grant").put("packageName", "another.app")),
                batch(v, first, location("inherit"), location("deny")), batch(v, first, change(COARSE, "deny")),
                batch(v, first, change(MIC, "grant").put("other", true)),
                target(v).set("changes", JSON.createArrayNode().add(first)).toString(),
                batch(v, first).replace("\"state\":", "\"state\":\"grant\",\"state\":"))) {
            assertEquals(DevicePermissionService.INVALID, api.update(a, request).getMessage());
        }
        ObjectNode oversized = JSON.createObjectNode().put("version", v.version);
        ArrayNode entries = oversized.putArray("changes");
        for (int i = 0; i < 257; i++) entries.add(change("android.permission.NAME_" + i, "inherit"));
        assertEquals(DevicePermissionService.INVALID, api.update(a, oversized.toString()).getMessage());
        entries.remove(256);
        assertFalse(view(api.update(a, oversized.toString())).changed);
        assertEquals(v.version, read().version);
        assertTrue(wakes.isEmpty());
    }

    @Test public void perAppLimitCountsTheFinalSetIncludingLocation() throws Exception {
        int limit = ConfigurationResource.MAX_RULES_PER_APP;
        DB.sql("INSERT INTO deviceAppPermissions(deviceId,applicationId,packageName,permission,state) SELECT id,"
                + app + ",'" + PKG + "','android.permission.NAME_' || n,'deny' FROM devices, generate_series(1,"
                + (limit - 2) + ") AS n WHERE number='" + a + "'");
        DevicePermissionPolicy v = read();
        assertEquals(DevicePermissionService.INVALID, api.update(a, batch(v, location("deny"))).getMessage());
        assertEquals(limit, view(api.update(a, batch(v, location("deny"), change("android.permission.NAME_1", "inherit"))))
                .apps.get(0).overrides.size());
        assertEquals(limit - 3, view(api.update(a, batch(read(), location("inherit")))).apps.get(0).overrides.size());
    }

    @Test public void androidCanAddApproximateLocationOnlyForTheAssignedVersion() throws Exception {
        ObjectNode scan = (ObjectNode) JSON.readTree(new File("../proto/vectors/apps-permissions.json"));
        DB.sql("UPDATE applicationVersions SET requestedPermissions='" + FINE + "," + FINE + "',versionCode=1 WHERE id=" + version,
                "INSERT INTO agentCommand(deviceNumber,type,payload,status,createdAt,detail) VALUES ('" + a
                        + "','apps.permissions','{}','done',0,'" + scan + "')");
        DevicePermissionPolicy old = read();
        assertEquals(Set.of(FINE), old.apps.get(0).requestedPermissions);
        assertTrue(old.apps.get(0).locationGrantNeedsScan);
        assertEquals(DevicePermissionService.INVALID,
                api.update(a, batch(old, location("foreground").put("precise", true))).getMessage());
        assertEquals(DevicePermissionService.INVALID, api.update(a, batch(old, location("foreground"))).getMessage());
        DB.sql("UPDATE applicationVersions SET versionCode=2 WHERE id=" + version);
        DevicePermissionPolicy matched = read();
        assertEquals(Integer.valueOf(2), matched.apps.get(0).assignedVersionCode);
        assertEquals(Set.of(FINE, COARSE), matched.apps.get(0).requestedPermissions);
        assertFalse(matched.apps.get(0).locationGrantNeedsScan);
        ((ObjectNode) scan.at("/apps/0/permissions/1")).put("granted", false).put("policy", "deny").remove("implicit");
        DB.sql("UPDATE agentCommand SET detail='" + scan + "' WHERE deviceNumber='" + a + "'");
        assertEquals("Grant readings alone must not invalidate the draft", matched.version, read().version);
        DevicePermissionPolicy unscanned = view(api.read(b));
        assertEquals(Set.of(FINE), unscanned.apps.get(0).requestedPermissions);
        assertTrue(unscanned.apps.get(0).locationGrantNeedsScan);
        DevicePermissionPolicy blocked = view(api.update(b, batch(unscanned, location("deny"))));
        assertTrue(view(api.update(b, batch(blocked, location("inherit")))).apps.get(0).overrides.isEmpty());
        assertEquals(DevicePermissionService.STALE, api.update(a, batch(old, location("deny"))).getMessage());
        assertEquals(DevicePermissionService.INVALID, api.update(a, batch(matched, location("always"))).getMessage());
        DevicePermissionPolicy approximate = view(api.update(a, batch(matched, location("foreground"))));
        assertEquals(Map.of(COARSE, "grant", FINE, "deny", BG, "deny"), approximate.apps.get(0).overrides);
        assertEquals(Map.of(COARSE, "grant", FINE, "grant", BG, "deny"),
                view(api.update(a, batch(approximate, location("foreground").put("precise", true)))).apps.get(0).overrides);
        ((ObjectNode) scan.at("/apps/0/permissions/2")).put("implicit", true);
        DB.sql("UPDATE agentCommand SET detail='" + scan + "' WHERE deviceNumber='" + a + "'");
        assertEquals(Set.of(FINE, COARSE, BG), read().apps.get(0).requestedPermissions);
        DB.sql("UPDATE applicationVersions SET requestedPermissions='" + COARSE + "' WHERE id=" + version);
        assertFalse(read().apps.get(0).requestedPermissions.contains(FINE));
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
            String request = batch(read(), change(CAMERA, "deny"), location("deny"));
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
