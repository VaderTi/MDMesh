package com.hmdm.rest.resource.support;

import com.hmdm.event.ConfigurationUpdatedEvent;
import com.hmdm.event.EventListener;
import com.hmdm.event.EventType;
import com.hmdm.notification.AgentWakeHub;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.util.ExecutorRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

/**
 * Configuration saved → nudge its agent-v1 devices to check in now. Reconciliation itself (config.apply, and an
 * app.install for each app the configuration gained) happens in the check-in (single code path); this only shortens
 * the wait until the next regular check-in. Space out these wakes across configurations so a fleet-wide
 * edit doesn't make every connected agent check in at once.
 */
public class AgentConfigUpdatedListener implements EventListener<ConfigurationUpdatedEvent> {
    private static final Logger logger = LoggerFactory.getLogger(AgentConfigUpdatedListener.class);
    private final IntFunction<List<String>> connectedDevices;
    private final Consumer<String> wake;
    private final BiConsumer<Runnable, Long> schedule;

    // Confined to the single scheduler thread, including event intake. Each configuration takes one turn.
    private final Map<Integer, Iterator<String>> paused = new HashMap<>();
    private final Map<Integer, Integer> pending = new HashMap<>();
    private final Map<Integer, Iterator<String>> ready = new LinkedHashMap<>();
    private boolean sending;
    private static final long SPACING_MS = 1000L / 25;

    /**
     * {@code ConfigurationDAO.updateConfiguration} fires the event INSIDE its {@code @Transactional} method and
     * {@code EventService} dispatches asynchronously, so an immediate wake could make a device check in before
     * the configuration row is committed — it would then reconcile against the OLD revision and sit at the
     * 15-min floor. Delaying the wake by a short fixed interval lets the commit land first. Best-effort: a missed
     * wake only costs latency, never correctness (the next regular check-in reconciles).
     */
    static final long WAKE_DELAY_MS = 1500L;

    public AgentConfigUpdatedListener(AgentCommandDAO commandDAO, AgentWakeHub wakeHub) {
        this(id -> commandDAO.listDeviceNumbersByConfigurationId(id).stream()
                .filter(wakeHub::isOnline).collect(Collectors.toList()),
                number -> wakeHub.wake(number, "commands"), scheduler());
    }

    private static BiConsumer<Runnable, Long> scheduler() {
        ScheduledExecutorService executor = ExecutorRegistry.register(Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agent-config-wake");
            t.setDaemon(true);
            return t;
        }));
        return (task, millis) -> executor.schedule(task, millis, TimeUnit.MILLISECONDS);
    }

    AgentConfigUpdatedListener(IntFunction<List<String>> connectedDevices, Consumer<String> wake,
                               BiConsumer<Runnable, Long> schedule) {
        this.connectedDevices = connectedDevices;
        this.wake = wake;
        this.schedule = schedule;
    }

    @Override
    public void onEvent(ConfigurationUpdatedEvent event) {
        try {
            schedule.accept(() -> changed(event.getConfigurationId()), 0L);
        } catch (Exception e) {
            // e.g. RejectedExecutionException during shutdown — never propagate into the event bus.
            logger.warn("could not schedule wake after configuration {} update", event.getConfigurationId(), e);
        }
    }

    private void changed(int id) {
        Iterator<String> remaining = ready.remove(id);
        if (remaining != null) paused.put(id, remaining);
        // Bound the debounce even if an operator keeps saving. Always schedule a trailing refresh.
        int generation = pending.merge(id, 1, Integer::sum);
        // Only the first two saves need timers. The second timer flushes even during continuous edits.
        if (generation <= 2) schedule.accept(() -> {
            int latest = pending.get(id);
            if (generation == 1 && latest > 1) return;
            pending.remove(id);
            load(id);
            if (latest > generation) changed(id);
        }, WAKE_DELAY_MS);
    }

    private void load(int id) {
        Iterator<String> remaining = paused.remove(id);
        if (remaining == null) remaining = ready.remove(id);
        try {
            LinkedHashSet<String> devices = new LinkedHashSet<>(connectedDevices.apply(id));
            if (devices.isEmpty()) return;
            // Keep unsent members ahead of devices already notified on the previous revision.
            LinkedHashSet<String> ordered = new LinkedHashSet<>();
            if (remaining != null) remaining.forEachRemaining(ordered::add);
            ordered.retainAll(devices);
            ordered.addAll(devices);
            ready.put(id, ordered.iterator());
            if (!sending) {
                sending = true;
                sendNext();
            }
        } catch (Exception e) {
            logger.warn("wake after configuration {} update failed", id, e);
        }
    }

    private void sendNext() {
        if (ready.isEmpty()) {
            sending = false;
            return;
        }
        Integer id = ready.keySet().iterator().next();
        Iterator<String> devices = ready.remove(id);
        String number = devices.next();
        if (devices.hasNext()) ready.put(id, devices);
        try {
            wake.accept(number);
        } catch (RuntimeException e) {
            logger.warn("wake after configuration {} update failed", id, e);
        }
        // Even after the last wake: another configuration can become ready inside this interval.
        schedule.accept(this::sendNext, SPACING_MS);
    }

    @Override
    public EventType getSupportedEventType() { return EventType.CONFIGURATION_UPDATED; }
}
