/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */
package com.hmdm.rest.resource;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.hmdm.rest.resource.support.AndroidUsers;
import com.hmdm.rest.json.agent.AgentCheckInResponse;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.UnsecureDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceEvent;
import com.hmdm.persistence.domain.DeviceLocation;
import com.hmdm.persistence.domain.DeviceState;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.json.agent.AgentCapabilities;
import com.hmdm.rest.json.agent.AgentCheckInRequest;
import com.hmdm.rest.json.agent.AgentCommandResult;
import com.hmdm.rest.json.agent.AgentDeviceState;
import com.hmdm.rest.json.agent.AgentProtocol;
import com.hmdm.rest.json.agent.AgentTelemetryEvent;
import com.hmdm.rest.resource.support.AppReconciler;
import com.hmdm.rest.resource.support.ConfigReconciler;
import com.hmdm.rest.resource.support.InstallHashes;
import com.hmdm.rest.resource.support.KioskLockoutAlert;
import com.hmdm.rest.resource.support.RolloutRequeuer;
import com.hmdm.testsupport.Fakes;
import com.hmdm.testsupport.LogCapture;
import com.hmdm.util.CryptoUtil;
import org.apache.ibatis.exceptions.PersistenceException;
import org.junit.Before;
import org.junit.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** One authenticated check-in can only cause a bounded amount of database work and storage. */
public class AgentCheckInLimitsTest {

    static final String SECRET = "s3cret";
    static final String DEVICE = "dev-1";

    static final class FakeUnsecureDAO extends UnsecureDAO {
        com.hmdm.persistence.domain.DeviceLocationPolicy locationPolicy;
        @Override public com.hmdm.persistence.domain.DeviceLocationPolicy getDeviceLocationPolicy(Integer id) {
            return locationPolicy;
        }
        FakeUnsecureDAO() {
            super(null, null, null, null, null, null, null, null, null, null, null, null, null, null, "unused", 0, null);
        }
        @Override public Device getDeviceByNumber(String number) {
            if (!DEVICE.equals(number)) return null;
            Device d = new Device();
            d.setId(50);
            d.setNumber(DEVICE);
            d.setCustomerId(1);
            return d;
        }
    }

    private static final class FakeCommandDAO extends AgentCommandDAO {
        final List<String> details = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        final List<String> eventDetails = new ArrayList<>();
        final List<String> hardwareIds = new ArrayList<>();
        /** An event of this type is refused by the database, with {@link #rejectedState}. */
        String rejectedType;
        String rejectedState = "22001";
        final List<String> statuses = new ArrayList<>();
        final List<String> storedCaps = new ArrayList<>();
        final List<DeviceLocation> locations = new ArrayList<>();
        String telemetry;
        int capabilityReads;
        FakeCommandDAO() { super(null, null, null, null); }
        String workApps, workPermissions;
        @Override public String userApps(int id, int serial) {
            return serial == 12 ? workApps : null;
        }
        @Override public String userPermissions(int id, int serial, String pkg) {
            return serial == 12 && "org.example.notes".equals(pkg) ? workPermissions : null;
        }
        @Override public String getDeviceSecretHash(String n) { return CryptoUtil.getSHA256String(SECRET); }
        int lastSeenStamps;
        @Override public void touchLastUpdate(String n) { lastSeenStamps++; }
        @Override public AgentCommand findByDeviceAndId(String n, Integer id) {
            AgentCommand c = new AgentCommand();
            c.setId(id);
            c.setStatus("delivered");
            c.setDeliveredAt(1L);
            return c;
        }
        /** Set: the database fails a result's write with this SQL state. */
        String resultWriteFails;
        @Override public void markResultWithTime(String n, Integer id, String status, String detail, Long at) {
            if (resultWriteFails != null) {
                throw new PersistenceException(new SQLException("failed", resultWriteFails));
            }
            details.add(detail);
            statuses.add(status);
        }
        boolean expireFails;
        @Override public int confirmAgentInstall(String n, Integer customer, String version, long at) { return 0; }
        @Override public void expireStale(String n, long a, long b, java.util.Set<String> t) {
            if (expireFails) {
                throw new PersistenceException(new SQLException("failed", "08006"));
            }
        }
        @Override public void recordDone(String n, Integer id) { }
        @Override public void updateDeviceCapabilities(String n, String json) { storedCaps.add(json); }
        @Override public String getDeviceCapabilities(String n) {
            capabilityReads++;
            return "{\"device\":[\"lock\"]}";
        }
        List<AgentCommand> pending = Collections.emptyList();
        int refusals;
        @Override public void recoverSocket(String n, long before) { }
        @Override public AgentCommand claimSocket(AgentCommand cmd, long now) {
            assertTrue(AgentCommandDAO.repeatableOnSocket(cmd.getType()));
            cmd.setDeliveredAt(now);
            return cmd;
        }
        @Override public List<AgentCommand> listPending(String n) { return pending; }
        @Override public boolean failPending(String number, Integer id, String reason, Long at) {
            refusals++;
            return true;
        }
        @Override public AgentCommand claimCheckedForDelivery(AgentCommand cmd, long at, String payload) {
            assertEquals(cmd.getPayload(), payload);
            return cmd;
        }
        DeviceState state;
        @Override public DeviceState getState(String number) { return state; }
        final List<String> androidVersions = new ArrayList<>();
        /** Set: the database fails the state's write with this SQL state. */
        String stateWriteFails;
        @Override public void upsertState(DeviceState s) {
            if (stateWriteFails != null) {
                throw new PersistenceException(new SQLException("failed", stateWriteFails));
            }
            state = s;
            telemetry = s.getTelemetry();
        }
        /** Set: the database fails the Android version's write with this SQL state. */
        String androidVersionWriteFails;
        @Override public void updateAndroidVersion(String n, String v) {
            if (androidVersionWriteFails != null) {
                throw new PersistenceException(new SQLException("failed", androidVersionWriteFails));
            }
            androidVersions.add(v);
        }
        @Override public void recordLocation(DeviceLocation l) { locations.add(l); }
        @Override public void insertEvent(String n, String type, Long ts, String detail) {
            if (type.equals(rejectedType)) {
                throw new PersistenceException(new SQLException("refused", rejectedState));
            }
            events.add(type);
            eventDetails.add(detail);
        }
        /** Calls of {@link #insertEvents}: the batch, all or nothing like the real transaction. */
        int batches;
        @Override public void insertEvents(String n, List<DeviceEvent> rows) {
            if (rows.isEmpty()) return;
            batches++;
            for (DeviceEvent row : rows) {
                if (row.getType().equals(rejectedType)) {
                    throw new PersistenceException(new SQLException("refused", rejectedState));
                }
            }
            for (DeviceEvent row : rows) {
                events.add(row.getType());
                eventDetails.add(row.getDetail());
            }
        }
        @Override public void recordKioskReturn(String n, Long ts, String detail) {
            insertEvent(n, "kioskReturn", ts, detail);
        }
        @Override public void updateHardwareId(String n, String id) { hardwareIds.add(id); }
    }

