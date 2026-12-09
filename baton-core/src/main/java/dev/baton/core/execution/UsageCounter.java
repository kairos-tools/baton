package dev.baton.core.execution;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Usage totals by meter, for one stage or one engine. Counters form a tree: a stage's
 * counter adds into its engine's, a nested engine's into its nested stage's, up to the
 * outermost engine's counter, which holds the run's totals.
 *
 * <p>The map is created on first use, so stages that record nothing cost one object.</p>
 */
final class UsageCounter {

    private final UsageCounter parent;
    private volatile ConcurrentHashMap<String, LongAdder> totals;

    UsageCounter(UsageCounter parent) {
        this.parent = parent;
    }

    /** Adds {@code amount} here and to every ancestor. */
    void add(String meter, long amount) {
        for (UsageCounter counter = this; counter != null; counter = counter.parent) {
            counter.totals().computeIfAbsent(meter, ignored -> new LongAdder()).add(amount);
        }
    }

    /** {@return this counter's total for {@code meter}} */
    long get(String meter) {
        ConcurrentHashMap<String, LongAdder> map = totals;
        LongAdder adder = map == null ? null : map.get(meter);
        return adder == null ? 0 : adder.sum();
    }

    /** {@return the totals by meter, sorted by name; empty if nothing was recorded} */
    Map<String, Long> snapshot() {
        ConcurrentHashMap<String, LongAdder> map = totals;
        if (map == null || map.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> copy = new TreeMap<>();
        map.forEach((meter, adder) -> copy.put(meter, adder.sum()));
        return java.util.Collections.unmodifiableMap(copy);
    }

    private ConcurrentHashMap<String, LongAdder> totals() {
        ConcurrentHashMap<String, LongAdder> map = totals;
        if (map == null) {
            synchronized (this) {
                map = totals;
                if (map == null) {
                    map = new ConcurrentHashMap<>(4);
                    totals = map;
                }
            }
        }
        return map;
    }
}
