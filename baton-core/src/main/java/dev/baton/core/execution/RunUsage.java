package dev.baton.core.execution;

import dev.baton.api.BudgetExceededException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One run's usage: the run-wide counter that every stage counter adds into, the
 * run's budgets, and the first budget crossed. Shared by the outermost engine and
 * every nested engine, so nested pipelines count against the outer budgets.
 */
final class RunUsage {

    private final UsageCounter totals = new UsageCounter(null);
    private final Map<String, Long> budgets;
    private final AtomicReference<BudgetExceededException> exceeded = new AtomicReference<>();

    RunUsage(Map<String, Long> budgets) {
        this.budgets = Map.copyOf(budgets);
    }

    /** {@return the run-wide counter, the root of every stage's counter} */
    UsageCounter totals() {
        return totals;
    }

    /**
     * Records usage for a stage: into its counter (and so into the run's totals),
     * then checks the meter's budget.
     *
     * @throws BudgetExceededException if the run's total is now past the budget
     */
    void record(UsageCounter stage, String meter, long amount) {
        Objects.requireNonNull(meter, "meter");
        if (meter.isBlank()) {
            throw new IllegalArgumentException("meter must not be blank");
        }
        if (amount < 0) {
            throw new IllegalArgumentException("amount must not be negative");
        }
        stage.add(meter, amount);
        Long limit = budgets.get(meter);
        if (limit == null) {
            return;
        }
        // Every add is visible to its own adder's sum, so the last adder across the
        // limit always sees it crossed.
        long used = totals.get(meter);
        if (used > limit) {
            BudgetExceededException failure = new BudgetExceededException(meter, limit, used);
            exceeded.compareAndSet(null, failure);
            throw failure;
        }
    }

    /** {@return the first budget crossed in this run, or null} */
    BudgetExceededException exceeded() {
        return exceeded.get();
    }
}
