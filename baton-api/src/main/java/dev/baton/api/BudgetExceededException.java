package dev.baton.api;

import java.util.Objects;

/**
 * Thrown by {@link StageContext#recordUsage} when the recorded amount takes the run
 * past a budget set with {@link BatonConfig.Builder#budget(String, long)}.
 *
 * <p>The stage that crossed the budget fails with this exception, and the run stops
 * like it does on a run timeout: unfinished stages are cancelled, no fallback runs,
 * no later layer starts, and the run ends {@link PipelineStatus#BUDGET_EXCEEDED}.
 * The amount is recorded before the exception is thrown, so the run's
 * {@linkplain PipelineResult#usage() usage} shows what was really used.</p>
 */
public class BudgetExceededException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String meter;
    private final long limit;
    private final long used;

    /**
     * Creates the exception.
     *
     * @param meter the meter whose budget was exceeded
     * @param limit the budget
     * @param used the run's total for the meter, including the amount that crossed it
     */
    public BudgetExceededException(String meter, long limit, long used) {
        super("Budget for '" + Objects.requireNonNull(meter, "meter") + "' exceeded: used " + used + " of " + limit);
        this.meter = meter;
        this.limit = limit;
        this.used = used;
    }

    /** {@return the meter whose budget was exceeded} */
    public String meter() {
        return meter;
    }

    /** {@return the budget that was exceeded} */
    public long limit() {
        return limit;
    }

    /** {@return the run's total for the meter when the budget was crossed} */
    public long used() {
        return used;
    }
}
