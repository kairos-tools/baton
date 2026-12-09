package dev.baton.core.execution;

import dev.baton.api.ContextView;
import dev.baton.api.StageContext;
import dev.baton.api.StageTasks;
import java.util.Objects;

final class DefaultStageContext implements StageContext {

    private final ContextView context;
    private final StageTasks tasks;
    private final RunUsage runUsage;
    private final UsageCounter stageUsage;

    DefaultStageContext(ContextView context, StageTasks tasks, RunUsage runUsage, UsageCounter stageUsage) {
        this.context = Objects.requireNonNull(context, "context");
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        this.runUsage = Objects.requireNonNull(runUsage, "runUsage");
        this.stageUsage = Objects.requireNonNull(stageUsage, "stageUsage");
    }

    @Override
    public ContextView context() {
        return context;
    }

    @Override
    public StageTasks tasks() {
        return tasks;
    }

    @Override
    public void recordUsage(String meter, long amount) {
        runUsage.record(stageUsage, meter, amount);
    }
}
