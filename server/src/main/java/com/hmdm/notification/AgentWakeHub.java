/*
 * Live agent sessions, wake signals and negotiated lightweight exchanges.
 */
package com.hmdm.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.json.agent.AgentCheckInRequest;
import com.hmdm.rest.resource.AgentResource;
import com.hmdm.rest.json.agent.AgentCheckInResponse;
import com.hmdm.util.CryptoUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.stream.Collectors;
import javax.inject.Named;
import javax.inject.Provider;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.websocket.Session;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Registry of live agent WebSocket sessions (one per device number) plus the wake fan-out.
 *
 * <p>Wakes only hint at work. An opted-in agent can also pull a batch on its authenticated socket. The frames are
 * pinned by {@code proto/vectors/wake-signal.json}, which the agent's tests read too.
 * Sessions are authenticated at connect via that same per-device secret (see {@link #validate}).</p>
 *
 * <p>A wake sent while the device has no socket is dropped, so {@link #register} replays it: a socket that registers
 * while the device has pending commands gets one {@code commands} wake at once, instead of the device waiting for its
 * floor check-in.</p>
 *
 * <p>Reached from the container-managed {@code AgentWakeEndpoint} via {@link #INSTANCE} (JSR-356
 * endpoints aren't Guice-instantiated); the hub is an eager singleton so {@code INSTANCE} is set at
 * boot, before any device can connect.</p>
 */
@Singleton
public class AgentWakeHub {

    private static final Logger log = LoggerFactory.getLogger(AgentWakeHub.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Static bridge for the container-created WebSocket endpoint. Set in the constructor. */
    public static volatile AgentWakeHub INSTANCE;

    private final AgentCommandDAO commandDAO;
    private final Provider<AgentResource> resource;
    private final String deviceAllowlist;

    /** Only the last reply on this very socket can be acknowledged. No command payload is retained. */
    private static final String DELIVERY = "mdm.socket.delivery";

    private static final class Delivery {
        final String receipt;
        final List<String> ids;

        Delivery(long id, AgentCheckInResponse data) {
            receipt = "received:" + id;
            ids = data.getCommands().stream().filter(cmd -> AgentCommandDAO.repeatableOnSocket(cmd.getType()))
                    .map(com.hmdm.rest.json.agent.AgentCommand::getCommandId).collect(Collectors.toList());
        }
    }

    public void received(String number, Session socket, String secret, String text) {
        Delivery delivery = (Delivery) socket.getUserProperties().get(DELIVERY);
        if (delivery == null || !delivery.receipt.equals(text) || sessions.get(number) != socket
                || !validate(number, secret)) return;
        if (!delivery.ids.isEmpty()) commandDAO.confirmSocket(number, delivery.ids);
        socket.getUserProperties().remove(DELIVERY);
    }

    // A WebSocket callback has no servlet request to evaluate the public API address policy against.
    public boolean supportsExchange() {
        return resource != null && "".equals(deviceAllowlist);
    }

    /** Per-session text callbacks are serial. Never retain a batch or create an unbounded async send queue. */
    public String exchange(String number, Session socket, String secret, String text) {
        if (!supportsExchange() || sessions.get(number) != socket || !socket.isOpen()) return null;
        try {
            com.fasterxml.jackson.databind.JsonNode frame = JSON.readTree(text);
            long id = frame.path("sync").asLong(0);
            if (id <= 0 || !frame.path("request").isObject()) return null;
            AgentCheckInRequest request = JSON.treeToValue(frame.get("request"), AgentCheckInRequest.class);
            if (!number.equals(request.getDeviceId()) || request.getTelemetry() != null || secret == null) return null;
            Response reply;
            boolean progress = frame.path("progress").asBoolean(false);
            if (progress) {
                // Reports during an install must never claim commands or expire the current configuration.
                if (request.getResults() == null || request.getResults().size() != 1) return null;
                reply = resource.get().configProgress("Bearer " + secret, request);
            } else {
                if (!Boolean.TRUE.equals(request.getTelemetryDeferred())) return null;
                reply = resource.get().socketCheckin(number, secret, request);
            }
            if (sessions.get(number) != socket) return null;
            ObjectNode response = JSON.createObjectNode().put("sync", id);
            response.set("response", JSON.valueToTree(reply));
            // Progress may interleave with a receipt. It never replaces a command batch.
            if (!progress) socket.getUserProperties().remove(DELIVERY);
            if (!progress && reply.getData() instanceof AgentCheckInResponse) {
                AgentCheckInResponse data = (AgentCheckInResponse) reply.getData();
                if (Boolean.TRUE.equals(data.getSocketDelivery())) {
                    socket.getUserProperties().put(DELIVERY, new Delivery(id, data));
                }
            }
            String encoded = JSON.writeValueAsString(response);
            return encoded.length() <= 262144 ? encoded : null;
        } catch (Exception e) {
            log.warn("Socket exchange failed for {} ({})", number, e.getClass().getSimpleName());
            return null;
        }
    }
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> outstanding = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();
    private final ScheduledExecutorService retries = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mdmesh-users-wake");
        t.setDaemon(true);
        return t;
    });

    public void stop() {
        retries.shutdownNow();
        outstanding.clear();
    }

    /** Only an active socket can acknowledge its own latest hint. This never updates command status. */
    public void receipt(String number, Session socket, String text) {
        Long id = outstanding.get(number);
        if (id != null && sessions.get(number) == socket && ("ack:" + id).equals(text)
                && outstanding.remove(number, id)) {
            log.debug("Users wake {} acknowledged for {}", id, number);
        }
    }

    void schedule(Runnable retry, int seconds) {
        retries.schedule(retry, seconds, TimeUnit.SECONDS);
    }

    private void retry(String number, Session socket, Long id, String frame, int attempt) {
        if (!id.equals(outstanding.get(number))) return;
        boolean again = false;
        try {
            if (sessions.get(number) != socket || !socket.isOpen() || !commandDAO.hasPending(number)) return;
            if (!id.equals(outstanding.get(number))) return;
            log.debug("Retry {} of Users wake {} for {}", attempt, id, number);
            send(socket, number, frame);
            if (attempt == 1) {
                schedule(() -> retry(number, socket, id, frame, 2), 8);
                again = true;
            }
        } catch (Exception e) {
            log.warn("Users wake retry failed for {}", number, e);
        } finally {
            if (!again) outstanding.remove(number, id);
        }
    }

    /** Tomcat allows one active text write per socket. Greetings, wakes and replies share this queue. */
    public void send(Session socket, String number, String frame) {
        send(socket, number, frame, false);
    }

    private void send(Session socket, String number, String frame, boolean wakeHint) {
        Writer writer = (Writer) socket.getUserProperties().computeIfAbsent(Writer.class.getName(),
                key -> new Writer(socket, number));
        writer.offer(frame, wakeHint);
    }

    private static final class Writer {
        private static final int MAX_PENDING = 16;
        private final Session socket;
        private final String number;
        private final java.util.Deque<String> frames = new java.util.ArrayDeque<>();
        private boolean stopped;

        Writer(Session socket, String number) {
            this.socket = socket;
            this.number = number;
        }

        void offer(String frame, boolean wakeHint) {
            boolean overflow;
            synchronized (this) {
                if (stopped) return;
                // The in-flight wake may already have triggered a pull. Keep one follow-up, even
                // when the write callback is late, but collapse identical queued hints in a burst.
                if (wakeHint && frames.size() > 1 && frame.equals(frames.peekLast())) return;
                overflow = frames.size() >= MAX_PENDING;
                if (overflow) stopped = true;
                else {
                    frames.addLast(frame);
                    if (frames.size() > 1) return;
                }
            }
            if (overflow) close();
            else write(frame);
        }

        private void write(String frame) {
            try {
                socket.getAsyncRemote().sendText(frame, result -> {
                    if (!result.isOK()) {
                        close();
                        return;
                    }
                    String next;
                    synchronized (this) {
                        if (stopped) return;
                        frames.removeFirst();
                        next = frames.peekFirst();
                    }
                    if (next != null) write(next);
                });
            } catch (RuntimeException e) {
                close();
            }
        }

        private void close() {
            synchronized (this) {
                stopped = true;
                frames.clear();
            }
            log.warn("Closing slow or failed agent channel for {}", number);
            try {
                socket.close(new javax.websocket.CloseReason(
                        javax.websocket.CloseReason.CloseCodes.UNEXPECTED_CONDITION, "send failed"));
            } catch (java.io.IOException | IllegalStateException ignored) {
                // Already disconnected. The next check-in reconciles pending work.
            }
        }
    }

    public AgentWakeHub(AgentCommandDAO commandDAO) {
        this(commandDAO, null, null);
    }

    @Inject
    public AgentWakeHub(AgentCommandDAO commandDAO, Provider<AgentResource> provider,
                        @Named("device.allowed.address") String allowlist) {
        this.resource = provider;
        this.deviceAllowlist = allowlist;
        this.commandDAO = commandDAO;
        INSTANCE = this;
    }

    /** Constant-time check of the presented secret against the stored per-device SHA-256 hash. */
    public boolean validate(String deviceNumber, String secret) {
        if (deviceNumber == null || secret == null) {
            return false;
        }
        String expectedHash = commandDAO.getDeviceSecretHash(deviceNumber);
        return expectedHash != null
                && CryptoUtil.constantTimeEquals(CryptoUtil.getSHA256String(secret), expectedHash);
    }

    public void register(String deviceNumber, Session session) {
        // The greeting may already have failed. Never evict a live channel for a closed one.
        if (!session.isOpen()) return;
        Session previous = sessions.put(deviceNumber, session);
        if (previous != null && previous != session && previous.isOpen()) {
            try { previous.close(); } catch (Exception ignored) { }
        }
        log.debug("Agent wake socket registered for {}", deviceNumber);

        // A wake may have been queued while the device was temporarily offline.
        // On reconnect, immediately wake the agent when commands are still pending.
        // Not capability-gated: a pending command the device can't run (check-in withholds it) wakes the device on
        // every reconnect until the check-in's lazy expiry drops it (60 min). Bounded and accepted.
        // Best-effort: this runs inside AgentWakeEndpoint.onOpen, and an exception escaping it makes
        // Tomcat close the socket that just authenticated. The floor check-in still picks the commands up.
        try {
            if (commandDAO.hasPendingOrUnconfirmed(deviceNumber) && sessions.get(deviceNumber) == session) {
                log.debug("Pending commands found after wake socket registration for {}", deviceNumber);
                wake(deviceNumber, "commands");
            }
        } catch (Exception e) {
            log.warn("Pending-commands check on wake socket registration failed for {}: {}",
                    deviceNumber, e.getMessage());
        }
    }

    public void unregister(String deviceNumber, Session session) {
        sessions.remove(deviceNumber, session);
    }

    public boolean isOnline(String deviceNumber) {
        Session s = sessions.get(deviceNumber);
        return s != null && s.isOpen();
    }

    /**
     * Send a wake-only signal to the device if connected. No-op when offline: the {@link #register} replay (or, failing
     * that, the floor check-in) picks the commands up once the device is back.
     */
    public void wake(String deviceNumber, String wakeKind) {
        Session s = sessions.get(deviceNumber);
        if (s == null || !s.isOpen()) {
            return;
        }
        ObjectNode message = JSON.createObjectNode();
        if ("interactive".equals(wakeKind)) {
            message.put("wake", "interactive").put("ttlSec", 120);
        } else {
            message.put("wake", "fullSync".equals(wakeKind) ? "fullSync" : "commands");
        }
        try {
            if ("users".equals(wakeKind)) {
                Long id = sequence.incrementAndGet();
                String frame = JSON.writeValueAsString(message.put("wakeId", id.longValue()));
                outstanding.put(deviceNumber, id);
                schedule(() -> retry(deviceNumber, s, id, frame, 1), 4);
                log.debug("Sending Users wake {} for {}", id, deviceNumber);
                send(s, deviceNumber, frame);
            } else {
                send(s, deviceNumber, JSON.writeValueAsString(message), true);
            }
        } catch (Exception e) {
            log.warn("Agent wake send failed for {}: {}", deviceNumber, e.getMessage());
        }
    }
}