    static final class NoopReconciler extends ConfigReconciler {
        Set<String> tokens;
        @Override public <T> T withAppPolicy(Device device, AppPolicyAction<T> action) {
            return action.apply(device, null, Collections.emptyList());
        }
        @Override public List<com.hmdm.persistence.domain.DeviceAppOverride> appRules(Device device) {
            return Collections.emptyList();
        }
        NoopReconciler() { super(null, null, Fakes.noExtensionPoints()); }
        @Override public boolean reconcile(Device d, Set<String> t, String rev, String agentVersion,
                                           String configAgentVersion, boolean defersPermissions, long now, long receivedAt) { tokens = t; return false; }
    }

    static final class NoopRequeuer extends RolloutRequeuer {
        NoopRequeuer() { super(null); }
        @Override public boolean requeue(Device d, long now) { return false; }
    }

    private static final class RecordingAlert extends KioskLockoutAlert {
        final List<String> types = new ArrayList<>();
        RecordingAlert() { super(null, null, null); }
        @Override public void onEvent(Device device, String type, String detail) { types.add(type); }
    }

    private RecordingAlert alerts;
    private FakeCommandDAO commands;
    private FakeUnsecureDAO data;
    private NoopReconciler reconciler;
    private AgentResource resource;

    @Before
    public void setUp() {
        commands = new FakeCommandDAO();
        alerts = new RecordingAlert();
        reconciler = new NoopReconciler();
        data = new FakeUnsecureDAO();
        resource = new AgentResource(data, null, commands,
                reconciler, new AppReconciler(null, null, null, null),
                new NoopRequeuer(),
                new InstallHashes(null, null), alerts, null);
    }

    @Test
    public void supportRequiresTheEnrolledDeviceBearer() {
        com.hmdm.rest.resource.support.SupportSessions.Request req =
                new com.hmdm.rest.resource.support.SupportSessions.Request();
        req.deviceId = DEVICE;
        req.action = "poll";
        assertEquals("error.agent.unauthorized", resource.support(null, req, null).getMessage());
        assertEquals("error.agent.unauthorized", resource.support("Bearer wrong", req, null).getMessage());
        req.deviceId = "unknown";
        assertEquals("error.agent.unauthorized", resource.support("Bearer " + SECRET, req, null).getMessage());
    }

    @Test
    public void socketOnlyClaimsACompleteGatedBatchAndAcceptsItsResult() {
        AgentCheckInRequest request = new AgentCheckInRequest();
        request.setDeviceId(DEVICE);
        request.setTelemetryDeferred(true);
        assertEquals(Response.ResponseStatus.ERROR, resource.socketCheckin(DEVICE, SECRET, request).getStatus());
        ObjectNode matrix = JsonNodeFactory.instance.objectNode();
        matrix.putArray("device").add("telemetryInterval").add("lock");
        request.setCapabilities(new AgentCapabilities(matrix));
        AgentCommand lock = new AgentCommand();
        lock.setId(41);
        lock.setType("device.lock");
        lock.setRequiresCapability("device.lock");
        lock.setCreatedAt(123L);
        AgentCommand reboot = new AgentCommand();
        reboot.setType("device.reboot");
        commands.pending = Arrays.asList(lock, reboot);
        AgentCheckInResponse held = (AgentCheckInResponse) resource.socketCheckin(DEVICE, SECRET, request).getData();
        assertTrue(held.getCommands().isEmpty());
        assertEquals(Boolean.TRUE, held.getTelemetryRequested());
        assertNull(lock.getDeliveredAt());

        commands.pending = Collections.singletonList(lock);
        AgentCheckInResponse batch = (AgentCheckInResponse) resource.socketCheckin(DEVICE, SECRET, request).getData();
        assertEquals(Boolean.TRUE, batch.getSocketDelivery());
        assertEquals("41-123", batch.getCommands().get(0).getCommandId());

        commands.pending = Collections.emptyList();
        request.setResults(Collections.singletonList(result(41, "locked")));
        AgentCheckInResponse ack = (AgentCheckInResponse) resource.socketCheckin(DEVICE, SECRET, request).getData();
        assertEquals(Integer.valueOf(1), ack.getResultsAccepted());
        assertEquals(Collections.singletonList("locked"), commands.details);
    }

    @Test
    public void deferredCheckinWaitsForRosterAndSocketNeverDeliversWipe() throws Exception {
        ObjectMapper json = new ObjectMapper();
        JsonNode vector = json.readTree(new java.io.File("../proto/vectors/telemetry-interval.json"));
        AgentCheckInRequest req = json.treeToValue(vector.get("deferred"), AgentCheckInRequest.class);
        req.setDeviceId(DEVICE);
        req.setState(new AgentDeviceState());
        ObjectNode capabilities = json.createObjectNode();
        capabilities.putArray("device").add("androidUsers").add("wipe").add("telemetryInterval");
        req.setCapabilities(new AgentCapabilities(capabilities));
        for (String type : Arrays.asList("users.remove", "users.apps.permissions.scan", "device.wipe")) {
            AgentCommand cmd = new AgentCommand();
            cmd.setType(type);
            cmd.setId(123);
            cmd.setCreatedAt(System.currentTimeMillis());
            commands.pending = Collections.singletonList(cmd);
            if (!"device.wipe".equals(type)) {
                AgentCheckInResponse deferred = (AgentCheckInResponse) checkin(req).getData();
                assertTrue(deferred.getCommands().isEmpty());
                assertEquals(Boolean.TRUE, deferred.getTelemetryRequested());
            }
            AgentCheckInResponse socket = (AgentCheckInResponse) resource.socketCheckin(DEVICE, SECRET, req).getData();
            assertTrue(socket.getCommands().isEmpty());
            JsonNode response = json.valueToTree(socket);
            vector.get("requestFull").fields().forEachRemaining(field ->
                    assertEquals(field.getValue(), response.get(field.getKey())));
            assertEquals(0, commands.refusals);
        }
        assertEquals(Response.ResponseStatus.ERROR, resource.socketCheckin("other", SECRET, req).getStatus());
        assertEquals(Response.ResponseStatus.ERROR, resource.socketCheckin(DEVICE, "revoked", req).getStatus());
    }

