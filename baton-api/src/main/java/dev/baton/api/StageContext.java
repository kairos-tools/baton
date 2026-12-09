package dev.baton.api;

/** What a running stage can see and use. */
public interface StageContext {

    /** {@return the immutable context snapshot available to this stage} */
    ContextView context();

    /** {@return the stage-owned scope for forking child tasks} */
    StageTasks tasks();

    /**
     * Records usage of a metered resource, such as model tokens or paid API calls.
     *
     * <p>Amounts add up per stage ({@link StageResult#usage()}) and per run
     * ({@link PipelineResult#usage()}); a nested pipeline stage's usage includes its
     * children's. Recording is thread-safe, so child tasks may record too.</p>
     *
     * <p>If the run has a budget for {@code meter} (see
     * {@link BatonConfig.Builder#budget(String, long)}) and this amount takes the
     * run's total past it, the amount is still recorded and a
     * {@link BudgetExceededException} is thrown. Let it propagate: the run stops
     * either way.</p>
     *
     * <p>The default implementation records nothing, so contexts that do not track
     * usage stay valid.</p>
     *
     * @param meter the meter name, for example {@code "ai.tokens"}
     * @param amount the amount used; zero or more
     * @throws BudgetExceededException if the run's budget for the meter is exceeded
     * @throws IllegalArgumentException if the meter is blank or the amount is negative
     */
    default void recordUsage(String meter, long amount) {}
}
