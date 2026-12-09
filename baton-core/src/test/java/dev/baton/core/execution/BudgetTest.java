package dev.baton.core.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.baton.api.BatonConfig;
import dev.baton.api.BudgetExceededException;
import dev.baton.api.ContextPatch;
import dev.baton.api.ContextView;
import dev.baton.api.FailurePolicy;
import dev.baton.api.Pipeline;
import dev.baton.api.PipelineResult;
import dev.baton.api.PipelineRun;
import dev.baton.api.PipelineRunStatus;
import dev.baton.api.PipelineStatus;
import dev.baton.api.RetryPolicy;
import dev.baton.api.RunOptions;
import dev.baton.api.StageOptions;
import dev.baton.api.StageResult;
import dev.baton.api.StageStatus;
import dev.baton.api.TaskHandle;
import dev.baton.api.event.PipelineEvent;
import dev.baton.api.event.RunFinished;
import dev.baton.api.event.StageFinished;
import dev.baton.api.event.StagePath;
import dev.baton.core.builder.DefaultPipelineBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class BudgetTest {

    private static final String TOKENS = "ai.tokens";

    private static BatonConfig budget(String meter, long limit) {
        return BatonConfig.builder().budget(meter, limit).build();
    }

    @Test
    void crossingBudgetFailsStageCancelsSiblingsAndEndsRun() throws Exception {
        AtomicBoolean fallbackRan = new AtomicBoolean();
        AtomicBoolean laterRan = new AtomicBoolean();
        CountDownLatch slowStarted = new CountDownLatch(1);
        Pipeline pipeline = new DefaultPipelineBuilder()
                .config(budget(TOKENS, 100))
                .parallel("layer", parallel -> {
                    parallel.stage(
                            "spender",
                            context -> {
                                slowStarted.await();
                                context.recordUsage(TOKENS, 60);
                                context.recordUsage(TOKENS, 60);
                                return ContextPatch.empty();
                            },
                            // Neither CONTINUE nor a fallback keeps a run going past its budget.
                            StageOptions.defaults()
                                    .withFailurePolicy(FailurePolicy.CONTINUE)
                                    .withFallback((context, failure) -> {
                                        fallbackRan.set(true);
                                        return ContextPatch.empty();
                                    }));
                    parallel.stage("slow", context -> {
                        slowStarted.countDown();
                        Thread.sleep(10_000);
                        return ContextPatch.empty();
                    });
                })
                .stage("later", context -> {
                    laterRan.set(true);
                    return ContextPatch.empty();
                })
                .build();

        PipelineRun run = pipeline.start(ContextView.empty());
        PipelineResult result = run.await();

        assertThat(result.status()).isEqualTo(PipelineStatus.BUDGET_EXCEEDED);
        assertThat(run.status()).isEqualTo(PipelineRunStatus.BUDGET_EXCEEDED);
        assertThat(result.failure().orElseThrow()).isInstanceOfSatisfying(BudgetExceededException.class, exceeded -> {
            assertThat(exceeded.meter()).isEqualTo(TOKENS);
            assertThat(exceeded.limit()).isEqualTo(100);
            assertThat(exceeded.used()).isEqualTo(120);
        });
        assertThat(result.stages()).extracting(StageResult::stageId).containsExactly("spender", "slow");
        StageResult spender = result.stages().get(0);
        assertThat(spender.status()).isEqualTo(StageStatus.FAILED);
        assertThat(spender.failure().orElseThrow()).isInstanceOf(BudgetExceededException.class);
        assertThat(spender.usage()).isEqualTo(Map.of(TOKENS, 120L));
        assertThat(result.stages().get(1).status()).isEqualTo(StageStatus.CANCELLED);
        assertThat(result.usage()).isEqualTo(Map.of(TOKENS, 120L));
        assertThat(fallbackRan).isFalse();
        assertThat(laterRan).isFalse();
    }

    @Test
    void swallowedBudgetFailureStillStopsTheRun() throws Exception {
        AtomicBoolean laterRan = new AtomicBoolean();
        Pipeline pipeline = new DefaultPipelineBuilder()
                .config(budget(TOKENS, 10))
                .stage("careless", context -> {
                    try {
                        context.recordUsage(TOKENS, 11);
                    } catch (BudgetExceededException ignored) {
                        // The run stops anyway.
                    }
                    return ContextPatch.empty();
                })
                .stage("later", context -> {
                    laterRan.set(true);
                    return ContextPatch.empty();
                })
                .build();

        PipelineResult result = pipeline.run(ContextView.empty());

        assertThat(result.status()).isEqualTo(PipelineStatus.BUDGET_EXCEEDED);
        assertThat(result.stages()).extracting(StageResult::status).containsExactly(StageStatus.SUCCEEDED);
        assertThat(result.usage()).isEqualTo(Map.of(TOKENS, 11L));
        assertThat(laterRan).isFalse();
    }

    @Test
    void usingExactlyTheBudgetIsAllowed() throws Exception {
        Pipeline pipeline = new DefaultPipelineBuilder()
                .config(budget(TOKENS, 10))
                .stage("a", context -> {
                    context.recordUsage(TOKENS, 4);
                    return ContextPatch.empty();
                })
                .stage("b", context -> {
                    context.recordUsage(TOKENS, 6);
                    return ContextPatch.empty();
                })
                .build();

        PipelineResult result = pipeline.run(ContextView.empty());

        assertThat(result.isSuccessful()).isTrue();
        assertThat(result.usage()).isEqualTo(Map.of(TOKENS, 10L));
    }

    @Test
    void nestedPipelinesCountAgainstTheOuterBudgetAndRollUp() throws Exception {
        Pipeline child = new DefaultPipelineBuilder()
                .stage("inner", context -> {
                    context.recordUsage(TOKENS, 50);
                    return ContextPatch.empty();
                })
                .build();
        Pipeline parent = new DefaultPipelineBuilder()
                .config(budget(TOKENS, 100))
                .stage("outer", context -> {
                    context.recordUsage(TOKENS, 60);
                    return ContextPatch.empty();
                })
                .stage("nested", child.asStage())
                .build();

        PipelineResult result = parent.run(ContextView.empty());

        assertThat(result.status()).isEqualTo(PipelineStatus.BUDGET_EXCEEDED);
        StageResult nested = result.stages().get(1);
        assertThat(nested.status()).isEqualTo(StageStatus.FAILED);
        assertThat(nested.failure().orElseThrow()).isInstanceOf(BudgetExceededException.class);
        assertThat(nested.usage()).isEqualTo(Map.of(TOKENS, 50L));
        assertThat(nested.children().getFirst().usage()).isEqualTo(Map.of(TOKENS, 50L));
        assertThat(result.usage()).isEqualTo(Map.of(TOKENS, 110L));
    }

    @Test
    void nestedPipelineOwnBudgetIsIgnoredBecauseBudgetsAreRunScoped() throws Exception {
        Pipeline child = new DefaultPipelineBuilder()
                .config(budget(TOKENS, 1))
                .stage("inner", context -> {
                    context.recordUsage(TOKENS, 50);
                    return ContextPatch.empty();
                })
                .build();
        Pipeline parent =
                new DefaultPipelineBuilder().stage("nested", child.asStage()).build();

        PipelineResult result = parent.run(ContextView.empty());

        assertThat(result.isSuccessful()).isTrue();
        assertThat(result.usage()).isEqualTo(Map.of(TOKENS, 50L));
    }

    @Test
    void childTasksRecordConcurrentlyAndAddUp() throws Exception {
        int tasks = 16;
        int perTask = 1_000;
        Pipeline pipeline = new DefaultPipelineBuilder()
                .stage("fanOut", context -> {
                    List<TaskHandle<Void>> handles = new ArrayList<>();
                    for (int t = 0; t < tasks; t++) {
                        handles.add(context.tasks().fork(() -> {
                            for (int i = 0; i < perTask; i++) {
                                context.recordUsage(TOKENS, 1);
                            }
                            return null;
                        }));
                    }
                    for (TaskHandle<Void> handle : handles) {
                        handle.join();
                    }
                    return ContextPatch.empty();
                })
                .build();

        PipelineResult result = pipeline.run(ContextView.empty());

        assertThat(result.stages().getFirst().usage()).isEqualTo(Map.of(TOKENS, (long) tasks * perTask));
        assertThat(result.usage()).isEqualTo(Map.of(TOKENS, (long) tasks * perTask));
    }

    @Test
    void concurrentStagesCrossingTogetherEndTheRunOnce() throws Exception {
        int stages = 8;
        CountDownLatch ready = new CountDownLatch(stages);
        AtomicInteger thrown = new AtomicInteger();
        Pipeline pipeline = new DefaultPipelineBuilder()
                .config(budget(TOKENS, 1_000))
                .parallel("layer", parallel -> {
                    for (int s = 0; s < stages; s++) {
                        parallel.stage("s" + s, context -> {
                            ready.countDown();
                            ready.await();
                            try {
                                for (int i = 0; i < 500; i++) {
                                    context.recordUsage(TOKENS, 1);
                                }
                            } catch (BudgetExceededException exceeded) {
                                thrown.incrementAndGet();
                                throw exceeded;
                            }
                            return ContextPatch.empty();
                        });
                    }
                })
                .build();

        PipelineResult result = pipeline.run(ContextView.empty());

        assertThat(result.status()).isEqualTo(PipelineStatus.BUDGET_EXCEEDED);
        assertThat(thrown.get()).isPositive();
        assertThat(result.usage().get(TOKENS)).isGreaterThan(1_000L);
        BudgetExceededException exceeded =
                (BudgetExceededException) result.failure().orElseThrow();
        assertThat(exceeded.used()).isGreaterThan(1_000L);
    }

    @Test
    void metersAreIndependent() throws Exception {
        Pipeline pipeline = new DefaultPipelineBuilder()
                .config(budget("ai.requests", 2))
                .stage("calls", context -> {
                    context.recordUsage(TOKENS, 5_000);
                    context.recordUsage("ai.requests", 2);
                    return ContextPatch.empty();
                })
                .build();

        PipelineResult result = pipeline.run(ContextView.empty());

        assertThat(result.isSuccessful()).isTrue();
        assertThat(result.usage()).isEqualTo(Map.of(TOKENS, 5_000L, "ai.requests", 2L));
    }

    @Test
    void usageCountsEveryAttempt() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        Pipeline pipeline = new DefaultPipelineBuilder()
                .stage(
                        "flaky",
                        context -> {
                            context.recordUsage(TOKENS, 5);
                            if (attempts.incrementAndGet() == 1) {
                                throw new IllegalStateException("first attempt fails");
                            }
                            return ContextPatch.empty();
                        },
                        StageOptions.defaults().withRetry(RetryPolicy.maxAttempts(2)))
                .build();

        PipelineResult result = pipeline.run(ContextView.empty());

        assertThat(result.isSuccessful()).isTrue();
        assertThat(result.stages().getFirst().usage()).isEqualTo(Map.of(TOKENS, 10L));
    }

    @Test
    void usageIsReportedInEventsWithoutBudgets() throws Exception {
        List<PipelineEvent> events = new CopyOnWriteArrayList<>();
        CountDownLatch finished = new CountDownLatch(1);
        Pipeline child = new DefaultPipelineBuilder()
                .stage("inner", context -> {
                    context.recordUsage(TOKENS, 7);
                    return ContextPatch.empty();
                })
                .build();
        Pipeline pipeline = new DefaultPipelineBuilder()
                .stage("outer", context -> {
                    context.recordUsage(TOKENS, 3);
                    return ContextPatch.empty();
                })
                .stage("nested", child.asStage())
                .stage("quiet", context -> ContextPatch.empty())
                .listener(event -> {
                    events.add(event);
                    if (event instanceof RunFinished) {
                        finished.countDown();
                    }
                })
                .build();

        PipelineResult result = pipeline.run(ContextView.empty());
        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(result.usage()).isEqualTo(Map.of(TOKENS, 10L));
        assertThat(usageOf(events, StagePath.of("outer"))).isEqualTo(Map.of(TOKENS, 3L));
        assertThat(usageOf(events, StagePath.of("nested").child("inner"))).isEqualTo(Map.of(TOKENS, 7L));
        assertThat(usageOf(events, StagePath.of("nested"))).isEqualTo(Map.of(TOKENS, 7L));
        assertThat(usageOf(events, StagePath.of("quiet"))).isEmpty();
        RunFinished runFinished = events.stream()
                .filter(RunFinished.class::isInstance)
                .map(RunFinished.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(runFinished.usage()).isEqualTo(Map.of(TOKENS, 10L));
    }

    @Test
    void runBudgetOverlaysThePipelinesMeterByMeter() throws Exception {
        Pipeline pipeline = new DefaultPipelineBuilder()
                .config(BatonConfig.builder()
                        .budget(TOKENS, 1)
                        .budget("ai.requests", 1)
                        .build())
                .stage("calls", context -> {
                    context.recordUsage(TOKENS, 50);
                    context.recordUsage("ai.requests", 2);
                    return ContextPatch.empty();
                })
                .build();

        PipelineResult result =
                pipeline.run(ContextView.empty(), RunOptions.defaults().withConfig(budget(TOKENS, 100)));

        assertThat(result.status()).isEqualTo(PipelineStatus.BUDGET_EXCEEDED);
        assertThat(((BudgetExceededException) result.failure().orElseThrow()).meter())
                .isEqualTo("ai.requests");
    }

    @Test
    void recordUsageRejectsBadArguments() throws Exception {
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        Pipeline pipeline = new DefaultPipelineBuilder()
                .stage("bad", context -> {
                    try {
                        context.recordUsage(" ", 1);
                    } catch (IllegalArgumentException e) {
                        failures.add(e);
                    }
                    try {
                        context.recordUsage(TOKENS, -1);
                    } catch (IllegalArgumentException e) {
                        failures.add(e);
                    }
                    return ContextPatch.empty();
                })
                .build();

        PipelineResult result = pipeline.run(ContextView.empty());

        assertThat(failures).hasSize(2);
        assertThat(result.usage()).isEmpty();
    }

    @Test
    void budgetArgumentsAreValidatedAndMergedMeterByMeter() {
        assertThatThrownBy(() -> BatonConfig.builder().budget(" ", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BatonConfig.builder().budget(TOKENS, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BatonConfig.builder().budget(null, 1)).isInstanceOf(NullPointerException.class);

        BatonConfig base = BatonConfig.builder()
                .budget(TOKENS, 10)
                .budget("ai.requests", 3)
                .build();
        BatonConfig merged = base.merge(budget(TOKENS, 99));

        assertThat(merged.budgets()).isEqualTo(Map.of(TOKENS, 99L, "ai.requests", 3L));
        assertThat(BatonConfig.defaults().budgets()).isEmpty();
        assertThat(base.toBuilder().build().budgets()).isEqualTo(base.budgets());
    }

    private static Map<String, Long> usageOf(List<PipelineEvent> events, StagePath path) {
        return events.stream()
                .filter(StageFinished.class::isInstance)
                .map(StageFinished.class::cast)
                .filter(finished -> finished.path().equals(path))
                .findFirst()
                .orElseThrow()
                .usage();
    }
}
