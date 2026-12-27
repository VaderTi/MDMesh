package com.hmdm.rest.resource.support;

import com.hmdm.event.ConfigurationUpdatedEvent;
import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class AgentConfigUpdatedListenerTest {
    private long now;
    private final TreeMap<Long, Queue<Runnable>> tasks = new TreeMap<>();
    private final Map<Integer, List<String>> members = new HashMap<>();
    private final List<Integer> reads = new ArrayList<>();
    private final List<String> sent = new ArrayList<>();
    private final List<Long> times = new ArrayList<>();
    private final AgentConfigUpdatedListener listener = new AgentConfigUpdatedListener(id -> {
        reads.add(id);
        return members.get(id);
    }, number -> {
        times.add(now);
        sent.add(number);
        if ("broken".equals(number)) throw new IllegalStateException("closed session");
    }, (task, millis) -> tasks.computeIfAbsent(now + millis, t -> new ArrayDeque<>()).add(task));

    private void advance(long until) {
        while (!tasks.isEmpty() && tasks.firstKey() <= until) {
            now = tasks.firstKey();
            Queue<Runnable> due = tasks.get(now);
            Runnable task = due.remove();
            if (due.isEmpty()) tasks.remove(now);
            task.run();
        }
        now = until;
    }

    @Test
    public void thousandDevicesShareOneRateLimitAcrossConfigurations() {
        for (int id = 0; id < 10; id++) {
            members.put(id, IntStream.range(id * 100, id * 100 + 100)
                    .mapToObj(Integer::toString).collect(Collectors.toList()));
            listener.onEvent(new ConfigurationUpdatedEvent(id));
        }
        advance(42_000);
        assertTrue(tasks.isEmpty());
        assertEquals(1000, sent.size());
        assertEquals(1000, new HashSet<>(sent).size());
        assertTrue(sent.indexOf("900") < 12);
        for (int i = 1; i < times.size(); i++) {
            assertTrue(times.get(i) - times.get(i - 1) >= 40);
        }
    }

    @Test
    public void repeatedEditsDoNotStarveTheTailOfTheFleet() {
        members.put(1, IntStream.range(0, 1000).mapToObj(Integer::toString).collect(Collectors.toList()));
        for (int i = 0; i < 10; i++) {
            listener.onEvent(new ConfigurationUpdatedEvent(1));
            advance(now + 6000);
        }
        assertEquals(1000, new HashSet<>(sent).size());
        for (int i = 1; i < times.size(); i++) assertTrue(times.get(i) - times.get(i - 1) >= 40);
    }

    @Test
    public void savesCoalesceAndReplaceUnsentRecipientsEvenDuringDelivery() {
        members.put(1, Arrays.asList("old"));
        listener.onEvent(new ConfigurationUpdatedEvent(1));
        advance(1000);
        listener.onEvent(new ConfigurationUpdatedEvent(1));
        advance(2499);
        assertTrue(reads.isEmpty());
        members.put(1, Arrays.asList("first", "moved"));
        advance(2500);
        listener.onEvent(new ConfigurationUpdatedEvent(1));
        members.put(1, Arrays.asList("broken", "last"));
        advance(5000);
        assertEquals(Arrays.asList(1, 1), reads);
        assertEquals(Arrays.asList("first", "broken", "last"), sent);
        assertEquals(Arrays.asList(2500L, 4000L, 4040L), times);
    }
}
