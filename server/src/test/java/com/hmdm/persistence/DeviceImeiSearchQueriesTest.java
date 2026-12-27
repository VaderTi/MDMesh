/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */
package com.hmdm.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.name.Names;
import com.hmdm.guice.module.PersistenceModule;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceListSortBy;
import com.hmdm.persistence.domain.DeviceSearchRequest;
import com.hmdm.persistence.domain.DeviceState;
import com.hmdm.persistence.mapper.AgentCommandMapper;
import com.hmdm.persistence.mapper.DeviceMapper;
import com.hmdm.persistence.mapper.DeviceStateMapper;
import com.hmdm.rest.json.DeviceLookupItem;
import com.hmdm.rest.resource.support.AndroidUserApps;
import com.hmdm.rest.resource.support.AndroidUsers;
import com.hmdm.security.Actor;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.servlet.ServletContext;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Real PostgreSQL and production MyBatis mapper: IMEIs reported by current agents (device_state.reportedImeis,
 * including what the update that added it fills from stored telemetry), legacy fields, ranking, pagination/count
 * agreement, and customer/group access boundaries; kiosk mode as either agent reports it. Uses an isolated schema.
 * Requires MDMESH_TEST_PG_URL; set MDMESH_TEST_PG_REQUIRED=true to forbid skipped runs. */
public class DeviceImeiSearchQueriesTest {

    private static final String URL = System.getenv("MDMESH_TEST_PG_URL");
    private static final String USER = System.getenv("MDMESH_TEST_PG_USER");
    private static final String PASSWORD = System.getenv("MDMESH_TEST_PG_PASSWORD");

    private static final String CHANGESET = "26.11.23-deviceState-reportedImeis";
    private static final String TELEMETRY_AT_CHANGESET = "26.12.08-deviceState-telemetryAt";

    private static String schema;
    private static Injector injector;
    /** Set up by {@link #reportedBeforeTheUpgrade}. */
    private static int upgradeCustomer, offline, messy, silent;
    private static int[] unreadableIds;

