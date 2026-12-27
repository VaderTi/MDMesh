/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */
package com.hmdm.persistence;

import com.hmdm.persistence.domain.Application;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.DeviceState;
import com.hmdm.testsupport.PgDatabase;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import java.sql.SQLException;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * What a check-in reads to build a device's config.apply, on real PostgreSQL: the configuration and its apps in one
 * snapshot ({@link UnsecureDAO#inOneSnapshot}), and a queued config.apply brought up to date only while it is pending
 * ({@link AgentCommandDAO#refreshPending}).
 *
 * <p>Runs when MDMESH_TEST_PG_URL is set ({@link PgDatabase}).</p>
 */
public class ConfigurationSnapshotPgTest {

    @ClassRule
    public static final PgDatabase DB = new PgDatabase("snapshot_it_");

    private int customer;
    private int configuration;

    @Before
    public void setUp() throws Exception {
        customer = DB.customer();
        configuration = DB.configuration(customer, "kiosk");
    }

    @Test
    public void primaryPoolReusesConnectionsAcrossBursts() throws Exception {
        javax.sql.DataSource pool = DB.get(org.apache.ibatis.session.SqlSessionFactory.class)
                .getConfiguration().getEnvironment().getDataSource();
        java.util.Set<Integer> first = burst(pool);
        assertEquals(8, first.size());
        assertEquals(first, burst(pool));
    }

    private java.util.Set<Integer> burst(javax.sql.DataSource pool) throws Exception {
        java.util.List<java.sql.Connection> connections = new java.util.ArrayList<>();
        java.util.Set<Integer> backends = new java.util.HashSet<>();
        try {
            for (int i = 0; i < 8; i++) {
                java.sql.Connection connection = pool.getConnection();
                connections.add(connection);
                try (java.sql.Statement statement = connection.createStatement();
                     java.sql.ResultSet result = statement.executeQuery("SELECT pg_backend_pid()")) {
                    result.next();
                    backends.add(result.getInt(1));
                }
            }
        } finally {
            for (java.sql.Connection connection : connections) connection.close();
        }
        return backends;
    }

    @Test
    public void aSaveThatCommitsBetweenTheReadsIsSeenByNoneOfThem() throws Exception {
        UnsecureDAO dao = DB.get(UnsecureDAO.class);
        int app = DB.scalar("INSERT INTO applications (pkg, name, customerId) VALUES ('com.example.b', 'b', " + customer
                + ") RETURNING id");
        int version = DB.scalar("INSERT INTO applicationVersions (applicationId, version) VALUES (" + app
                + ", '1.0') RETURNING id");

        List<Application> apps = dao.inOneSnapshot(() -> {
            assertEquals("kiosk", dao.getConfigurationById(configuration).getName());
            // The console saves the configuration with a new app, from another connection, and commits.
            save("UPDATE configurations SET name = 'kiosk b' WHERE id = " + configuration,
                    "INSERT INTO configurationApplications (configurationId, applicationId, applicationVersionId, "
                            + "action) VALUES (" + configuration + ", " + app + ", " + version + ", 1)");
            return dao.getPlainConfigurationAppsOptimized(configuration);
        });

        assertEquals("the apps as they were with the configuration read first", 0, apps.size());
        assertEquals("committed: the next read sees it", 1,
                dao.getPlainConfigurationAppsOptimized(configuration).size());
    }

    @Test
    public void uninstallWithoutAnApkVersionIsIncludedInDesiredState() throws Exception {
        int app = DB.scalar("INSERT INTO applications (pkg, name, customerId) VALUES ('com.example.remove', 'remove', "
                + customer + ") RETURNING id");
        DB.sql("INSERT INTO configurationApplications (configurationId, applicationId, applicationVersionId, action) VALUES ("
                + configuration + ", " + app + ", NULL, 4)");
        List<Application> apps = DB.get(UnsecureDAO.class).getPlainConfigurationAppsOptimized(configuration);
        assertEquals(1, apps.size());
        assertEquals("com.example.remove", apps.get(0).getPkg());
        assertEquals(4, apps.get(0).getAction());
    }

    @Test
    public void onlyAPendingCommandIsBroughtUpToDate() throws Exception {
        AgentCommandDAO dao = DB.get(AgentCommandDAO.class);
        DB.sql("INSERT INTO devices (number, customerId, configurationId, lastUpdate) VALUES ('d1', " + customer + ", "
                + configuration + ", 0)");
        int pending = DB.scalar("INSERT INTO agentCommand (deviceNumber, type, payload, status, createdAt) VALUES ("
                + "'d1', 'config.apply', '{\"revision\":\"a\"}', 'pending', 0) RETURNING id");

        assertTrue(dao.refreshPending("d1", "config.apply", "{\"revision\":\"b\"}"));
        assertEquals("{\"revision\":\"b\"}", payload(pending));
        assertFalse("already this payload", dao.refreshPending("d1", "config.apply", "{\"revision\":\"b\"}"));

        DB.sql("UPDATE agentCommand SET status = 'delivered' WHERE id = " + pending);
        assertTrue(dao.hasPendingOrUnconfirmed("d1"));
        assertFalse("delivered: the device may be applying it",
                dao.refreshPending("d1", "config.apply", "{\"revision\":\"c\"}"));
        assertEquals("{\"revision\":\"b\"}", payload(pending));
    }

    @Test
    public void onlyUnansweredSocketClaimsAreRequeued() throws Exception {
        AgentCommandDAO dao = DB.get(AgentCommandDAO.class);
        DB.sql("INSERT INTO devices (number, customerId, configurationId, lastUpdate) VALUES ('ws', " + customer + ", "
                + configuration + ", 0)");
        int id = DB.scalar("INSERT INTO agentCommand (deviceNumber, type, payload, status, createdAt) VALUES ("
                + "'ws', 'device.lock', '{}', 'pending', 1) RETURNING id");
        AgentCommand cmd = dao.findByDeviceAndId("ws", id);
        assertEquals("delivered", dao.claimSocket(cmd, 10).getStatus());
        dao.recoverSocket("ws", 9);
        assertTrue(dao.hasPendingOrUnconfirmed("ws"));
        assertFalse(dao.hasPending("ws"));
        dao.confirmSocket("another-device", List.of(cmd.wireId()));
        dao.confirmSocket("ws", List.of(String.valueOf(id), id + "-999"));
        dao.recoverSocket("ws", 10); // An immediate fallback can share the claim timestamp.
        assertTrue(dao.hasPending("ws"));
        assertEquals("delivered", dao.claimSocket(cmd, 12).getStatus());
        dao.markResultWithTime("ws", id, "done", null, 13L);
        dao.recoverSocket("ws", 14);
        assertEquals("done", dao.findByDeviceAndId("ws", id).getStatus());
        assertFalse(dao.hasPendingOrUnconfirmed("ws"));
        assertFalse(dao.hasPending("ws"));
    }

    @Test
    public void socketReceiptStopsOnlyTheNamedRetryAndStillAcceptsTheResult() throws Exception {
        AgentCommandDAO dao = DB.get(AgentCommandDAO.class);
        DB.sql("INSERT INTO devices (number, customerId, configurationId, lastUpdate) VALUES ('acked', " + customer + ", "
                + configuration + ", 0)",
                "INSERT INTO agentCommand (deviceNumber, type, payload, status, createdAt) VALUES "
                + "('acked', 'device.lock', '{}', 'pending', 1), ('acked', 'device.ringStop', '{}', 'pending', 2)");
        List<AgentCommand> pending = dao.listPending("acked");
        AgentCommand first = dao.claimSocket(pending.get(0), 10);
        AgentCommand other = dao.claimSocket(pending.get(1), 10);
        dao.confirmSocket("acked", List.of(first.wireId()));
        dao.confirmSocket("acked", List.of(first.wireId()));
        assertTrue(dao.hasPendingOrUnconfirmed("acked"));
        dao.recoverSocket("acked", 11);
        assertEquals("delivered", dao.findByDeviceAndId("acked", first.getId()).getStatus());
        assertEquals("pending", dao.findByDeviceAndId("acked", other.getId()).getStatus());
        dao.claimSocket(other, 11);
        dao.confirmSocket("acked", List.of(other.wireId()));
        assertFalse(dao.hasPendingOrUnconfirmed("acked"));
        dao.markResultWithTime("acked", first.getId(), "done", null, 12L);
        assertEquals("done", dao.findByDeviceAndId("acked", first.getId()).getStatus());
    }

    @Test
    public void independentFixKeepsFullSnapshotAndItsTimestamp() throws Exception {
        AgentCommandDAO dao = DB.get(AgentCommandDAO.class);
        DB.sql("INSERT INTO devices (number, customerId, configurationId, lastUpdate) VALUES ('fix', " + customer + ", "
                + configuration + ", 0)");
        DeviceState state = new DeviceState();
        state.setDeviceNumber("fix");
        state.setUpdatedAt(100L);
        state.setTelemetry("{\"dynamic\":{\"batteryPct\":75},\"identity\":{}}");
        dao.upsertState(state);
        state.setUpdatedAt(200L);
        state.setTelemetry(null);
        state.setTelemetryDeferred(true);
        state.setDeferredLocation("{\"lat\":10,\"lon\":20}");
        dao.upsertState(state);
        DeviceState stored = dao.getState("fix");
        assertEquals(Long.valueOf(100), stored.getTelemetryAt());
        assertEquals(Long.valueOf(200), stored.getUpdatedAt());
        com.fasterxml.jackson.databind.JsonNode snapshot =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(stored.getTelemetry());
        assertEquals(75, snapshot.at("/dynamic/batteryPct").asInt());
        assertEquals(10, snapshot.at("/dynamic/location/lat").asInt());
        assertTrue(snapshot.has("identity"));
    }

    private static String payload(int id) throws SQLException {
        return DB.text("SELECT payload FROM agentCommand WHERE id = " + id);
    }

    private static void save(String... statements) {
        try {
            DB.sql(statements);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
