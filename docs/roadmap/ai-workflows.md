# Roadmap: AI workflows with Spring AI

**Status:** in progress on `feat/v5`. Step 1, usage metering and budgets, is done;
the `baton-spring-ai` module, the starter wiring and the cookbook come next.

## Goal

Make AI work on the JVM easier **without rebuilding what Spring AI already does**.

| Owner | What it covers |
|---|---|
| Spring AI | Model access, prompts, structured output, tools, memory and vector stores |
| Baton | Running many steps: deadlines and cancellation, a result for each step, budgets, metrics and traces per step, tests with a fake model, and workflows declared in YAML |

The rule for this work: **complement Spring AI, and never wrap model providers.**

## Scope

1. A `baton-spring-ai` module.
2. Starter wiring, so AI stages can be declared in YAML.
3. Usage metering, and budgets for each run, such as a token limit.
4. AI cookbook recipes, and an example app.

## Dependencies

- **Spring AI 2.0.2,** released 2026-10-22. It's built on Spring Framework 7.0.10 and
  Micrometer 1.17.2, the same as Baton's Spring Boot 4.1.2.
- **Its jars contain everything needed to run the tool loop ourselves:**
  `AdvisorParams`, `ToolCallingAdvisor`, `ToolCallingManager`, `ToolExecutionResult`,
  `ResponseEntity`, `AssistantMessage.ToolCall` and `ToolResponseMessage`.
- **Before coding,** confirm the exact method signatures with `javap` against the 2.0.2
  jars. The online docs describe the latest version, not 2.0.2.
- **Before starting,** re-check for a newer stable Spring AI release, under the
  dependency policy in CLAUDE.md.

## 1. Usage metering and budgets (`baton-api` and core; an engine change)

### API (`dev.baton.api`)

- **`StageContext.recordUsage(String meter, long amount)`**
  - A default method, so existing `StageContext` implementations still compile.
  - Safe to call from child tasks.
  - Throws `BudgetExceededException` when the amount takes the run past a budget.
- **`StageResult.usage()` and `PipelineResult.usage()`:** each returns a
  `Map<String, Long>`, as a default method with an empty map. The run's totals include
  nested stages.
- **`BatonConfig.Builder.budget(String meter, long limit)`**
  - Run-scoped: it comes from the outermost run, and nested pipelines count against it.
  - `merge` overlays budgets meter by meter.
  - Validated: the limit must be at least 1, and the meter name must not be blank.
- **`BudgetExceededException`:** a `RuntimeException` with `meter()`, `limit()` and
  `used()`.
- **New status constants:** `PipelineStatus.BUDGET_EXCEEDED` and
  `PipelineRunStatus.BUDGET_EXCEEDED`.
- **Events:** `StageFinished` and `RunFinished` gain a `Map<String, Long> usage`
  component.

### Core

- **Recording:** `DefaultStageContext` records usage into a per-stage `LongAdder` map,
  and into a run-wide `RunUsage` that nested engines share, the same way they share the
  run's events.
- **When `RunUsage` crosses a budget:**
  - the stage that crossed it fails with `BudgetExceededException`;
  - the engine stops the run like a run timeout: unfinished siblings are cancelled, no
    fallback runs, and no later layer starts;
  - the run ends `BUDGET_EXCEEDED`.
- **Reporting:** the usage maps flow into `DefaultStageResult`, through
  `RunEvents.stageFinished` and `runFinished`, and into `DefaultPipelineResult`.
- **Files:** `ExecutionEngine` (`executeStageBody`, and the layer-stop logic in
  `execute`), `PipelineExecutionSession.complete`, `RunEvents`, `DefaultStageResult`,
  `DefaultPipelineResult`, `DefaultStageContext`, and a new `RunUsage`.

### Adapters, testkit and starter

- **Micrometer:** a `baton.stage.usage` counter, tagged pipeline, stage and meter.
- **OpenTelemetry:** `baton.usage.<meter>` attributes on stage and run spans.
- **Both adapters** handle the new status in their switches.
- **Testkit:** `TestStageContext` and `StageTester` record usage, and a new
  `TestStageContext.usage()` lets tests assert on it.
- **Starter:** a `baton.budgets` property, a map from meter name to limit.

## 2. New module `baton-spring-ai` (`dev.baton.springai`, published and API-checked)

**Dependencies:** `api(baton-api)` and `api(spring-ai-client-chat)`, through the Spring
AI BOM pinned in `libs.versions.toml`. It's an automatic module named
`dev.baton.springai`, and it's added to the root `published` map and the BOM.

### `ChatStage<T>`: one model call as a stage

```java
ChatStage.builder(chatClient)
    .system("You classify support questions.")
    .user("Classify: {question}")      // {question} comes from the input key named "question"
    .input(QUESTION)                    // also becomes a requiredRead
    .output(CATEGORY)                   // String keys get the text; other types use structured output
    .customize(spec -> ...)             // escape hatch to the Spring AI request
    .build();
```

It also has `inputNamed(String)` for YAML: the value is looked up by key name and
rendered with `toString()`.

### `AgentStage<T>`: a tool-using agent whose loop Baton runs

- Baton makes one model call per turn, with Spring AI's own tool loop turned off for
  the call.
