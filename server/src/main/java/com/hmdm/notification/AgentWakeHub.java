/*
 * MDMesh agent wake hub: holds live device WebSocket sessions and fans out wake-only signals.
 */
package com.hmdm.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.util.CryptoUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
 * <p>The wake payload is signal-only ({@code {"wake":"commands"}}) — never a command — so a leaked
 * connection reveals nothing; the device still authenticates its actual sync with its bearer secret. The frames are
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

    private void send(Session socket, String number, String frame) {
        socket.getAsyncRemote().sendText(frame, result -> {
            if (!result.isOK()) log.warn("Wake send failed for {}", number, result.getException());
        });
    }

    @Inject
    public AgentWakeHub(AgentCommandDAO commandDAO) {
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
            if (commandDAO.hasPending(deviceNumber)) {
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
            message.put("wake", "commands");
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
                send(s, deviceNumber, JSON.writeValueAsString(message));
            }
        } catch (Exception e) {
            log.warn("Agent wake send failed for {}: {}", deviceNumber, e.getMessage());
        }
    }
}