    @Test
    public void locationBetweenReportsHonoursTrackingAndDoesNotReplaceTelemetry() {
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(new AgentDeviceState());
        req.setTelemetryDeferred(true);
        ObjectNode caps = JsonNodeFactory.instance.objectNode();
        caps.putArray("device").add("telemetryInterval");
        req.setCapabilities(new AgentCapabilities(caps));
        req.setLocation(JsonNodeFactory.instance.objectNode().put("lat", 10).put("lon", 20).put("provider", "gps"));
        checkin(req);
        assertNull(commands.state.getTelemetry());
        assertEquals(req.getLocation().toString(), commands.state.getDeferredLocation());
        assertEquals(1, commands.locations.size());
        data.locationPolicy = new com.hmdm.persistence.domain.DeviceLocationPolicy();
        data.locationPolicy.setReporting("off");
        checkin(req);
        assertNull(commands.state.getDeferredLocation());
        assertEquals(1, commands.locations.size());
    }

    private Response checkin(AgentCheckInRequest req) {
        req.setDeviceId(DEVICE);
        return resource.checkin("Bearer " + SECRET, null, req);
    }

    private static AgentCommandResult result(int id, String detail) {
        AgentCommandResult r = new AgentCommandResult();
        r.setCommandId(String.valueOf(id));
        r.setStatus("done");
        r.setDetail(detail);
        return r;
    }

    private static int accepted(Response r) {
        return ((com.hmdm.rest.json.agent.AgentCheckInResponse) r.getData()).getResultsAccepted();
    }

    private static int eventsAccepted(Response r) {
        return ((com.hmdm.rest.json.agent.AgentCheckInResponse) r.getData()).getEventsAccepted();
    }

    private static AgentTelemetryEvent event(String type, String detail) {
        AgentTelemetryEvent e = new AgentTelemetryEvent();
        e.setType(type);
        e.setTs(1L);
        e.setDetail(detail);
        return e;
    }

    private Response checkinEvents(AgentTelemetryEvent... events) {
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setEvents(Arrays.asList(events));
        return checkin(req);
    }

    private static AgentCheckInRequest stateAndAnEvent() {
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(new AgentDeviceState());
        req.setEvents(Collections.singletonList(event("boot", null)));
        return req;
    }

    @Test
    public void aStateTheDatabaseRefusesCostsTheDeviceOnlyItsState() {
        for (String refused : Arrays.asList("22001", "23514")) {
            setUp();
            commands.stateWriteFails = refused;
            // The repeats within the hour are at DEBUG, and another test may have had the hour's WARN: all levels.
            Response r;
            List<String> logged;
            try (LogCapture log = LogCapture.of(AgentResource.class)) {
                r = checkin(stateAndAnEvent());
                logged = log.messages();
            }
            assertEquals(Response.ResponseStatus.OK, r.getStatus());
            assertTrue(logged.toString(), logged.contains(
                    "Device dev-1: state ignored, refused by the database (SQL state " + refused + ")"));
            assertEquals(1, commands.lastSeenStamps);
            assertEquals(Collections.singletonList("boot"), commands.events);
        }
    }

    @Test
    public void aDatabaseErrorInTheStateWriteFailsTheCheckInBeforeItsLastSeenStamp() {
        for (String outage : Arrays.asList("08006", "53300", "57P03", "40P01")) {
            setUp();
            commands.stateWriteFails = outage;
            try {
                checkin(stateAndAnEvent());
                fail(outage + " is not the state's fault");
            } catch (PersistenceException expected) {
                assertEquals(0, commands.lastSeenStamps);
                assertEquals(Collections.emptyList(), commands.events);
            }
        }
    }

    @Test
    public void anAndroidVersionTheDatabaseRefusesIsLoggedAsItsOwnAndTheStateIsKept() {
        commands.androidVersionWriteFails = "22023";
        AgentCheckInRequest req = stateAndAnEvent();
        req.getState().setAndroidRelease("16");
        Response r;
        List<String> logged;
        try (LogCapture log = LogCapture.of(AgentResource.class)) {
            r = checkin(req);
            logged = log.messages();
        }
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        assertTrue(logged.toString(), logged.contains(
                "Device dev-1: androidRelease ignored, refused by the database (SQL state 22023)"));
        assertFalse(logged.toString(), logged.stream().anyMatch(line -> line.contains("state ignored")));
        assertEquals("16", commands.state.getAndroidRelease());
    }

    @Test
    public void aStateTheDatabaseRefusesStillStoresTheAndroidVersion() {
        commands.stateWriteFails = "22001";
        AgentCheckInRequest req = stateAndAnEvent();
        req.getState().setAndroidRelease("16");
        checkin(req);
        assertEquals(Collections.singletonList("16"), commands.androidVersions);
    }

    @Test
    public void aDatabaseErrorInTheAndroidVersionWriteFailsTheCheckInBeforeItsLastSeenStamp() {
        commands.androidVersionWriteFails = "08006";
        AgentCheckInRequest req = stateAndAnEvent();
        req.getState().setAndroidRelease("16");
        try {
            checkin(req);
            fail("an outage is not the version's fault");
        } catch (PersistenceException expected) {
            assertEquals(0, commands.lastSeenStamps);
        }
    }

    @Test
    public void aDatabaseErrorInTheEventsWriteFailsTheCheckInBeforeItsLastSeenStamp() {
        commands.rejectedType = "boot";
        commands.rejectedState = "08006";
        AgentCheckInRequest req = stateAndAnEvent();
        req.setProtocolVersion("1.11");
        try {
            checkin(req);
            fail("an outage is not the event's fault");
        } catch (PersistenceException expected) {
            assertEquals(0, commands.lastSeenStamps);
        }
    }

    @Test
    public void aDatabaseErrorInAResultsWriteFailsTheCheckInBeforeItsLastSeenStamp() {
        commands.resultWriteFails = "08006";
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setResults(Collections.singletonList(result(1, null)));
        try {
            checkin(req);
            fail("an outage while storing a result fails the check-in");
        } catch (PersistenceException expected) {
            assertEquals(0, commands.lastSeenStamps);
        }
    }

    @Test
    public void aDatabaseErrorAfterTheStateFailsTheCheckInBeforeItsLastSeenStamp() {
        commands.expireFails = true;
        try {
            checkin(stateAndAnEvent());
            fail("an outage while expiring commands fails the check-in");
        } catch (PersistenceException expected) {
            assertEquals(0, commands.lastSeenStamps);
        }
    }

    @Test
    public void aCheckInWithOrWithoutAStateIsStampedOnce() {
        checkin(stateAndAnEvent());
        assertEquals(1, commands.lastSeenStamps);
        setUp();
        checkin(new AgentCheckInRequest());
        assertEquals(1, commands.lastSeenStamps);
    }