    @BeforeClass
    public static void setUpClass() throws Exception {
        boolean configured = URL != null && !URL.isEmpty();
        if (!configured && "true".equals(System.getenv("MDMESH_TEST_PG_REQUIRED"))) {
            fail("MDMESH_TEST_PG_REQUIRED is set but MDMESH_TEST_PG_URL is not: CI must run this test, not skip it");
        }
        Assume.assumeTrue("set MDMESH_TEST_PG_URL to run against PostgreSQL", configured);
        schema = "imei_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        sql("CREATE SCHEMA " + schema);
        String url = URL + (URL.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        migrate(url);
        reportedBeforeTheUpgrade(url);
        Map<String, String> jdbc = new HashMap<>();
        jdbc.put("JDBC.driver", "org.postgresql.Driver");
        jdbc.put("JDBC.url", url);
        jdbc.put("JDBC.username", user());
        jdbc.put("JDBC.password", password());
        injector = Guice.createInjector(new PersistenceModule(servletContext(jdbc)), new AbstractModule() {
            @Override
            protected void configure() {
                Properties props = new Properties();
                props.setProperty("files.directory", "/nonexistent-mdmesh-test-files");
                props.setProperty("role.orgadmin.id", "2");
                props.setProperty("launcher.package", "com.hmdm.launcher");
                props.setProperty("device.fast.search.chars", "5");
                props.setProperty("aapt.command", "aapt");
                props.setProperty("apk.trusted.url", "");
                props.setProperty("base.url", "https://mdm.example.test");
                props.setProperty("hash.secret", "test-hash-secret");
                Names.bindProperties(binder(), props);
            }
        });
    }

    private static void migrate(String url) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user(), password())) {
            Database db = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
            new Liquibase("liquibase/db.changelog.xml", new ClassLoaderResourceAccessor(), db).update("common,private");
        }
    }

    /**
     * Devices whose agents reported before the update that added device_state.reportedImeis (and telemetryAt), and
     * have not checked in since: the schema goes back to before those changesets (their rollbacks), they are stored
     * as such a server stored them (telemetry only), and the changesets run again.
     */
    private static void reportedBeforeTheUpgrade(String url) throws Exception {
        sql("ALTER TABLE " + schema + ".device_state DROP COLUMN reportedImeis, DROP COLUMN telemetryAt",
                "DELETE FROM " + schema + ".databasechangelog WHERE id IN ('" + CHANGESET + "', '"
                        + TELEMETRY_AT_CHANGESET + "')");
        upgradeCustomer = customer();
        offline = device(upgradeCustomer, "offline-" + upgradeCustomer, null, null);
        stateBeforeUpgrade(offline, "{\"identity\":{\"imei\":[\"868681234567890\",\"868689876543210\"]},"
                + "\"dynamic\":{\"wifi\":{\"ssid\":\"lobby\"}}}");
        messy = device(upgradeCustomer, "messy-" + upgradeCustomer, null, null);
        stateBeforeUpgrade(messy, "{\"identity\":{\"imei\":[\"868680000000001\",42,null,\"\",\"with space\","
                + "\"123456789012345678901234567890123\",\"2\",\"3\",\"4\",\"5\"]}}");
        silent = device(upgradeCustomer, "silent-" + upgradeCustomer, null, null);
        stateBeforeUpgrade(silent, null); // checked in, but never reported telemetry
        String[] unreadable = {
                "{\"identity\":{\"imei\":[\"868681234567890\"]},\"model\":\"\\u0000\"}",
                "{\"identity\":{\"imei\":[\"86868\\u0000\"]}}",
                "{\"identity\":{\"imei\":[\"868681234567890\"]},\"\\u0000\":true}",
                "{\"identity\":{\"imei\":[\"868681234567890\"]},\"model\":\"\\ud800\"}",
                "{\"identity\":{\"imei\":[\"868681234567890\"]},\"value\":1e1000000}",
                "{\"identity\":{\"imei\":[\"868681234567890\"]},\"deep\":" + repeat("[", 100000) + repeat("]", 100000) + "}",
                "{\"identity\":{\"imei\":", "\"imei\"", "[\"imei\"]",
                "{\"identity\":{\"imei\":\"868681234567890\"}}", "{\"identity\":{\"imei\":[]}}"
        };
        unreadableIds = new int[unreadable.length];
        for (int i = 0; i < unreadable.length; i++) {
            unreadableIds[i] = device(upgradeCustomer, "unreadable-" + i + "-" + upgradeCustomer, null, null);
            stateBeforeUpgrade(unreadableIds[i], unreadable[i]);
        }
        migrate(url);
    }

    private static String repeat(String s, int n) {
        return new String(new char[n]).replace("\0", s);
    }

    /** The device's last check-in before the upgrade: a different, non-zero time per device. */
    private static long checkedInBeforeTheUpgrade(int deviceId) {
        return 5_000L + deviceId;
    }

    private static void stateBeforeUpgrade(int deviceId, String telemetry) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, user(), password()); PreparedStatement s = c.prepareStatement(
                "INSERT INTO " + schema + ".device_state (deviceNumber, updatedAt, telemetry) "
                        + "SELECT number, ?, ? FROM " + schema + ".devices WHERE id = ?")) {
            s.setLong(1, checkedInBeforeTheUpgrade(deviceId));
            s.setString(2, telemetry);
            s.setInt(3, deviceId);
            assertEquals(1, s.executeUpdate());
        }
    }

    private static List<String> storedImeis(int deviceId) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, user(), password()); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT reportedImeis FROM " + schema + ".device_state ds JOIN " + schema
                     + ".devices d ON d.number = ds.deviceNumber WHERE d.id = " + deviceId)) {
            assertTrue(r.next());
            java.sql.Array imeis = r.getArray(1);
            return imeis == null ? null : Arrays.asList((String[]) imeis.getArray());
        }
    }

    private static ServletContext servletContext(Map<String, String> params) {
        return (ServletContext) Proxy.newProxyInstance(ServletContext.class.getClassLoader(),
                new Class<?>[]{ServletContext.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getInitParameterNames": return Collections.enumeration(params.keySet());
                        case "getInitParameter": return params.get((String) args[0]);
                        default: throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    @AfterClass
    public static void tearDownClass() throws Exception {
        if (schema != null) sql("DROP SCHEMA " + schema + " CASCADE");
    }

    private static String user() {
        return USER == null ? "postgres" : USER;
    }

    private static String password() {
        return PASSWORD == null ? "" : PASSWORD;
    }

    private static void sql(String... statements) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, user(), password()); Statement s = c.createStatement()) {
            for (String st : statements) s.execute(st);
        }
    }

    private static long scalar(String query) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, user(), password()); Statement s = c.createStatement();
             ResultSet r = s.executeQuery(query)) {
            r.next();
            return r.getLong(1);
        }
    }

    private static int customer() throws Exception {
        String name = "c" + UUID.randomUUID().toString().substring(0, 8);
        return (int) scalar("INSERT INTO " + schema + ".customers (name, filesDir, prefix) VALUES ('" + name + "', '"
                + name + "', '" + name + "') RETURNING id");
    }

    private static int user(int customerId, boolean allDevices) throws Exception {
        String login = "u" + UUID.randomUUID().toString().substring(0, 8);
        return (int) scalar("INSERT INTO " + schema + ".users (login,email,name,password,customerId,userRoleId,allDevicesAvailable) VALUES ('"
                + login + "','" + login + "@example.test','test','x'," + customerId + ",2," + allDevices + ") RETURNING id");
    }

    /** A device; {@code reported}: the IMEIs its agent reported, as the check-in stores them. */
    private static int device(int customerId, String number, String manual, String legacy, String... reported)
            throws Exception {
        int config = (int) scalar("INSERT INTO " + schema + ".configurations (name,customerId) VALUES ('config-" + number + "'," + customerId + ") RETURNING id");
        int id = (int) scalar("INSERT INTO " + schema + ".devices (number,customerId,configurationId,imei,info) VALUES ('" + number
                + "'," + customerId + "," + config + "," + (manual == null ? "NULL" : "'" + manual + "'") + ","
                + (legacy == null ? "NULL" : "'{\"imei\":\"" + legacy + "\"}'") + ") RETURNING id");
        if (legacy != null) sql("UPDATE " + schema + ".devices SET infojson = info::json WHERE id = " + id);
        if (reported.length > 0) {
            try (Connection c = DriverManager.getConnection(URL, user(), password()); PreparedStatement s = c.prepareStatement(
                    "INSERT INTO " + schema + ".device_state (deviceNumber,updatedAt,reportedImeis) VALUES (?,0,?)")) {
                s.setString(1, number);
                s.setArray(2, c.createArrayOf("text", reported));
                s.executeUpdate();
            }
        }
        return id;
    }

    /** The device as the device list returns it. */
    private static Device listed(int customer, int id) throws Exception {
        for (Device d : injector.getInstance(DeviceMapper.class).getAllDevices(request(customer, user(customer, true), null))) {
            if (d.getId() == id) return d;
        }
        throw new AssertionError("device " + id + " is not listed");
    }

    private static DeviceSearchRequest request(int customer, int user, String query) {
        DeviceSearchRequest r = new DeviceSearchRequest();
        r.setCustomerId(customer); r.setUserId(user); r.setValue(query);
        return r;
    }

    private static void matches(DeviceSearchRequest r, int... expected) {
        DeviceMapper mapper = injector.getInstance(DeviceMapper.class);
        List<Integer> actual = new ArrayList<>();
        for (Device d : mapper.getAllDevices(r)) actual.add(d.getId());
        Collections.sort(actual);
        List<Integer> wanted = new ArrayList<>();
        for (int id : expected) wanted.add(id);
        Collections.sort(wanted);
        assertEquals(wanted, actual);
        assertEquals((long) expected.length, (long) mapper.countAllDevices(r));
    }

    @Test
    public void fullAndPartialImeisMatchEitherSimWithoutDuplicatingTheDevice() throws Exception {
        int c = customer(), u = user(c, true);
        int d = device(c, "dual-" + c, null, null, "359881234567890", "359889876543210");
        device(c, "none-" + c, null, null);
        matches(request(c,u,"359881234567890"), d);
        matches(request(c,u,"359889876543210"), d);
        matches(request(c,u,"35988"), d);
        matches(request(c,u,"765432"), d);
        matches(request(c,u,"000000000000000"));
    }

    @Test
    public void onlyOneAndroidUserOperationCanBeOpenOnTheDevice() throws Exception {
        int c = customer();
        String number = "android-commands-" + c;
        device(c, number, null, null);
        String table = schema + ".agentCommand";
        String insert = "INSERT INTO " + table + " (deviceNumber,type,status,createdAt) VALUES ('" + number + "',";
        AgentCommandMapper commands = injector.getInstance(AgentCommandMapper.class);
        AgentCommand command = new AgentCommand();
        command.setDeviceNumber(number);
        command.setType("users.create");
        command.setPayload("{\"name\":\"Work\"}");
        command.setRequiresCapability("device.androidUsers");
        command.setAndroidUserApproved(true);
        command.setCreatedAt(1L);
        command.setStatus("pending");
        command.recordActor(Actor.current());
        commands.insert(command);
        assertTrue(commands.listPending(number).get(0).isAndroidUserApproved());
        for (String phase : new String[]{"pending", "delivered"}) {
            sql("UPDATE " + table + " SET status = '" + phase + "' WHERE deviceNumber = '" + number + "'");
            try {
                sql(insert + "'users.remove','pending',2)");
                fail("must serialize user operations");
            } catch (java.sql.SQLException expected) {
                assertTrue(AgentCommandDAO.androidUserCommandBusy(new RuntimeException(expected)));
            }
        }
        sql("UPDATE " + table + " SET status = 'done' WHERE deviceNumber = '" + number + "'",
                insert + "'users.remove','pending',3)");
    }

    @Test
    public void userPermissionsAreBoundToOneDeliveredCommandAndOneInstallation() throws Exception {
        int c = customer();
        String number = "permissions-" + c;
        int id = device(c, number, null, null);
        AgentCommandDAO dao = injector.getInstance(AgentCommandDAO.class);
        ObjectMapper json = new ObjectMapper();
        JsonNode vector = json.readTree(new java.io.File("../proto/vectors/user-app-permissions.json"));
        String pkg = vector.path("scan").get("packageName").textValue();
        ObjectNode item = (ObjectNode) vector.path("scan").deepCopy();
        item.remove("serialNumber");
        item.remove("packageName");
        item.put("pkg", pkg).put("label", "Notes");
        ObjectNode inventory = json.createObjectNode().put("serialNumber", 12).put("collectedAt", 10);
        inventory.putArray("apps").add(item);
        DeviceState row = new DeviceState();
        row.setDeviceNumber(number);
        row.setUpdatedAt(10L);
        row.setAndroidUsersAt(10L);
        row.setAndroidUsersComplete(true);
        row.setAndroidUsers("{\"users\":[{\"serialNumber\":0},{\"serialNumber\":12}]}");
        row.setAndroidUserAppReports(json.createArrayNode().add(inventory).toString());
        dao.upsertState(row);
        AgentCommand cmd = new AgentCommand();
        cmd.setType("users.apps.permissions.set");
        cmd.setRequiresCapability("device.androidUserAppPermissions");
        cmd.setAndroidUserApproved(true);
        cmd.setDeviceNumber(number);
        cmd.setStatus("pending");
        cmd.setPayload(vector.path("set").toString());
        cmd.setCreatedAt(10L);
        assertTrue(dao.insertAppChange(cmd));
        String detail = vector.path("report").toString();
        dao.markResultWithTime(number, cmd.getId(), "done", detail, 11L);
        assertNull(dao.userPermissions(id, 12, pkg));
        dao.claimCheckedForDelivery(cmd, 12L, cmd.getPayload());
        dao.markResultWithTime(number, cmd.getId(), "done", detail, 13L);
        assertNull(dao.userPermissions(id, 0, pkg));
        assertNull(dao.listHistory(number, 0L, 10).get(0).getDetail());
        JsonNode saved = json.readTree(dao.userPermissions(id, 12, pkg));
        assertEquals(cmd.getId().intValue(), saved.get("commandId").intValue());
        assertEquals(12L, saved.get("reportedAt").longValue());
        assertEquals(vector.path("report").path("permissions"), saved.path("permissions"));
        item.put("firstInstallTime", 1750000000099L);
        inventory.put("collectedAt", 14);
        row.setAndroidUserAppReports(json.createArrayNode().add(inventory).toString());
        dao.upsertState(row);
        dao.markResultWithTime(number, cmd.getId(), "done", detail, 15L);
        assertNull(dao.userPermissions(id, 12, pkg));
    }

    @Test
    public void userAppsPersistByEnrollmentAndSerialUntilReplacedOrTheUserLeaves() throws Exception {
        int c = customer();
        String number = "apps-" + c;
        int id = device(c, number, null, null);
        int other = device(c, "other-" + c, null, null);
        AgentCommandDAO dao = injector.getInstance(AgentCommandDAO.class);
        ObjectMapper json = new ObjectMapper();
        ObjectNode vector = (ObjectNode) json.readTree(new java.io.File("../proto/vectors/android-user-apps.json"));
        DeviceState row = new DeviceState();
        row.setDeviceNumber(number);
        row.setUpdatedAt(vector.get("androidUsers").get("collectedAt").longValue());
        row.setAndroidUsersAt(row.getUpdatedAt());
        row.setAndroidUsersComplete(true);
        row.setAndroidUsers(AndroidUsers.snapshot(vector).toString());
        row.setAndroidUserAppReports(AndroidUserApps.reports(vector, row.getUpdatedAt()));
        dao.upsertState(row);
        JsonNode counts = json.readTree(dao.userAppCounts(id));
        assertEquals(2, counts.get("0").get("appCount").intValue());
        assertEquals(0, counts.get("12").get("appCount").intValue());
        assertNull(dao.userApps(other, 0));
        assertNull(dao.userApps(id, 13));
        JsonNode owner = json.readTree(dao.userApps(id, 0));
        assertEquals(0, owner.get("serialNumber").intValue());
        assertEquals(12, json.readTree(dao.userApps(id, 12)).get("serialNumber").intValue());
        ObjectNode scan = (ObjectNode) vector.path("androidUsers").path("users").get(0).get("appInventory");
        assertEquals(scan.get("apps"), owner.get("apps"));
        assertEquals(scan.get("collectedAt"), counts.get("0").get("appsCollectedAt"));

        row.setAndroidUserAppReports(null);
        dao.upsertState(row);
        checkIn(number, row.getUpdatedAt() + 1, "{}");
        assertEquals(owner, json.readTree(dao.userApps(id, 0)));
        long time = owner.get("collectedAt").longValue();
        scan.putArray("apps");
        scan.put("collectedAt", time - 1);
        row.setAndroidUserAppReports(AndroidUserApps.reports(vector, row.getUpdatedAt()));
        dao.upsertState(row);
        assertEquals(owner, json.readTree(dao.userApps(id, 0)));
        scan.put("collectedAt", time + 60000);
        row.setAndroidUserAppReports(AndroidUserApps.reports(vector, row.getUpdatedAt()));
        dao.upsertState(row);
        assertEquals(time + 60000, json.readTree(dao.userApps(id, 0)).get("collectedAt").longValue());
        scan.put("collectedAt", time + 1);
        row.setAndroidUserAppReports(AndroidUserApps.reports(vector, row.getUpdatedAt()));
        dao.upsertState(row);
        assertEquals(time + 1, json.readTree(dao.userApps(id, 0)).get("collectedAt").longValue());
        assertEquals(0, json.readTree(dao.userApps(id, 0)).get("apps").size());

        row.setAndroidUsers("{\"users\":[{\"serialNumber\":0}]}");
        row.setAndroidUserAppReports(null);
        dao.upsertState(row);
        assertNull(dao.userApps(id, 12));
        assertEquals(1, json.readTree(dao.userAppCounts(id)).size());
        row.setAndroidUsersAt(row.getAndroidUsersAt() - 1);
        row.setAndroidUsers(AndroidUsers.snapshot(vector).toString());
        row.setAndroidUserAppReports(AndroidUserApps.reports(vector, row.getUpdatedAt()));
        dao.upsertState(row);
        assertNull(dao.userApps(id, 12));
        assertEquals(1, json.readTree(dao.getState(number).getAndroidUsers()).get("users").size());
        sql("DELETE FROM " + schema + ".devices WHERE id = " + id);
        assertNull(dao.userApps(device(customer(), number, null, null), 0));
    }

    @Test
    public void androidUsersSearchCountsAliasesAndRetainsLastCompleteSnapshot() throws Exception {
        int c = customer(), u = user(c, true);
        String number = "android-" + c;
        int id = device(c, number, null, null);
        int unknown = device(c, "unknown-" + c, null, null);
        DeviceStateMapper states = injector.getInstance(DeviceStateMapper.class);
        DeviceState row = new DeviceState();
        row.setDeviceNumber(number);
        row.setUpdatedAt(System.currentTimeMillis());
        row.setAndroidUsersAt(row.getUpdatedAt());
        row.setAndroidUsersComplete(true);
        row.setAndroidUsers("{\"users\":[{\"serialNumber\":0},{\"serialNumber\":12,\"sessionState\":\"foreground\"}]}");
        states.upsert(row);
        assertEquals(0, states.renameAndroidUser(number, 99, "Other", 0));
        assertEquals(1, states.renameAndroidUser(number, 12, "Dispatch desk", 0));
        matches(request(c, u, "PATCH DESK"), id);
        matches(request(c, user(c, false), "Dispatch"));
        DeviceSearchRequest q = request(c, u, null);
        q.setMinAndroidUsers(2);
        q.setMaxAndroidUsers(2);
        matches(q, id);
        q.setMaxAndroidUsers(1);
        matches(q);
        assertNull(listed(c, unknown).getAndroidUserCount());
        Device result = listed(c, id);
        assertEquals(Integer.valueOf(2), result.getAndroidUserCount());
        assertEquals(Integer.valueOf(12), result.getAndroidForegroundSerial());
        assertEquals("Dispatch desk", result.getAndroidForegroundUser());
        checkIn(number, row.getUpdatedAt() + 1, "{}");
        assertEquals(Integer.valueOf(2), listed(c, id).getAndroidUserCount());
        assertNull(listed(c, id).getAndroidForegroundSerial());
        assertEquals(0, states.renameAndroidUser(number, 12, "Stale", 0));
        matches(request(c, u, "Dispatch"), id);
        states.upsert(row);
        assertEquals("Dispatch desk", listed(c, id).getAndroidForegroundUser());
        assertEquals(1, states.renameAndroidUser(number, 12, "", 0));
        matches(request(c, u, "Dispatch"));
        assertEquals(1, states.renameAndroidUser(number, 12, "Old alias", 0));
        row.setAndroidUsers("{\"users\":[{\"serialNumber\":0}]}");
        states.upsert(row);
        matches(request(c, u, "Old alias"));
        assertEquals("{}", states.findByDeviceNumber(number).getAndroidUserAliases());
    }

    /** A check-in's state, as the check-in stores it: {@code telemetry} null when it sent none or too much. */
    private static void checkIn(String number, long at, String telemetry, String... imeis) {
        DeviceState row = new DeviceState();
        row.setDeviceNumber(number);
        row.setUpdatedAt(at);
        row.setTelemetry(telemetry);
        row.setReportedImeis(imeis.length == 0 ? null : imeis);
        injector.getInstance(DeviceStateMapper.class).upsert(row);
    }

    @Test
    public void aCheckInWithoutTelemetryKeepsTheLastReportedTelemetryAndImeis() throws Exception {
        int c = customer(), u = user(c, true);
        String number = "no-telemetry-" + c;
        int d = device(c, number, null, null);
        String telemetry = "{\"identity\":{\"imei\":[\"359881234567890\"]}}";
        checkIn(number, 1000L, telemetry, "359881234567890");
        DeviceStateMapper states = injector.getInstance(DeviceStateMapper.class);
        assertEquals(Long.valueOf(1000L), states.findByDeviceNumber(number).getTelemetryAt());
        // The agent's snapshot failed: nothing new is known.
        checkIn(number, 2000L, null);
        DeviceState state = states.findByDeviceNumber(number);
        assertEquals(telemetry, state.getTelemetry().replace(" ", ""));
        assertEquals(Long.valueOf(2000L), state.getUpdatedAt());
        assertEquals("the kept telemetry is as old as it is", Long.valueOf(1000L), state.getTelemetryAt());
        assertEquals(Collections.singletonList("359881234567890"), storedImeis(d));
        matches(request(c, u, "359881234567890"), d);
        // The server dropped an oversized snapshot, but read its IMEIs first: those are the device's now.
        checkIn(number, 2500L, null, "359889876543210");
        assertEquals(Collections.singletonList("359889876543210"), storedImeis(d));
        assertEquals(Long.valueOf(1000L), states.findByDeviceNumber(number).getTelemetryAt());
        matches(request(c, u, "359889876543210"), d);
        // Telemetry that names no IMEI is a report: the device has none now.
        checkIn(number, 3000L, "{\"identity\":{}}");
        assertNull(storedImeis(d));
        assertEquals(Long.valueOf(3000L), states.findByDeviceNumber(number).getTelemetryAt());
        matches(request(c, u, "359889876543210"));
    }

    @Test
    public void aFirstCheckInWithoutTelemetryHasNoReportedTime() throws Exception {
        int c = customer();
        String number = "first-no-telemetry-" + c;
        device(c, number, null, null);
        checkIn(number, 1000L, null);
        assertNull(injector.getInstance(DeviceStateMapper.class).findByDeviceNumber(number).getTelemetryAt());
    }

    /** Back on 0.6.x without restoring the dump, the server stores telemetry and never sets telemetryAt. */
    @Test
    public void telemetryAnOlderServerStoredIsAsOldAsItsCheckIn() throws Exception {
        int c = customer();
        String number = "older-server-" + c;
        int d = device(c, number, null, null);
        stateBeforeUpgrade(d, "{\"identity\":{}}");
        checkIn(number, 9_000_000L, null);
        assertEquals(Long.valueOf(checkedInBeforeTheUpgrade(d)),
                injector.getInstance(DeviceStateMapper.class).findByDeviceNumber(number).getTelemetryAt());
    }

    @Test
    public void telemetryStoredBeforeTheUpgradeWasReportedAtTheLastCheckIn() {
        DeviceStateMapper states = injector.getInstance(DeviceStateMapper.class);
        assertEquals(Long.valueOf(checkedInBeforeTheUpgrade(offline)),
                states.findByDeviceNumber("offline-" + upgradeCustomer).getTelemetryAt());
        assertEquals(Long.valueOf(checkedInBeforeTheUpgrade(messy)),
                states.findByDeviceNumber("messy-" + upgradeCustomer).getTelemetryAt());
        assertNull("no telemetry, so no time it was reported",
                states.findByDeviceNumber("silent-" + upgradeCustomer).getTelemetryAt());
    }

    @Test
    public void aDeviceThatReportedBeforeTheUpgradeAndHasBeenOfflineSinceIsFoundByItsImeis() throws Exception {
        int u = user(upgradeCustomer, true);
        matches(request(upgradeCustomer,u,"868681234567890"), offline);
        matches(request(upgradeCustomer,u,"868689876543210"), offline);
        matches(request(upgradeCustomer,u,"876543"), offline);
        assertEquals(Arrays.asList("868681234567890", "868689876543210"), storedImeis(offline));
        // The rules the check-in applies (AgentCheckInLimitsTest): the first four strings of 1-32 printable characters.
        assertEquals(Arrays.asList("868680000000001", "2", "3", "4"), storedImeis(messy));
    }

    @Test
    public void telemetryTheUpgradeCannotReadLeavesThoseDevicesWithoutImeisButSearchable() throws Exception {
        int u = user(upgradeCustomer, true);
        for (int id : unreadableIds) assertNull(storedImeis(id));
        matches(request(upgradeCustomer,u,"86868"), offline, messy);
        matches(request(upgradeCustomer,u,"unreadable-"), unreadableIds);
    }

    @Test
    public void aReportedImeiMatchRanksLikeAnImeiSetByTheAdministrator() throws Exception {
        int c = customer(), u = user(c, true);
        // A description holding the digits is a weaker match (2) than an IMEI (8), whichever agent reported it.
        int described = device(c, "a-described-" + c, null, null);
        sql("UPDATE " + schema + ".devices SET description = 'spare for 359881234567890' WHERE id = " + described);
        int reported = device(c, "b-reported-" + c, null, null, "359881234567890");
        DeviceMapper mapper = injector.getInstance(DeviceMapper.class);
        List<Integer> order = new ArrayList<>();
        for (Device d : mapper.getAllDevices(request(c,u,"359881234567890"))) order.add(d.getId());
        assertEquals(Arrays.asList(reported, described), order);
        DeviceSearchRequest firstPage = request(c,u,"359881234567890");
        firstPage.setPageSize(1);
        assertEquals(reported, (int) mapper.getAllDevices(firstPage).get(0).getId());
    }

    @Test
    public void deviceLookupFindsReportedImeisWithinTheUsersGroups() throws Exception {
        int c = customer(), other = customer(), admin = user(c, true), restricted = user(c, false);
        int visible = device(c, "visible-" + c, null, null, "555551234567890");
        int hidden = device(c, "hidden-" + c, null, null, "555551234567890");
        device(other, "other-" + c, null, null, "555551234567890");
        int group = (int) scalar("INSERT INTO " + schema + ".groups (name,customerId) VALUES ('allowed'," + c + ") RETURNING id");
        sql("INSERT INTO " + schema + ".deviceGroups (deviceId,groupId) VALUES (" + visible + "," + group + ")",
                "INSERT INTO " + schema + ".userDeviceGroupsAccess (userId,groupId) VALUES (" + restricted + "," + group + ")");
        DeviceMapper mapper = injector.getInstance(DeviceMapper.class);
        List<Integer> found = new ArrayList<>();
        for (DeviceLookupItem d : mapper.lookupDevices(admin, c, "%12345%", 10)) found.add(d.getId());
        Collections.sort(found);
        assertEquals(Arrays.asList(visible, hidden), found);
        found.clear();
        for (DeviceLookupItem d : mapper.lookupDevices(restricted, c, "%555551234567890%", 10)) found.add(d.getId());
        assertEquals(Collections.singletonList(visible), found);
    }

    @Test
    public void theDeviceListCarriesTheReportedImeis() throws Exception {
        assertEquals(Arrays.asList("868681234567890", "868689876543210"),
                Arrays.asList(listed(upgradeCustomer, offline).getReportedImeis()));
        assertNull(listed(upgradeCustomer, unreadableIds[0]).getReportedImeis());
    }

    @Test
    public void legacyAndManualImeisRemainSearchableAlongsideTelemetry() throws Exception {
        int c = customer(), u = user(c, true);
        int manual = device(c, "manual-" + c, "123451111111111", null);
        int legacy = device(c, "legacy-" + c, null, "123452222222222");
        int current = device(c, "current-" + c, null, null, "123453333333333");
        matches(request(c,u,"12345"), manual, legacy, current);
        DeviceSearchRequest r = request(c,u,"12345");
        r.setPageSize(1); r.setPageNum(2);
        DeviceMapper mapper = injector.getInstance(DeviceMapper.class);
        assertEquals(1, mapper.getAllDevices(r).size());
        assertEquals(3L, (long) mapper.countAllDevices(r));
    }

    @Test
    public void telemetrySearchPreservesCustomerAndGroupAccessAndFastNumberSearch() throws Exception {
        int c = customer(), other = customer(), admin = user(c,true), restricted = user(c,false);
        String imei = "777771234567890";
        int visible = device(c,"visible-" + c,null,null,imei);
        int hidden = device(c,"hidden-" + c,null,null,imei);
        device(other,"other-" + c,null,null,imei);
        int group = (int) scalar("INSERT INTO " + schema + ".groups (name,customerId) VALUES ('allowed'," + c + ") RETURNING id");
        sql("INSERT INTO " + schema + ".deviceGroups (deviceId,groupId) VALUES (" + visible + "," + group + ")",
                "INSERT INTO " + schema + ".userDeviceGroupsAccess (userId,groupId) VALUES (" + restricted + "," + group + ")");
        matches(request(c,admin,"77777"), visible, hidden);
        matches(request(c,restricted,"77777"), visible);
        DeviceSearchRequest filtered = request(c, restricted, "77777");
        filtered.setSync(DeviceSearchRequest.SyncFilter.OUT_OF_SYNC);
        filtered.setSyncDeviceIds(new Integer[] { hidden, visible });
        matches(filtered, visible);
        filtered.setSyncDeviceIds(new Integer[] { hidden });
        matches(filtered);
        filtered.setSyncDeviceIds(new Integer[0]);
        matches(filtered);
        DeviceSearchRequest r = request(c,admin,"777771234567890");
        r.setFastSearch(true);
        matches(r);
        r.setValue("visible-" + c);
        matches(r, visible);
    }

    /** Kiosk mode as the device reported it: {@code agent} is device_state.kioskActive, {@code legacy} infojson. */
    private static int kioskDevice(int customerId, String number, Boolean agent, Boolean legacy) throws Exception {
        int id = device(customerId, number, null, null);
        if (legacy != null) sql("UPDATE " + schema + ".devices SET infojson = '{\"kioskMode\":" + legacy + "}' WHERE id = " + id);
        if (agent != null) sql("INSERT INTO " + schema + ".device_state (deviceNumber,updatedAt,kioskActive) VALUES ('"
                + number + "',0," + agent + ")");
        return id;
    }

    @Test
    public void kioskModeIsWhatTheDeviceReportsWhicheverAgentItRuns() throws Exception {
        int c = customer(), u = user(c, true);
        int agentKiosk = kioskDevice(c, "agent-kiosk-" + c, true, null);
        int agentOff = kioskDevice(c, "agent-off-" + c, false, null);
        int legacyKiosk = kioskDevice(c, "legacy-kiosk-" + c, null, true);
        // Moved from the legacy launcher to the agent: the agent's report is the current one.
        int moved = kioskDevice(c, "moved-" + c, false, true);
        int unreported = kioskDevice(c, "unreported-" + c, null, null);
        assertEquals(Boolean.TRUE, listed(c, agentKiosk).getKioskMode());
        assertEquals(Boolean.FALSE, listed(c, agentOff).getKioskMode());
        assertEquals(Boolean.TRUE, listed(c, legacyKiosk).getKioskMode());
        assertEquals(Boolean.FALSE, listed(c, moved).getKioskMode());
        assertNull(listed(c, unreported).getKioskMode());
        DeviceSearchRequest kiosk = request(c, u, null);
        kiosk.setKioskMode(true);
        matches(kiosk, agentKiosk, legacyKiosk);
        DeviceSearchRequest notKiosk = request(c, u, null);
        notKiosk.setKioskMode(false);
        matches(notKiosk, agentOff, moved);
    }

    @Test
    public void sortingByKioskModeReadsWhatTheDeviceReportsWhicheverAgentItRuns() throws Exception {
        int c = customer(), u = user(c, true);
        int agentKiosk = kioskDevice(c, "agent-kiosk-" + c, true, null);
        int agentOff = kioskDevice(c, "agent-off-" + c, false, null);
        int legacyKiosk = kioskDevice(c, "legacy-kiosk-" + c, null, true);
        int moved = kioskDevice(c, "moved-" + c, false, true);
        int unreported = kioskDevice(c, "unreported-" + c, null, null);
        DeviceSearchRequest r = request(c, u, null);
        r.setSortBy(DeviceListSortBy.KIOSK_MODE);
        r.setSortDir("ASC");
        List<Integer> order = new ArrayList<>();
        for (Device d : injector.getInstance(DeviceMapper.class).getAllDevices(r)) order.add(d.getId());
        // Not reported first, then not in kiosk mode, then in kiosk mode; within each, any order.
        assertEquals(5, order.size());
        assertEquals(Collections.singletonList(unreported), order.subList(0, 1));
        assertEquals(new HashSet<>(Arrays.asList(agentOff, moved)), new HashSet<>(order.subList(1, 3)));
        assertEquals(new HashSet<>(Arrays.asList(agentKiosk, legacyKiosk)), new HashSet<>(order.subList(3, 5)));
    }
}
