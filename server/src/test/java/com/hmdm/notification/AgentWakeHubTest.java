package com.hmdm.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.testsupport.LogCapture;
import com.hmdm.rest.AgentWakeEndpoint;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.json.agent.AgentCheckInRequest;
import com.hmdm.rest.json.agent.AgentCheckInResponse;
import com.hmdm.rest.resource.AgentResource;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import javax.websocket.RemoteEndpoint;
import javax.websocket.Session;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pins the wake replay in {@link AgentWakeHub#register}: a socket that registers while commands are pending gets one
 * {@code {"wake":"commands"}} at once (a wake sent while the device was offline was dropped), one with nothing pending
 * gets nothing, and a failing pending-commands read never escapes. If it escaped {@code AgentWakeEndpoint.onOpen},
 * Tomcat would close the socket that had just authenticated. The DAO and the session are hand-made fakes (the
 * {@link Proxy} pattern PluginDiscoveryTest uses), so no database or container is needed. The frames are the shared
 * {@code proto/vectors/wake-signal.json}, which the agent's WakeSignalTest reads too.
 */
public class AgentWakeHubTest {

    private static final String DEVICE = "dev-1";

    private final List<String> sent = new ArrayList<>();
    private final List<Runnable> retries = new ArrayList<>();

    private AgentWakeHub tracked(boolean pending) {
        return new AgentWakeHub(dao(pending)) {
            @Override void schedule(Runnable retry, int seconds) {
                retries.add(retry);
            }
        };
    }

    @Test
    public void onlyTheCurrentSessionAndMatchingIdCanStopRetries() throws IOException {
        AgentWakeHub hub = tracked(true);
        Session socket = session();
        hub.register(DEVICE, socket);
        sent.clear();
        hub.wake(DEVICE, "users");
        JsonNode frame = vector().get("tracked");
        assertEquals(frame.get("text").asText(), sent.get(0));
        hub.receipt(DEVICE, session(), frame.get("receipt").asText());
        hub.receipt(DEVICE, socket, "ack:2");
        retries.remove(0).run();
        assertEquals(2, sent.size());
        hub.receipt(DEVICE, socket, frame.get("receipt").asText());
        retries.remove(0).run();
        assertEquals(2, sent.size());
        assertTrue(retries.isEmpty());
    }

    @Test
    public void missingReceiptRetriesTwiceOnlyWhilePending() {
        for (boolean pending : new boolean[]{true, false}) {
            AgentWakeHub hub = tracked(pending);
            hub.register(DEVICE, session());
            sent.clear();
            hub.wake(DEVICE, "users");
            retries.remove(0).run();
            if (pending) retries.remove(0).run();
            assertTrue(retries.isEmpty());
            assertEquals(Collections.nCopies(pending ? 3 : 1, sent.get(0)), sent);
        }
    }
    @Test
    public void negotiatedPullRequiresCurrentSocketAndBoundDeviceAndHonoursAddressPolicy() throws IOException {
        Session socket = session();
        JsonNode vector = vector().get("exchange");
        String pull = vector.get("pull").toString();
        com.hmdm.rest.resource.AgentResource resource = new com.hmdm.rest.resource.AgentResource() {
            @Override public com.hmdm.rest.json.Response socketCheckin(String number, String secret,
                    com.hmdm.rest.json.agent.AgentCheckInRequest request) {
                assertEquals(DEVICE, number);
                assertEquals(DEVICE, request.getDeviceId());
                assertEquals("secret", secret);
                return com.hmdm.rest.json.Response.OK(vector.path("reply").path("response").path("data"));
            }
        };
        AgentWakeHub hub = new AgentWakeHub(dao(false), () -> resource, "127.0.0.1");
        hub.register(DEVICE, socket);
        assertFalse(hub.supportsExchange());
        assertEquals(null, hub.exchange(DEVICE, socket, "secret", pull));
        hub = new AgentWakeHub(dao(false), () -> resource, "");
        hub.register(DEVICE, socket);
        assertEquals(null, hub.exchange(DEVICE, session(), "secret", pull));
        assertEquals(null, hub.exchange(DEVICE, socket, "secret", pull.replace(DEVICE, "dev-2")));
        assertEquals(null, hub.exchange(DEVICE, socket, "secret", pull.replace("true", "false")));
        JsonNode reply = new ObjectMapper().readTree(hub.exchange(DEVICE, socket, "secret", pull));
        assertEquals(vector.path("reply").path("sync"), reply.path("sync"));
        assertEquals(vector.path("reply").path("response").path("data"), reply.path("response").path("data"));
        assertEquals("OK", reply.path("response").path("status").asText());
    }

    @Test
    public void progressCanOnlyUseTheBoundDevicesProgressEndpoint() throws IOException {
        AgentResource resource = new AgentResource() {
            @Override public Response configProgress(String authorization, AgentCheckInRequest request) {
                assertEquals("Bearer secret", authorization);
                assertEquals(DEVICE, request.getDeviceId());
                assertEquals("9-1", request.getResults().get(0).getCommandId());
                return Response.OK();
            }
            @Override public Response socketCheckin(String number, String secret, AgentCheckInRequest request) {
                throw new AssertionError("progress claimed work");
            }
        };
        AgentWakeHub hub = new AgentWakeHub(dao(false), () -> resource, "");
        Session socket = session();
        hub.register(DEVICE, socket);
        String progress = vector().path("exchange").path("progress").toString();
        assertEquals(null, hub.exchange(DEVICE, socket, "secret", progress.replace(DEVICE, "someone")));
        JsonNode reply = new ObjectMapper().readTree(hub.exchange(DEVICE, socket, "secret", progress));
        assertEquals("OK", reply.path("response").path("status").asText());
    }

    /** Exercise the real frame codec and session registry. Database calls and network IO are test doubles. */
    @Test
    public void fleetReconnectAndReceiptsStayBoundToEachSession() throws Exception {
        JsonNode vector = vector().get("exchange");
        String receipt = vector.get("receipt").asText();
        String pull = vector.get("pull").toString();
        String progress = vector.get("progress").toString();
        Map<String, List<String>> confirmed = new ConcurrentHashMap<>();
        AgentCommandDAO dao = new AgentCommandDAO(null, null, null, null) {
            @Override public boolean hasPendingOrUnconfirmed(String number) { return false; }
            @Override public void confirmSocket(String number, List<String> ids) {
                assertEquals(null, confirmed.put(number, ids));
            }
        };
        AgentResource resource = new AgentResource() {
            @Override public Response configProgress(String authorization, AgentCheckInRequest request) {
                return Response.OK();
            }
            @Override public Response socketCheckin(String number, String secret, AgentCheckInRequest request) {
                assertEquals(number, request.getDeviceId());
                com.hmdm.rest.json.agent.AgentCommand cmd = new com.hmdm.rest.json.agent.AgentCommand();
                cmd.setType("device.lock");
                cmd.setCommandId(number + "-1");
                AgentCheckInResponse data = new AgentCheckInResponse(Collections.singletonList(cmd));
                data.setSocketDelivery(true);
                return Response.OK(data);
            }
        };
        AgentWakeHub hub = new AgentWakeHub(dao, () -> resource, "") {
            @Override public boolean validate(String number, String secret) { return number.equals(secret); }
        };
        ExecutorService workers = Executors.newFixedThreadPool(16);
        try {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 1; i <= 1000; i++) {
                String number = Integer.toString(i);
                Session socket = session();
                hub.register(number, socket);
                tasks.add(workers.submit(() -> {
                    String text = pull.replace(DEVICE, number);
                    assertTrue(hub.exchange(number, socket, number, text).contains(number + "-1"));
                    assertTrue(hub.exchange(number, socket, number, progress.replace(DEVICE, number)).contains("OK"));
                    hub.received(number, socket, "bad", receipt);
                    hub.received(number, socket, number, "received:999");
                    assertFalse(confirmed.containsKey(number));
                    hub.received(number, socket, number, receipt);
                    hub.received(number, socket, number, receipt);
                    assertEquals(Collections.singletonList(number + "-1"), confirmed.get(number));
                    Session next = session();
                    hub.register(number, next);
                    assertFalse(socket.isOpen());
                    hub.unregister(number, socket);
                    assertTrue(hub.isOnline(number));
                    assertEquals(null, hub.exchange(number, socket, number, text));
                }));
            }
            for (Future<?> task : tasks) task.get();
            assertEquals(1000, confirmed.size());
        } finally {
            workers.shutdownNow();
            hub.stop();
        }
    }

    private final List<javax.websocket.SendHandler> writes = new ArrayList<>();
    private boolean slow;

    @Test
    public void repeatedHintsKeepOneFollowUpAndDoNotCrowdOutTheReply() throws IOException {
        slow = true;
        AgentWakeHub hub = new AgentWakeHub(dao(false));
        Session socket = session();
        hub.register(DEVICE, socket);
        for (int i = 0; i < 1000; i++) hub.wake(DEVICE, "commands");
        hub.send(socket, DEVICE, "reply");
        assertTrue(socket.isOpen());
        assertEquals(1, sent.size());
        while (!writes.isEmpty()) writes.remove(0).onResult(new javax.websocket.SendResult());
        assertEquals(java.util.Arrays.asList(frame("commands"), frame("commands"), "reply"), sent);
    }

    @Test
    public void failedChannelCannotDisplaceLiveSessionAndCallbackErrorsForceReconnect() throws IOException {
        AgentWakeHub hub = new AgentWakeHub(dao(false));
        Session live = session();
        hub.register(DEVICE, live);
        Session failed = session();
        failed.close();
        hub.register(DEVICE, failed);
        assertTrue(hub.isOnline(DEVICE));
        new AgentWakeEndpoint().onError(live, DEVICE, new IllegalStateException("callback failure"));
        assertFalse(live.isOpen());
        assertFalse(hub.isOnline(DEVICE));
    }

    @Test
    public void simultaneousWritesWaitForCompletionAndSlowSocketsAreBounded() {
        slow = true;
        AgentWakeHub hub = new AgentWakeHub(dao(false));
        Session socket = session();
        hub.register(DEVICE, socket);
        hub.send(socket, DEVICE, "hello");
        hub.wake(DEVICE, "commands");
        hub.send(socket, DEVICE, "reply");
        assertEquals(Collections.singletonList("hello"), sent);
        writes.remove(0).onResult(new javax.websocket.SendResult());
        assertEquals(2, sent.size());
        writes.remove(0).onResult(new javax.websocket.SendResult());
        assertEquals("reply", sent.get(2));
        for (int i = 0; i < 16; i++) hub.send(socket, DEVICE, "queued");
        assertFalse(socket.isOpen());
        writes.remove(0).onResult(new javax.websocket.SendResult());
        assertEquals(3, sent.size());
    }

    private LogCapture log;

    @Before
    public void captureLog() {
        log = LogCapture.of(AgentWakeHub.class);
    }

    @After
    public void releaseLog() {
        log.close();
    }

    /** An open session that records what is sent on it and whether it was closed. */
    private Session session() {
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.Map<String, Object> properties = new java.util.HashMap<>();
        RemoteEndpoint.Async async = (RemoteEndpoint.Async) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{RemoteEndpoint.Async.class},
                (proxy, method, args) -> {
                    if ("sendText".equals(method.getName())) {
                        sent.add((String) args[0]);
                        javax.websocket.SendHandler callback = (javax.websocket.SendHandler) args[1];
                        if (slow) writes.add(callback);
                        else callback.onResult(new javax.websocket.SendResult());
                    }
                    return null;
                });
        return (Session) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{Session.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "equals": return proxy == args[0];
                        case "hashCode": return System.identityHashCode(proxy);
                        case "getUserProperties": return properties;
                        case "isOpen":
                            return !closed.get();
                        case "getAsyncRemote":
                            return async;
                        case "close":
                            closed.set(true);
                            return null;
                        default:
                            return null;
                    }
                });
    }

    /**
     * A DAO whose existence check answers {@code pending}, or throws when {@code pending} is null. The full
     * {@code listPending} read (every row with its payload) must not be used for the check.
     */
    private static AgentCommandDAO dao(Boolean pending) {
        return new AgentCommandDAO(null, null, null, null) {
            @Override
            public boolean hasPendingOrUnconfirmed(String deviceNumber) {
                return hasPending(deviceNumber);
            }

            @Override
            public boolean hasPending(String deviceNumber) {
                if (pending == null) {
                    throw new IllegalStateException("database unavailable");
                }
                return pending;
            }

            @Override
            public List<AgentCommand> listPending(String deviceNumber) {
                throw new AssertionError("register must use hasPending, not listPending");
            }
        };
    }

    private static JsonNode vector() throws IOException {
        String path = "proto/vectors/wake-signal.json";
        for (File dir = new File(System.getProperty("basedir", ".")).getAbsoluteFile(); dir != null;
             dir = dir.getParentFile()) {
            if (new File(dir, path).isFile()) {
                return new ObjectMapper().readTree(new File(dir, path));
            }
        }
        throw new AssertionError(path + " not found above " + System.getProperty("basedir", "."));
    }

    /** The vector's frame for a wake kind. */
    private static String frame(String kind) throws IOException {
        for (JsonNode m : vector().get("messages")) {
            if (kind.equals(m.get("kind").asText())) {
                return m.get("text").asText();
            }
        }
        throw new AssertionError("no " + kind + " message in the vector");
    }

    @Test
    public void wakeSendsEachVectorFrameByteForByte() throws IOException {
        AgentWakeHub hub = new AgentWakeHub(dao(false));
        hub.register(DEVICE, session());
        JsonNode messages = vector().get("messages");
        assertTrue("the vector has messages", messages.size() > 0);

        for (JsonNode m : messages) {
            sent.clear();
            hub.wake(DEVICE, m.get("kind").asText());
            assertEquals(Collections.singletonList(m.get("text").asText()), sent);
        }
    }

    @Test
    public void reconnectWakesAnUnconfirmedDeliveryEvenWithNoPendingRows() throws IOException {
        AgentCommandDAO dao = new AgentCommandDAO(null, null, null, null) {
            @Override public boolean hasPending(String number) { return false; }
            @Override public boolean hasPendingOrUnconfirmed(String number) { return true; }
        };
        AgentWakeHub hub = new AgentWakeHub(dao);
        hub.register(DEVICE, session());
        assertEquals(Collections.singletonList(frame("commands")), sent);
    }

    @Test
    public void registerWithPendingCommandsSendsOneCommandsWake() throws IOException {
        AgentWakeHub hub = new AgentWakeHub(dao(true));

        hub.register(DEVICE, session());

        assertEquals(Collections.singletonList(frame("commands")), sent);
        assertTrue(hub.isOnline(DEVICE));
    }

    @Test
    public void registerWithNothingPendingSendsNothing() {
        AgentWakeHub hub = new AgentWakeHub(dao(false));

        hub.register(DEVICE, session());

        assertTrue("unexpected wake: " + sent, sent.isEmpty());
        assertTrue(hub.isOnline(DEVICE));
    }

    @Test
    public void failingPendingCheckKeepsTheSessionAndLogsAWarning() {
        AgentWakeHub hub = new AgentWakeHub(dao(null));

        hub.register(DEVICE, session());

        assertTrue("the device is no longer registered", hub.isOnline(DEVICE));
        assertTrue("unexpected wake: " + sent, sent.isEmpty());
        assertEquals("warnings logged", 1, log.warnings().size());
    }
}