    @Test
    public void capsTheResultsAppliedPerCheckInAndTellsTheAgentHowManyWereTaken() {
        List<AgentCommandResult> results = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            results.add(result(i, null));
        }
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setResults(results);

        Response r = checkin(req);
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        assertEquals(AgentResource.MAX_RESULTS_PER_CHECKIN, commands.details.size());
        // The agent keeps (and resends) everything past this count instead of losing it.
        assertEquals(AgentResource.MAX_RESULTS_PER_CHECKIN, accepted(r));
    }

    @Test
    public void reportsEveryResultAcceptedWhenTheyFit() {
        List<AgentCommandResult> results = new ArrayList<>();
        results.add(null);
        results.add(result(1, null));
        results.add(result(2, "x"));
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setResults(results);

        Response r = checkin(req);
        assertEquals(3, accepted(r));
        assertEquals(2, commands.details.size());
    }

    @Test
    public void reportsZeroAcceptedWithoutResults() {
        assertEquals(0, accepted(checkin(new AgentCheckInRequest())));
    }

    @Test
    public void invalidEntriesCountTowardsTheCap() {
        List<AgentCommandResult> results = new ArrayList<>();
        for (int i = 0; i < AgentResource.MAX_RESULTS_PER_CHECKIN; i++) {
            results.add(null);
        }
        results.add(result(1, null));
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setResults(results);

        assertEquals(AgentResource.MAX_RESULTS_PER_CHECKIN, accepted(checkin(req)));
        assertEquals(0, commands.details.size());
    }

    private static List<AgentTelemetryEvent> events(int count) {
        List<AgentTelemetryEvent> events = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            AgentTelemetryEvent e = new AgentTelemetryEvent();
            e.setType("e" + i);
            e.setTs((long) i);
            events.add(e);
        }
        return events;
    }

    @Test
    public void storesAWholeOfflineBufferFromAnOlderAgent() {
        // Agents before 0.6.0 send their whole buffer, up to 500 events, in one check-in and count all of it delivered.
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setEvents(events(500));

        assertEquals(Response.ResponseStatus.OK, checkin(req).getStatus());
        assertEquals(500, commands.events.size());
        assertEquals("e499", commands.events.get(499));
    }

    @Test
    public void capsTheEventsStoredPerCheckIn() {
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setEvents(events(10_000));

        Response r = checkin(req);
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        assertEquals(AgentResource.MAX_EVENTS_PER_CHECKIN, commands.events.size());
        // The agent keeps (and resends) everything past this count instead of losing it.
        assertEquals(AgentResource.MAX_EVENTS_PER_CHECKIN, eventsAccepted(r));
    }

    @Test
    public void countsSkippedEventsAsAcceptedSoTheAgentDropsThem() {
        String tooLong = new String(new char[65]).replace('\0', 'a');
        Response r = checkinEvents(null, event(null, "x"), event(tooLong, null), event("has space", null),
                event("", null), event("boot", null));
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        assertEquals(Collections.singletonList("boot"), commands.events);
        assertEquals(6, eventsAccepted(r));
    }

    @Test
    public void skippedEventsDoNotUseUpTheCap() {
        List<AgentTelemetryEvent> events = events(AgentResource.MAX_EVENTS_PER_CHECKIN + 1);
        events.add(0, event("not valid!", null));
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setEvents(events);

        Response r = checkin(req);
        assertEquals(AgentResource.MAX_EVENTS_PER_CHECKIN, commands.events.size());
        assertEquals(AgentResource.MAX_EVENTS_PER_CHECKIN + 1, eventsAccepted(r));
    }

    @Test
    public void acceptsAnEventTypeOf64SafeCharacters() {
        String longest = "a.B_c-9" + new String(new char[57]).replace('\0', 'x');
        assertEquals(64, longest.length());
        checkinEvents(event(longest, null));
        assertEquals(Collections.singletonList(longest), commands.events);
    }

    @Test
    public void reportsZeroEventsAcceptedWithoutEvents() {
        assertEquals(0, eventsAccepted(checkin(new AgentCheckInRequest())));
    }

    @Test
    public void stripsNulFromAnEventDetail() {
        // PostgreSQL refuses a NUL in text: the insert would fail the check-in, and the agent would resend it forever.
        checkinEvents(event("boot", "a\0b\0"), event("kioskReturn", "\0x"));
        assertEquals(Arrays.asList("ab", "x"), commands.eventDetails);
    }

    @Test
    public void stripsNulAfterCuttingAnOverlongDetail() {
        StringBuilder detail = new StringBuilder();
        while (detail.length() < 4000) detail.append('a');
        detail.append("\0tail");
        checkinEvents(event("boot", "\0" + detail));
        assertEquals(3999, commands.eventDetails.get(0).length());
    }

    @Test
    public void anEventTheDatabaseRefusesCostsOnlyThatEvent() {
        commands.rejectedType = "kioskReturn";
        Response r = checkinEvents(event("boot", null), event("kioskReturn", "x"), event("lowBattery", "12%"));
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        assertEquals(Arrays.asList("boot", "lowBattery"), commands.events);
        assertEquals("the agent must not resend it forever", 3, eventsAccepted(r));
    }

    @Test
    public void anEventThatBreaksAConstraintIsAlsoSkipped() {
        commands.rejectedType = "boot";
        commands.rejectedState = "23505";
        Response r = checkinEvents(event("boot", null), event("lowBattery", "12%"));
        assertEquals(Collections.singletonList("lowBattery"), commands.events);
        assertEquals(2, eventsAccepted(r));
    }

    @Test
    public void aLostDatabaseStopsTheEventsThereSoTheAgentResendsTheRest() {
        // Not the event's fault: counted as consumed, the agent would delete it and every event after it.
        commands.rejectedType = "kioskReturn";
        commands.rejectedState = "08006";
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setProtocolVersion("1.12");
        req.setEvents(Arrays.asList(event("boot", null), event("kioskReturn", "x"), event("lowBattery", "12%")));
        Response r = checkin(req);
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        // The batch is one transaction: nothing stored, so nothing the agent resends is stored twice.
        assertTrue(commands.events.toString(), commands.events.isEmpty());
        assertEquals(0, eventsAccepted(r));
    }

    @Test
    public void aLostDatabaseCountsTheSkippedEventsBeforeTheBatch() {
        commands.rejectedType = "boot";
        commands.rejectedState = "08006";
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setProtocolVersion("1.12");
        req.setEvents(Arrays.asList(event("not valid!", null), event("boot", null)));
        assertEquals(1, eventsAccepted(checkin(req)));
    }

    @Test
    public void storesTheEventsAsOneBatch() {
        Response r = checkinEvents(event("boot", null), event("kioskReturn", "x"), event("lowBattery", "12%"));
        assertEquals(1, commands.batches);
        assertEquals(Arrays.asList("boot", "kioskReturn", "lowBattery"), commands.events);
        assertEquals(3, eventsAccepted(r));
    }

    @Test
    public void aRefusedEventRaisesNoLockoutAlert() {
        commands.rejectedType = "kioskPinLockout";
        checkinEvents(event("kioskPinLockout", "5 attempts"), event("boot", null));
        assertEquals(Collections.singletonList("boot"), alerts.types);
    }

    @Test
    public void storedEventsReachTheLockoutAlert() {
        checkinEvents(event("kioskPinLockout", "5 attempts"), event("boot", null));
        assertEquals(Arrays.asList("kioskPinLockout", "boot"), alerts.types);
    }

    @Test
    public void aLostDatabaseFailsTheCheckInOfAnAgentThatCountsItsWholeBatchDelivered() {
        // Agents before protocol 1.12 don't send their version and ignore eventsAccepted: a successful check-in would
        // cost them the event that wasn't stored and every one after it. A failed one keeps their batch for a retry.
        for (String version : Arrays.asList(null, "1.11", "1.x")) {
            commands.events.clear();
            commands.rejectedType = "kioskReturn";
            commands.rejectedState = "08006";
            AgentCheckInRequest req = new AgentCheckInRequest();
            req.setProtocolVersion(version);
            req.setEvents(Arrays.asList(event("boot", null), event("kioskReturn", "x"), event("lowBattery", "12%")));
            try {
                checkin(req);
                fail("protocol " + version + ": the check-in must fail");
            } catch (PersistenceException expected) {
                assertTrue(commands.events.toString(), commands.events.isEmpty());
            }
        }
    }

    @Test
    public void anOlderAgentStillSkipsAnEventTheDatabaseRefuses() {
        // Its data, not the database: a retry would fail the same way, forever.
        commands.rejectedType = "kioskReturn";
        Response r = checkinEvents(event("boot", null), event("kioskReturn", "x"), event("lowBattery", "12%"));
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        assertEquals(Arrays.asList("boot", "lowBattery"), commands.events);
    }

    @Test
    public void readsTheProtocolVersionAsNumbers() {
        assertTrue(AgentProtocol.atLeast("1.12", 1, 12));
        assertTrue(AgentProtocol.atLeast("1.100", 1, 12));
        assertTrue(AgentProtocol.atLeast("2.0", 1, 12));
        assertFalse(AgentProtocol.atLeast("1.9", 1, 12));
        assertFalse(AgentProtocol.atLeast("1.11", 1, 12));
        assertFalse(AgentProtocol.atLeast(null, 1, 12));
        assertFalse(AgentProtocol.atLeast("", 1, 12));
        assertFalse(AgentProtocol.atLeast("1.12.1", 1, 12));
        assertFalse(AgentProtocol.atLeast("1.99999999999", 1, 12));
        assertFalse(AgentProtocol.atLeast("-2.0", 1, 12));
    }

    private AgentDeviceState state(String androidRelease, String agentVersion, String powerMode) {
        AgentDeviceState s = new AgentDeviceState();
        s.setAndroidRelease(androidRelease);
        s.setAgentVersion(agentVersion);
        s.setPowerMode(powerMode);
        return s;
    }

    @Test
    public void locationObservationsAreOptionalAndUnknownModesAreIgnored() {
        AgentCheckInRequest req = new AgentCheckInRequest();
        AgentDeviceState state = state("16", "test", "adaptive");
        state.setLocationServicesEnabled(false);
        state.setLocationReportingMode("passive");
        req.setState(state);
        checkin(req);
        assertEquals(Boolean.FALSE, commands.state.getLocationServicesEnabled());
        assertEquals("passive", commands.state.getLocationReportingMode());
        state.setLocationServicesEnabled(null);
        state.setLocationReportingMode("unknown-mode");
        checkin(req);
        assertNull(commands.state.getLocationServicesEnabled());
        assertNull(commands.state.getLocationReportingMode());
    }

    @Test
    public void performanceIsOptionalBoundedAndNeverDisplacesTheCensus() throws Exception {
        ObjectMapper json = new ObjectMapper();
        ObjectNode sample = (ObjectNode) json.readTree(new java.io.File("../proto/vectors/agent-performance.json"));
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(state("16", "test", "adaptive"));
        req.setTelemetry(sample.deepCopy());
        checkin(req);
        assertEquals(sample.get("performance"), json.readTree(commands.state.getTelemetry()).get("performance"));
        ObjectNode bad = sample.deepCopy();
        ObjectNode metrics = (ObjectNode) bad.get("performance");
        metrics.put("secret", "private").put("vpnMs", -1).put("locationMs", 2.5).put("httpMs", Long.MAX_VALUE);
        JsonNode accepted = json.readTree(AgentResource.telemetryJson(bad)).get("performance");
        assertFalse(accepted.has("secret") || accepted.has("vpnMs") || accepted.has("locationMs") || accepted.has("httpMs"));
        ((ObjectNode) bad.get("performance")).put("samples", 129);
        assertFalse(json.readTree(AgentResource.telemetryJson(bad)).has("performance"));
        ObjectNode full = json.createObjectNode().put("padding", new String(new char[256 * 1024 - 20]).replace('\0', 'x'));
        String original = full.toString();
        full.set("performance", sample.get("performance"));
        assertEquals(original, AgentResource.telemetryJson(full));
        assertEquals(original, AgentResource.telemetryJson(full));
    }

    @Test
    public void storesTheReportedStateStrings() {
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(state(" 16 ", "0.5.2", "adaptive"));
        assertEquals(Response.ResponseStatus.OK, checkin(req).getStatus());
        assertEquals("16", commands.state.getAndroidRelease());
        assertEquals("0.5.2", commands.state.getAgentVersion());
        assertEquals("adaptive", commands.state.getPowerMode());
        assertEquals(Collections.singletonList("16"), commands.androidVersions);
    }

    @Test
    public void ignoresStateStringsTheDatabaseCantStoreSoTheCheckInGoesThrough() {
        // A NUL, or a value longer than its column, fails the state upsert, and with it every check-in from the device:
        // its events and results would never be delivered.
        String long33 = "abcdefghijklmnopqrstuvwxyz0123456";
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(state("1\0.1", long33 + long33, "alwaysOnAlwaysOn!"));
        req.setEvents(Collections.singletonList(event("boot", null)));
        Response r = checkin(req);
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        assertNull(commands.state.getAndroidRelease());
        assertNull(commands.state.getAgentVersion());
        assertNull(commands.state.getPowerMode());
        assertTrue(commands.androidVersions.isEmpty());
        assertEquals(1, eventsAccepted(r));

        req.setState(state(long33, null, null));
        checkin(req);
        assertNull(commands.state.getAndroidRelease());
    }

    @Test
    public void stripsNulFromAResultDetail() {
        List<AgentCommandResult> results = new ArrayList<>();
        results.add(result(1, "out\0put"));
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setResults(results);

        checkin(req);
        assertEquals(Collections.singletonList("output"), commands.details);
    }

    @Test
    public void logsADeviceSentTypeOnOneLineWithoutSplittingACharacter() {
        assertEquals("a?b?c?d", AgentResource.loggable("a\nb\u2028c\u2029d", 40));
        String emoji = "\uD83D\uDE00";
        assertEquals("ab" + emoji + "…", AgentResource.loggable("ab" + emoji + "cd", 3));
        assertEquals("ab" + emoji, AgentResource.loggable("ab" + emoji, 3));
    }

    @Test
    public void ignoresAHardwareIdWithControlCharacters() {
        for (String id : Arrays.asList("hw\0x", "hw\u0001x", "hw\nx", "hw\u007fx")) {
            AgentCheckInRequest req = new AgentCheckInRequest();
            req.setHardwareId(id);
            checkin(req);
        }
        assertTrue(commands.hardwareIds.toString(), commands.hardwareIds.isEmpty());
    }

    @Test
    public void ignoresAHardwareIdLongerThanItsColumn() {
        String max = new String(new char[128]).replace('\0', 'h');
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setHardwareId(max + "h");
        checkin(req);
        assertTrue(commands.hardwareIds.isEmpty());

        req = new AgentCheckInRequest();
        req.setHardwareId(" " + max + " ");
        checkin(req);
        assertEquals(Collections.singletonList(max), commands.hardwareIds);
    }

    @Test
    public void storesAnOversizedResultAsAShortFailure() {
        StringBuilder big = new StringBuilder();
        while (big.length() <= AgentResource.MAX_RESULT_DETAIL_CHARS) {
            big.append("0123456789abcdef");
        }
        List<AgentCommandResult> results = new ArrayList<>();
        results.add(result(1, big.toString()));
        results.add(result(2, "installed"));
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setResults(results);

        checkin(req);
        assertEquals("failed", commands.statuses.get(0));
        assertTrue(commands.details.get(0), commands.details.get(0).startsWith("result too large"));
        assertTrue(commands.details.get(0).length() < 200);
        assertEquals("done", commands.statuses.get(1));
        assertEquals("installed", commands.details.get(1));
    }

    @Test
    public void ignoresAnOversizedCapabilityTreeAndGatesOnTheStoredOne() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ObjectNode cur = root;
        for (int i = 0; i < 100; i++) {
            cur = cur.putObject("n");
        }
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setCapabilities(new AgentCapabilities(root));

        assertEquals(Response.ResponseStatus.OK, checkin(req).getStatus());
        assertTrue("an oversized tree must not be stored", commands.storedCaps.isEmpty());
        assertEquals(1, commands.capabilityReads);
        assertTrue(reconciler.tokens.contains("device.lock"));
    }

    @Test
    public void storesANormalCapabilityTree() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.putArray("device").add("wipe");
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setCapabilities(new AgentCapabilities(root));

        checkin(req);
        assertEquals(Collections.singletonList(root.toString()), commands.storedCaps);
        assertEquals(0, commands.capabilityReads);
        assertTrue(reconciler.tokens.contains("device.wipe"));
    }

    @Test
    public void userAppsRequireACompleteRosterAndAValidScanPerSerial() throws Exception {
        ObjectMapper json = new ObjectMapper();
        ObjectNode vector = (ObjectNode) json.readTree(new java.io.File("../proto/vectors/android-user-apps.json"));
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(new AgentDeviceState());
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        assertNull(commands.state.getAndroidUserAppReports());
        req.setCapabilities(new AgentCapabilities(json.readTree("{\"device\":[\"androidUsers\"]}")));
        ObjectNode roster = (ObjectNode) vector.get("androidUsers");
        ObjectNode owner = (ObjectNode) roster.get("users").get(0);
        ObjectNode scan = (ObjectNode) owner.get("appInventory");
        long now = System.currentTimeMillis();
        scan.put("collectedAt", now);
        ((ObjectNode) roster.get("users").get(1).get("appInventory")).put("collectedAt", now);
        ObjectNode first = (ObjectNode) scan.get("apps").get(0);
        first.put("permissions", "untrusted");
        scan.put("serialNumber", 12);
        owner.put("appCount", 1000);
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        String reports = commands.state.getAndroidUserAppReports();
        assertFalse(reports.contains("untrusted"));
        assertEquals(0, json.readTree(reports).get(0).get("serialNumber").intValue());
        assertEquals(2, json.readTree(reports).get(0).get("apps").size());
        assertEquals(0, json.readTree(reports).get(1).get("apps").size());
        assertFalse(commands.state.getAndroidUsers().contains("appInventory"));
        assertFalse(commands.state.getAndroidUsers().contains("appCount"));
        assertFalse(commands.state.getTelemetry().contains("org.example"));

        for (String invalid : Arrays.asList("{\"label\":\"a\\u0000b\"}", "{\"label\":\"\\ud800\"}",
                "{\"pkg\":\"org.example.service\"}", "{\"system\":true}", "{\"versionCode\":-1}",
                "{\"versionName\":[]}", "{\"pkg\":\"not a package\"}")) {
            ObjectNode bad = vector.deepCopy();
            ObjectNode app = (ObjectNode) bad.path("androidUsers").path("users").get(0)
                    .path("appInventory").path("apps").get(0);
            app.setAll((ObjectNode) json.readTree(invalid));
            req.setTelemetry(bad);
            checkin(req);
            assertTrue(commands.state.isAndroidUsersComplete());
            assertEquals(1, json.readTree(commands.state.getAndroidUserAppReports()).size());
            assertEquals(12, json.readTree(commands.state.getAndroidUserAppReports()).get(0).get("serialNumber").intValue());
        }
        scan.put("collectedAt", now + 86_400_000);
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        assertEquals(12, json.readTree(commands.state.getAndroidUserAppReports()).get(0).get("serialNumber").intValue());
        scan.put("collectedAt", now);
        com.fasterxml.jackson.databind.node.ArrayNode excess = scan.putArray("apps");
        for (int i = 0; i <= 1024; i++) excess.addObject().put("label", "App").put("pkg", "org.example.p" + i);
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        assertEquals(1, json.readTree(commands.state.getAndroidUserAppReports()).size());
        roster.put("complete", false);
        req.setTelemetry(vector);
        checkin(req);
        assertNull(commands.state.getAndroidUserAppReports());
    }

    @Test
    public void scopedPermissionDeliveryRequiresTheSameReportAndRunningTarget() throws Exception {
        ObjectMapper json = new ObjectMapper();
        ObjectNode vector = (ObjectNode) json.readTree(new java.io.File("../proto/vectors/android-users.json"));
        JsonNode sample = json.readTree(new java.io.File("../proto/vectors/user-app-permissions.json"));
        ObjectNode user = (ObjectNode) vector.path("androidUsers").path("users").get(1);
        user.put("sessionState", "background").put("canManageApps", true);
        ObjectNode inventory = json.createObjectNode().put("serialNumber", 12);
        ObjectNode item = (ObjectNode) sample.get("scan").deepCopy();
        item.put("pkg", item.get("packageName").textValue());
        inventory.putArray("apps").add(item);
        commands.workApps = inventory.toString();
        ObjectNode report = (ObjectNode) sample.get("report");
        report.put("commandId", 20).put("reportedAt", System.currentTimeMillis()).set("revision", sample.path("set").get("revision"));
        commands.workPermissions = report.toString();
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(new AgentDeviceState());
        AgentCommand change = new AgentCommand();
        change.setRequiresCapability("device.androidUserAppPermissions");
        change.setAndroidUserApproved(true);
        change.setType("users.apps.permissions.set");
        change.setPayload(sample.get("set").toString());
        change.setId(123);
        change.setCreatedAt(System.currentTimeMillis());
        commands.pending = Collections.singletonList(change);
        req.setCapabilities(new AgentCapabilities(json.readTree("{\"device\":[\"androidUsers\",\"androidUserAppPermissions\"]}")));
        req.setTelemetry(vector.deepCopy());
        AgentCheckInResponse response = (AgentCheckInResponse) checkin(req).getData();
        assertEquals(1, response.getCommands().size());
        assertEquals(sample.get("set"), response.getCommands().get(0).getPayload());
        assertEquals(900, response.getCommands().get(0).getTtlSeconds().intValue());
        commands.workPermissions = report.put("revision", "changed").toString();
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        change.setType("users.apps.permissions.scan");
        change.setPayload(sample.get("scan").toString());
        user.put("sessionState", "stopped");
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        change.setType("apps.permissions");
        change.setRequiresCapability(null);
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        assertEquals(3, commands.refusals);
    }

    @Test
    public void scopedAppDeliveryRequiresCurrentCapabilitiesAndRejectsLegacyMisdirection() throws Exception {
        ObjectMapper json = new ObjectMapper();
        ObjectNode vector = (ObjectNode) json.readTree(new java.io.File("../proto/vectors/android-users.json"));
        JsonNode sample = json.readTree(new java.io.File("../proto/vectors/user-app-commands.json")).get("commands").get(2);
        ObjectNode user = (ObjectNode) vector.path("androidUsers").path("users").get(1);
        user.put("sessionState", "background").put("canManageApps", true);
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(new AgentDeviceState());
        AgentCommand change = new AgentCommand();
        change.setRequiresCapability("device.androidUserApps");
        change.setAndroidUserApproved(true);
        change.setType(sample.path("type").asText());
        change.setPayload(sample.get("payload").toString());
        change.setId(123);
        change.setCreatedAt(System.currentTimeMillis());
        commands.pending = Collections.singletonList(change);
        req.setCapabilities(new AgentCapabilities(json.readTree("{\"device\":[\"androidUsers\",\"androidUserApps\"]}")));
        req.setTelemetry(vector.deepCopy());
        AgentCheckInResponse response = (AgentCheckInResponse) checkin(req).getData();
        assertEquals(1, response.getCommands().size());
        com.hmdm.rest.json.agent.AgentCommand wire = response.getCommands().get(0);
        assertEquals(sample.get("payload"), wire.getPayload());
        assertEquals(900, wire.getTtlSeconds().intValue());
        assertEquals(change.getCreatedAt().longValue(), java.time.Instant.parse(wire.getIssuedAt()).toEpochMilli());
        user.put("sessionState", "stopped");
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        user.put("sessionState", "background");
        req.setCapabilities(new AgentCapabilities(json.readTree("{\"device\":[\"androidUsers\"]}")));
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        change.setType("app.uninstall");
        change.setRequiresCapability(null);
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        assertEquals(3, commands.refusals);
    }

    @Test
    public void backgroundWifiReportKeepsOnlyServerObservedHistoryOutsideStoredTelemetry() throws Exception {
        ObjectMapper json = new ObjectMapper();
        JsonNode vector = json.readTree(new java.io.File("../proto/vectors/wifi-telemetry-history.json"));
        AgentCheckInRequest req = new AgentCheckInRequest();
        AgentDeviceState state = new AgentDeviceState();
        state.setLocationServicesEnabled(true);
        req.setState(state);
        req.setTelemetry(json.createObjectNode().set("dynamic", vector.path("online").deepCopy()));
        checkin(req);

        ObjectNode background = vector.path("background").deepCopy();
        background.putObject("wifiLastObserved").put("ssid", "Spoofed");
        req.setTelemetry(json.createObjectNode().set("dynamic", background));
        checkin(req);

        JsonNode stored = json.readTree(commands.state.getTelemetry());
        assertFalse(stored.path("dynamic").has("wifiLastObserved"));
        assertFalse(stored.path("dynamic").has("wifiSsid"));
        commands.addWifiObservation(50, stored, true, System.currentTimeMillis());
        assertEquals("Office", stored.path("dynamic").path("wifiLastObserved").path("ssid").asText());
        assertEquals("Orange", stored.path("dynamic").path("cellularOperator").asText());

        state.setLocationServicesEnabled(false);
        checkin(req);
        JsonNode afterLocationOff = json.readTree(commands.state.getTelemetry());
        commands.addWifiObservation(50, afterLocationOff, true, System.currentTimeMillis());
        assertFalse(afterLocationOff.path("dynamic").has("wifiLastObserved"));
    }

    @Test
    public void userDeliveryRequiresTheCurrentReportAndBindsTheSerialAndTime() throws Exception {
        ObjectMapper json = new ObjectMapper();
        ObjectNode vector = (ObjectNode) json.readTree(new java.io.File("../proto/vectors/android-users.json"));
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(new AgentDeviceState());
        req.setCapabilities(new AgentCapabilities(json.readTree("{\"device\":[\"androidUsers\"]}")));
        AgentCommand change = new AgentCommand();
        change.setType(AndroidUsers.REMOVE);
        change.setAndroidUserApproved(true);
        change.setRequiresCapability(AndroidUsers.CAPABILITY);
        change.setPayload(vector.path("remove").toString());
        change.setId(123);
        change.setCreatedAt(System.currentTimeMillis());
        commands.pending = Collections.singletonList(change);
        ObjectNode inventory = (ObjectNode) vector.get("androidUsers");
        ObjectNode user = (ObjectNode) inventory.get("users").get(1);
        user.put("alias", "untrusted");
        req.setTelemetry(vector.deepCopy());
        AgentCheckInResponse response = (AgentCheckInResponse) checkin(req).getData();
        assertEquals(1, response.getCommands().size());
        com.hmdm.rest.json.agent.AgentCommand wire = response.getCommands().get(0);
        assertEquals(900, wire.getTtlSeconds().intValue());
        assertEquals(change.getCreatedAt().longValue(), java.time.Instant.parse(wire.getIssuedAt()).toEpochMilli());
        assertEquals(vector.get("remove"), wire.getPayload());
        assertTrue(commands.state.isAndroidUsersComplete());
        assertFalse(commands.state.getAndroidUsers().contains("untrusted"));
        assertFalse(commands.state.getTelemetry().contains("androidUsers"));
        req.setTelemetry(null);
        checkin(req);
        assertFalse(commands.state.isAndroidUsersComplete());
        user.put("canRemove", false);
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        user.put("canRemove", true);
        change.setPayload("{\"serialNumber\":12,\"confirmSerialNumber\":13}");
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        change.setPayload(vector.get("remove").toString());
        change.setRequiresCapability(null);
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        change.setRequiresCapability(AndroidUsers.CAPABILITY);
        change.setAndroidUserApproved(false);
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        change.setAndroidUserApproved(true);
        change.setCreatedAt(System.currentTimeMillis() - AndroidUsers.MAX_AGE);
        req.setTelemetry(vector.deepCopy());
        checkin(req);
        assertEquals(6, commands.refusals);
        user.put("serialNumber", 0).put("type", "owner");
        assertNull(AndroidUsers.snapshot(vector));
        user.put("serialNumber", 12).put("type", "secondary").put("sessionState", "foreground");
        assertNull(AndroidUsers.snapshot(vector));
        inventory.put("complete", false);
        assertNull(AndroidUsers.snapshot(vector));
    }

    private DeviceLocation checkInWithProvider(String provider) {
        ObjectNode tel = JsonNodeFactory.instance.objectNode();
        ObjectNode loc = tel.putObject("dynamic").putObject("location");
        loc.put("lat", 52.1);
        loc.put("lon", 4.3);
        loc.put("capturedAt", 1L);
        loc.set("provider", JsonNodeFactory.instance.textNode(provider));
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(new AgentDeviceState());
        req.setTelemetry(tel);

        assertEquals(Response.ResponseStatus.OK, checkin(req).getStatus());
        assertEquals(1, commands.locations.size());
        return commands.locations.get(0);
    }

    @Test
    public void dropsAProviderThatIsNotAPlainNameAndKeepsTheFix() {
        DeviceLocation row = checkInWithProvider("<img src=x onerror=alert(1)>");
        assertNull(row.getProvider());
        assertEquals(52.1, row.getLat(), 0.0);
        assertEquals(4.3, row.getLon(), 0.0);
        assertFalse(commands.telemetry, commands.telemetry.contains("provider"));
        assertTrue(commands.telemetry, commands.telemetry.contains("\"lat\":52.1"));
    }

    @Test
    public void keepsAPlainProviderName() {
        assertEquals("fused", checkInWithProvider("fused").getProvider());
        assertTrue(commands.telemetry, commands.telemetry.contains("\"provider\":\"fused\""));
    }

    @Test
    public void deferredLocationKeepsItsCaptureTimeWithoutAddingAHistoryPoint() throws Exception {
        checkInWithProvider("fused");
        ObjectNode tel = JsonNodeFactory.instance.objectNode();
        tel.putObject("dynamic").put("locationDeferred", true).put("batteryPct", 72);
        AgentCheckInRequest req = new AgentCheckInRequest();
        req.setState(new AgentDeviceState());
        req.setTelemetry(tel);
        assertEquals(Response.ResponseStatus.OK, checkin(req).getStatus());
        JsonNode dynamic = new ObjectMapper().readTree(commands.telemetry).path("dynamic");
        assertEquals(1L, dynamic.path("location").path("capturedAt").asLong());
        assertEquals(72, dynamic.path("batteryPct").asInt());
        assertEquals(1, commands.locations.size());

        data.locationPolicy = new com.hmdm.persistence.domain.DeviceLocationPolicy();
        data.locationPolicy.setReporting("off");
        req.setTelemetry(JsonNodeFactory.instance.objectNode().set("dynamic",
                JsonNodeFactory.instance.objectNode().put("locationDeferred", true)));
        assertEquals(Response.ResponseStatus.OK, checkin(req).getStatus());
        assertFalse(new ObjectMapper().readTree(commands.telemetry).path("dynamic").has("location"));
        assertEquals(1, commands.locations.size());
    }

    @Test
    public void dropsAnOverlongProviderButStillStoresTheRow() {
        String longName = "abcdefghijklmnopqrstuvwxyz0123456";
        assertEquals(33, longName.length());
        DeviceLocation row = checkInWithProvider(longName);
        assertNull(row.getProvider());
        assertEquals(52.1, row.getLat(), 0.0);
        assertFalse(commands.telemetry, commands.telemetry.contains("provider"));
    }

    @Test
    public void reportedImeisAreTheFirstFourPrintableStrings() {
        // The update that added device_state.reportedImeis applies the same rules to stored telemetry.
        ObjectNode tel = JsonNodeFactory.instance.objectNode();
        tel.putObject("identity").putArray("imei").add("359881234567890").add(359889876543210L).addNull().add("")
                .add("with space").add("a\0b").add("123456789012345678901234567890123").add("A0000012345678")
                .add("2").add("3").add("4");
        assertEquals(Arrays.asList("359881234567890", "A0000012345678", "2", "3"),
                Arrays.asList(AgentResource.reportedImeis(tel)));
    }

    @Test
    public void noReportedImeisIsNull() {
        JsonNodeFactory nodes = JsonNodeFactory.instance;
        assertNull(AgentResource.reportedImeis(null));
        assertNull(AgentResource.reportedImeis(nodes.objectNode()));
        assertNull(AgentResource.reportedImeis(nodes.arrayNode()));
        ObjectNode tel = nodes.objectNode();
        tel.putObject("identity").put("imei", "359881234567890");
        assertNull(AgentResource.reportedImeis(tel));
        tel.putObject("identity").putArray("imei");
        assertNull(AgentResource.reportedImeis(tel));
        tel.putObject("identity").putArray("imei").add(" ");
        assertNull(AgentResource.reportedImeis(tel));
    }
}
