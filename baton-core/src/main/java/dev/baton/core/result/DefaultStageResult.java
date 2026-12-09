package dev.baton.core.result;

import dev.baton.api.ContextPatch;
import dev.baton.api.StageResult;
import dev.baton.api.StageStatus;
import dev.baton.api.WorkerTermination;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

public record DefaultStageResult(
        String stageId,
        StageStatus status,
        Duration duration,
        Throwable error,
        ContextPatch patch,
        WorkerTermination workerTermination,
        List<StageResult> children,
        int attempts,
        Map<String, Long> usage)
        implements StageResult {

    public DefaultStageResult {
        Objects.requireNonNull(stageId, "stageId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(duration, "duration");
        Objects.requireNonNull(workerTermination, "workerTermination");
        children = List.copyOf(children);
        if (attempts < 0) {
            throw new IllegalArgumentException("attempts must not be negative");
        }
        usage = usage == null || usage.isEmpty() ? Map.of() : usage;
    }

    /** A result without recorded usage. */
    public DefaultStageResult(
            String stageId,
            StageStatus status,
            Duration duration,
            Throwable error,
            ContextPatch patch,
            WorkerTermination workerTermination,
            List<StageResult> children,
            int attempts) {
        this(stageId, status, duration, error, patch, workerTermination, children, attempts, Map.of());
    }

    /** A result with one attempt, or none if the stage never started. */
    public DefaultStageResult(
            String stageId,
            StageStatus status,
            Duration duration,
            Throwable error,
            ContextPatch patch,
            WorkerTermination workerTermination,
            List<StageResult> children) {
        this(
                stageId,
                status,
                duration,
                error,
                patch,
                workerTermination,
                children,
                workerTermination == WorkerTermination.NOT_STARTED ? 0 : 1,
                Map.of());
    }

    @Override
    public Optional<Throwable> failure() {
        return Optional.ofNullable(error);
    }

    @Override
    public Optional<ContextPatch> output() {
        return Optional.ofNullable(patch);
    }
}