- **Builder additions:** `.tools(Object... toolsOrCallbacks)` and `.maxTurns(int)`,
  which defaults to 10.
- **Tool calls:** all the tool calls of one turn run **in parallel as child tasks**,
  under the stage's deadline and cancellation.
- **Usage and budgets:** usage is recorded every turn, so a budget can stop the agent
  between turns.
- **Turn limit:** going past it fails with `AgentTurnLimitException`.

### `AiUsage`

Meter-name constants: `ai.tokens`, `ai.tokens.input`, `ai.tokens.output`,
`ai.requests` and `ai.tool-calls`. Both stages record them from the `ChatResponse`
metadata.

### `ScriptedChatModel`

A public fake `ChatModel` for tests. It returns scripted replies (text, JSON or tool
calls) with token usage, and records the prompts it received, so AI stages can be
tested without an API key.

Every public type has Javadoc that passes doclint, and the module's API is recorded in
`api/baton-spring-ai.api`.

## 3. Starter wiring

- **Dependencies:** `compileOnly` on `baton-spring-ai` and `spring-ai-client-chat`. A
  new `SpringAiIntegration` configuration is `@ConditionalOnClass` on `ChatStage` and
  `ChatClient`.
- **YAML layer items:** `StageSpec` gains `chat` (the stage id), `system`, `prompt`,
  `inputs`, `output`, `client`, `tools` and `max-turns`. A `chat` item with `tools`
  becomes an `AgentStage`.

  ```yaml
  baton:
    budgets: { ai.tokens: 50000 }
    pipelines:
      support:
        layers:
          - chat: classify
            prompt: "Classify into billing, bug or other: {question}"
            inputs: [question]
            output: category
          - chat: answer
            prompt: "Answer the {category} question: {question}"
            inputs: [question, category]
            output: answer
            tools: [orderTools]
            max-turns: 5
  ```

- **Beans:**
  - `client` names a `ChatClient` bean. Without it, the stage builds a client from the
    auto-configured `ChatClient.Builder`.
  - `tools` names beans with `@Tool` methods.
- **Validation:**
  - `requireOne` also counts `chat`.
  - The chat-only fields are rejected on other item types.
  - Errors carry property paths, as now: `….prompt is required`, `….output is
    required`, and `no ChatClient bean named 'x'` through `StageSpecs.bean`.
- **IDE metadata:** the generated metadata covers the new properties.

## 4. Cookbook, example app and docs

- **Cookbook** (`examples/cookbook`): a new `AiWorkflowsTest` using
  `ScriptedChatModel`, with recipes for:
  - classify-then-route with conditions;
  - RAG: parallel retrieval, then an answer;
  - a guardrail stage that blocks the answer through FAIL_FAST;
  - an agent with `@Tool` methods;
  - a budget stopping a run.

  New site pages: `cookbook/ai.md`, and a guide `docs/spring-ai.md` in the nav.
- **`examples/spring-ai`:** a Spring Boot web app with a `/ask` endpoint built from a
  YAML AI pipeline.
  - By default it runs on `ScriptedChatModel`, so it works without a key.
  - With `ANTHROPIC_API_KEY` set and the `anthropic` profile, it uses Spring AI's
    Anthropic starter with the model `claude-opus-5-5`.
  - Check first that Spring AI's Anthropic options send no sampling parameters
    (`temperature`), which Claude Opus 5.5 rejects. If that can't be configured,
    document the limitation instead of shipping a broken profile.
  - Real model calls cost money, so run them only deliberately.
- **Docs and bookkeeping:**
  - README: the module row, an "AI workflows with Spring AI" section, and budgets.
  - `docs/configuration.md`: budgets.
  - CLAUDE.md: the new module, and the rule "complement Spring AI; never wrap
    providers".
  - CHANGELOG: a new unreleased section.

## Verification

- **Core `BudgetTest`:**
  - crossing the budget fails that stage, cancels its siblings and ends the run
    `BUDGET_EXCEEDED`;
  - no later layer runs, and no fallback;
  - nested pipelines count against the outer budget;
  - concurrent recording from child tasks adds up correctly;
  - separate meters are independent;
  - without budgets, usage is still reported;
  - the usage totals appear in results and events.
- **`ApiValidationIT`:** the budget argument checks.
- **`baton-spring-ai` tests:**
  - `ChatStage` text and entity outputs, template inputs and the requiredReads they add,
    and the usage it records;
  - `AgentStage` with parallel tool calls, the turn limit, and cancellation interrupting
    a slow tool;
  - a budget stopping the agent between turns.
- **Starter tests:** a YAML chat stage and agent, validation messages with paths, the
  `baton.budgets` binding, and that nothing breaks when Spring AI is absent.
- **Cookbook:** the AI recipes pass, and the strict `mkdocs build` includes them.
- **Example:** `./gradlew :examples:spring-ai:run` answers `/ask` offline.
- **Whole build:**
  - `./gradlew build`, with `apiDump` reviewed for `baton-api` and `baton-spring-ai`;
  - the concurrency bar: 25 forced reruns of the full test suite;
  - `docs/performance.md`: a quick JMH run, to confirm the usage plumbing adds no
    overhead when no stage records usage.
