# veadk-java

An open-source Agent development toolkit that integrates the powerful capabilities of Volcengine.

## Quick Start

### Requirements
- JDK `17` or above

```xml
<dependency>
    <groupId>com.volcengine.veadk</groupId>
    <artifactId>veadk-java</artifactId>
    <version>0.0.2</version>
</dependency>
```

### Agent

Use `Agent.builder()` as the VeADK Java entry point. It keeps the ADK Java
`LlmAgent` execution path, while adding VeADK defaults and metadata that
integrations can read without reflection.

```java
import com.volcengine.veadk.Agent;

Agent agent = Agent.builder()
    .name("quickstart-agent")
    .description("Answers user questions.")
    .instruction("You are a helpful assistant.")
    .model("doubao-seed-2-1-pro-260628")
    .modelApiKey(System.getenv("MODEL_AGENT_API_KEY"))
    .build();
```

Without an explicit provider, VeADK follows veadk-python and uses the
OpenAI-compatible path by default. Configure the API key with `modelApiKey(...)`,
or leave it unset to read `MODEL_AGENT_API_KEY` from the environment. The
default base URL is Ark's OpenAI-compatible endpoint; use `modelApiBase(...)` /
`modelBaseUrl(...)` when you need OpenAI official, LiteLLM Proxy, or another
compatible gateway.

OpenAI-compatible endpoints are configured the same way, without requiring
application code to construct an ADK `BaseLlm`:

```java
Agent agent = Agent.builder()
    .name("openai-agent")
    .instruction("You are a helpful assistant.")
    .model("openai/gpt-4o")
    .modelApiKey(System.getenv("OPENAI_API_KEY"))
    .modelBaseUrl("https://api.openai.com/v1")
    .build();
```

Use `modelProvider("ark")` only when you want the Ark-specific `ArkLlm` adapter:

```java
Agent agent = Agent.builder()
    .name("ark-agent")
    .modelProvider("ark")
    .model("doubao-seed-2-1-pro-260628")
    .modelApiKey(System.getenv("MODEL_AGENT_API_KEY"))
    .modelApiBase("https://ark.cn-beijing.volces.com/api/v3")
    .build();
```

For LiteLLM Proxy or an internal OpenAI-compatible gateway, set the base URL to
that endpoint. Use `modelProvider("openai")` when the model name itself contains
provider routing text:

```java
Agent agent = Agent.builder()
    .name("litellm-agent")
    .modelProvider("openai")
    .model("anthropic/claude-sonnet-4")
    .modelApiKey(System.getenv("LITELLM_API_KEY"))
    .modelBaseUrl("http://localhost:4000/v1")
    .build();
```

You can also provide an explicit ADK `BaseLlm` instance when you want to own the
model configuration yourself:

```java
import com.google.adk.models.BaseLlm;
import com.volcengine.veadk.Agent;
import com.volcengine.veadk.model.ArkLlm;

BaseLlm model = new ArkLlm("doubao-seed-2-1-pro-260628");

Agent agent = Agent.builder()
    .name("custom-model-agent")
    .instruction("You are a helpful assistant.")
    .model(model)
    .build();
```

Metadata is available through a typed extractor. For VeADK `Agent` instances it
uses `Agent.metadataSnapshot()`; for plain ADK `LlmAgent` instances it falls
back to public ADK getters.

```java
import com.volcengine.veadk.AgentMetadata;
import com.volcengine.veadk.AgentMetadataExtractor;

AgentMetadata metadata = AgentMetadataExtractor.extract(agent);
System.out.println(metadata.tools());
```

For a simple blocking interaction, use the VeADK runner convenience API:

```java
import com.volcengine.veadk.Runner;

String answer = new Runner(agent).run("Hello");
```

#### Local Skills

Local skills are supported through ADK Java's `SkillToolset`. When
`Agent.builder().skills(...)` is configured, VeADK Java automatically injects
one `SkillToolset` unless the user already passed an explicit `SkillToolset`
through `tools(...)`.

A skill is a directory containing a required `SKILL.md` file:

```text
skills/
  expense-policy-reviewer/
    SKILL.md
    references/
    assets/
    scripts/
```

The `SKILL.md` file must start with frontmatter whose `name` matches the skill
directory name:

```markdown
---
name: expense-policy-reviewer
description: Review employee reimbursement requests against the company policy.
---

Follow the reimbursement policy and produce a concise review.
```

Pass a skills root directory, a single skill directory, a `SKILL.md`/`skill.md`
file, or an explicit ADK `SkillSource`:

```java
import java.nio.file.Path;

Agent agent = Agent.builder()
    .name("expense-review-agent")
    .instruction("Use local skills before answering policy questions.")
    .modelName("doubao-seed-2-1-pro-260628")
    .skills(Path.of("example/src/main/resources/skills"))
    .skillsMode("local")
    .build();
```

Supported entries for `skills(...)` are:

- `Path` or `String`: local filesystem path. A directory with `SKILL.md` or
  `skill.md` is treated as one skill; otherwise the directory is treated as a
  skills root containing skill subdirectories.
- `SkillSource`: any ADK Java skill source, including `LocalSkillSource` or
  `ClassPathSkillSource`.

Multiple skill entries are merged in the order provided. If more than one entry
exposes the same skill name, the later entry takes precedence for both
`list_skills` and `load_skill`.

For skills packaged in application resources, pass ADK's classpath source
explicitly:

```java
import com.google.adk.skills.ClassPathSkillSource;

Agent agent = Agent.builder()
    .name("classpath-skill-agent")
    .skills(new ClassPathSkillSource("skills"))
    .skillsMode("local")
    .build();
```

Remote skill source metadata and skill packages can be exposed through ADK
Java's `SkillToolset` with `VeSkillSource`. The source ID can be an AgentKit
Skill Space (`ss-...`) or SkillHub space (`sp-...`):

```java
import com.google.adk.tools.skills.SkillToolset;
import com.volcengine.veadk.skills.VeSkillSource;

Agent agent = Agent.builder()
    .name("remote-skill-agent")
    .tools(new SkillToolset(new VeSkillSource(System.getenv("SKILL_SOURCE_ID"))))
    .build();
```

`SkillToolset` reads the source metadata for every LLM request. Local file changes
and remote metadata/version changes therefore become visible on the next request
without rebuilding the agent. A refresh failure is returned to that request
instead of silently reusing stale metadata.

For Skills Sandbox delegation, configure an AgentKit Skill Space ID and expose
only the `execute_skills` tool:

```java
import com.volcengine.veadk.tools.builtin.sandbox.ExecuteSkillsTool;

Agent agent = Agent.builder()
    .name("remote-sandbox-agent")
    .skills(System.getenv("SKILL_SPACE_ID"))
    .skillsMode("skills_sandbox")
    .tools(new ExecuteSkillsTool())
    .build();
```

Sandbox tools return structured errors when a tool call fails. Agents can use
`error.code`, `error.message`, `error.suggestion`, and `error.retryable` to
explain the failure or decide whether to retry:

```json
{
  "error": {
    "code": "SKILLS_SANDBOX_A2A_FAILED",
    "message": "message/send failed: invalid skill request",
    "suggestion": "Check the Skills Sandbox A2A error message and retry only if the error is transient.",
    "retryable": false
  }
}
```

#### MCP Router

`McpRouterToolset` exposes tools aggregated by Volcengine MCP Router through ADK
Java's streamable HTTP MCP client:

```java
import com.volcengine.veadk.tools.builtin.mcp.McpRouterToolset;

Agent agent = Agent.builder()
    .name("mcp-router-agent")
    .tools(McpRouterToolset.create())
    .build();

try {
    new Runner(agent).run("Use the weather tool to check Beijing.");
} finally {
    agent.close().blockingAwait();
}
```

Set `TOOL_MCP_ROUTER_URL` to the Router endpoint. Optionally set
`TOOL_MCP_ROUTER_API_KEY`; it is sent as a Bearer token. To expose only selected
Router tools, use `McpRouterToolset.create(url, apiKey, allowedToolNames)`. Closing
the agent closes the MCP session.

#### Short-Term Memory

Short-term memory is session-scoped context. Configure it on the agent, then
reuse the same `userId` and `sessionId` when running follow-up turns:

```java
import com.volcengine.veadk.Agent;
import com.volcengine.veadk.Runner;
import com.volcengine.veadk.memory.ShortTermMemory;
import com.google.adk.summarizer.EventsCompactionConfig;

ShortTermMemory shortTermMemory = ShortTermMemory.builder()
    .local()
    .numRecentInvocationsToKeep(3)
    .eventsCompactionConfig(EventsCompactionConfig.builder()
        .compactionInterval(5)
        .overlapSize(1)
        .build())
    .maxToolResultChars(4000)
    .toolResultSummaryChars(1000)
    .build();

Agent agent = Agent.builder()
    .name("memory_agent")
    .instruction("Remember what the user tells you.")
    .modelName("doubao-seed-2-1-pro-260628")
    .shortTermMemory(shortTermMemory)
    .build();

Runner runner = new Runner(agent, "memory_demo");

runner.run("user_1", "session_1", "My name is Ming.");
runner.run("user_1", "session_1", "What is my name?");
```

`numRecentInvocationsToKeep(...)` limits only the history sent in each model
request. The session service still stores the complete event history, and the
window keeps tool calls together with their responses.

`eventsCompactionConfig(...)` uses ADK's native event summarizer. Configure
`compactionInterval` plus `overlapSize` for invocation-based sliding compaction.
`maxToolResultChars(...)` replaces oversized tool payloads in later model context
with a bounded structured summary while preserving status/error diagnostics and
the ADK function-call pairing.

Mem0 saves are asynchronous by default. Completion means that Mem0 accepted
the request; the new memory may not be immediately searchable. Use synchronous
mode when the next operation must wait for Mem0 request processing. Exact search
visibility still follows the consistency guarantees of the configured service:

```java
import com.volcengine.veadk.memory.mem0.Mem0MemoryService;

Mem0MemoryService memoryService = Mem0MemoryService.builder()
    .appName("memory_agent")
    .writeMode(Mem0MemoryService.WriteMode.SYNCHRONOUS)
    .build();
```

The extracted metadata includes:

- Basic agent fields: `id`, `name`, `description`, `instructionSummary`, `modelName`,
  and `autoSaveSession`.
- `tools`: tool names with their source. `explicit` means the user passed the
  tool through `Agent.builder().tools(...)`; `auto` means the builder injected it
  from a configured VeADK component, such as `loadKnowledgebase`, `loadMemory`,
  or `SkillToolset`; `adk` is used when extracting from a plain ADK `LlmAgent`.
- `subAgents`: the same metadata shape for each child agent.
- `components`: stable component slots for `knowledgebase`, `longTermMemory`,
  `shortTermMemory`, `tracer`, `toolset`, and `plugin`.
- `searchSources`: `web`, `knowledge`, and `memory`, each with an `enabled`
  flag and the associated tool name when applicable. The canonical tool names
  are `web_search`, `loadKnowledgebase`, and `loadMemory`.

### Model Credentials
Examples that auto-create a model adapter or call `ArkLlm` need model credentials. The
resolution order is:

- `modelApiKey(...)`: explicit API key on the builder.
- `MODEL_AGENT_API_KEY`: raw model API key from the environment.
- `MODEL_AGENT_API_KEY_ID`: Ark API key ID. When set, VeADK resolves the raw key
  through Ark OpenAPI.
- `MODEL_AGENT_API_KEY_NAME`: Ark API key name. When set, VeADK resolves the raw
  key through Ark OpenAPI.
- Volcengine AK/SK fallback: when no key value or key name is configured, VeADK
  resolves the first Ark API key in the account through Ark OpenAPI.

Ark OpenAPI fallback requires:

- `VOLCENGINE_ACCESS_KEY`
- `VOLCENGINE_SECRET_KEY`
- Optional: `VOLCENGINE_SESSION_TOKEN` or `VOLC_SESSIONTOKEN`
- Optional: `REGION`, defaulting to `cn-beijing`
- Optional: `MODEL_AGENT_PROJECT_NAME`, defaulting to `default`
- Optional: `CLOUD_PROVIDER=byteplus` for BytePlus control-plane routing
 
Example setup (macOS / Linux):

```bash
export MODEL_AGENT_API_KEY="<your-ark-api-key>"
```

## Knowledge base retrieval

| What is measured | Span | Duration histogram (seconds) |
| --- | --- | --- |
| One logical search, including any client time | `retrieval` (INTERNAL) | `gen_ai.retrieval.duration` |
| One Viking search request | `knowledge_search_knowledge` (CLIENT) | `knowledge.client.operation.duration` |

Use `KnowledgeBase.search`, `searchAsync` or `searchKnowledgebase` for the outer
span. Creating a `Single` performs no search. Each subscription, including a
retry, measures its own execution. The current context at execution supplies
the parent span and baggage. Reusing a cold `Single` does not reuse its
creator's trace. Plain `subscribeOn` does not propagate the subscribing
thread's context. For an existing executor, use
`Schedulers.from(Context.taskWrapping(executor))` to propagate it.

Disposing a subscription cancels active observations in its execution
context, including nested searches. Creating a cold search inside another
request does not give that request control of independent subscriptions.
Export runs asynchronously with the cancellation timestamp. A blocking
backend that ignores interruption may finish later. Disposed subscriptions
discard the late result before converting the tool response. The span and
duration clocks start before sampling. On success or failure the span ends
at its start time plus the same monotonic duration recorded in the histogram,
even when the SDK clock has an offset. If cancellation occurs during sampling
or span initialization, the span ends once initialization completes, using
the original cancellation time.

Retrieval telemetry follows the returned hits. An earlier failed request does
not determine the outcome of an independent cache fallback.

| Outcome | Retrieval span | Duration histogram |
| --- | --- | --- |
| Confirmed success | `veadk.retrieval.result_count`, including zero, and eligible previews | No error or unknown label |
| Confirmed failure | ERROR and `error.type`, no count or previews | `error.type` |
| Unknown | UNSET and `veadk.retrieval.outcome=unknown`, no error, count or previews | `veadk.retrieval.outcome=unknown` |

Count unknown results only for latency. Exclude them from both successes and
failures. One confirmed rejected hit anywhere in the returned batch makes
the retrieval fail. A clean prefix of 20 hits cannot certify the rest.
A search inspects up to 20 hits already in memory for its preview. Telemetry
never fetches a page to classify a custom list. Without
sufficient provenance, an opaque list or an unchecked tail is unknown.
A synchronous null result is also unknown. The asynchronous API still rejects
null with `NullPointerException`. Making the tool's immutable copy preserves
uncertainty, even for an empty result. If that copy encounters a rejected hit,
the whole result fails without a second read.

The tool's immutable list fixes membership and order. It shares the original
`KnowledgebaseEntry` objects with the backend result. Later evidence about a
shared hit leaves the saved batch record, finished spans and exported metrics
unchanged. When a **new retrieval** returns the same list, `search`,
`searchAsync` and `searchKnowledgebase` check the latest provenance of up to
64 in-memory hits.

Guava's `ImmutableList.copyOf` can return the backend cache itself. Calling
`independent` again on that cache preserves the first tool call's record and
the limit on rechecking shared hits. If `forward` receives the same snapshot
as both arguments, it adds no evidence. Forwarding a different source can
still make a subsequent retrieval unknown or confirm a rejection.

The preview still contains at most 20 hits. A change to hit 21 can therefore
suppress the query, preview and count even though that hit never appears in
the preview. Beyond 64 hits, a previous count alone cannot certify the tail.
Reusing such a snapshot yields an unknown outcome unless a rejection is
confirmed. When building a fresh result, carry any known rejection from a
retained hit beyond that limit with `forward`, as described below.

For example, a tool call can succeed with one hit. If an adapter later uses
`KnowledgeTelemetry.forward` to pass an opaque source to a full view of the
original list, that hit becomes unknown unless it already has its own evidence.
Reusing the tool copy then records the duration with
`veadk.retrieval.outcome=unknown` and omits the query, documents and count.
A confirmed rejection makes the new retrieval fail. A verified independent
cache hit remains successful.

Known Viking failures include requests that return an empty list. An empty
response body, a non-object root, `data` or hit, or a non-null `result_list`
of the wrong type records `VikingInvalidResponse` without changing the result.

### Custom retrieval adapters

Use `com.volcengine.veadk.knowledgebase.KnowledgeTelemetry` while building the
result. Provenance follows object identity across threads and stays out of
user metadata and serialized entries. Use a fresh list for each composition.

- Preserve the original hit objects when possible. When rebuilding an entry,
  use `KnowledgeTelemetry.forwardHit(original, rebuilt)` during conversion.
  For a one-to-one conversion of an entire list, use
  `KnowledgeTelemetry.mapHits(source, mapper)`. It builds an immutable list
  and carries provenance during the business read, as the Viking backend does.
  A nonempty opaque list can be confirmed successful when every mapped hit
  has independent evidence of success. A rejected hit takes precedence.
  An opaque list with no evidence stays unknown, including when it is empty.
- For a reorder, return `KnowledgeTelemetry.forward(source, reordered)`.
  Use an immutable destination or `mutableResults()`. For batches of up to
  64 in-memory hits, `forward` matches each output to a distinct source
  occurrence by identity or a live chain of `forwardHit` conversions.
  The order of the outputs does not affect the match. Extra or unmatched
  hits leave the batch unknown, even in a short list. Only a literal null
  matches a null member. A missing or expired link cannot match it. Larger reorders
  without existing proof are unknown. Telemetry does not scan both lists
  or build an unbounded identity map to verify them.
  Pass only sources actually retained. If a known rejected hit survives at
  position 21, `KnowledgeTelemetry.forward(List.of(retainedHit), reordered)`
  passes that evidence without reading the next page. After filtering, omit
  discarded sources and carry only the retained hits' provenance.
- When combining sources into one fresh output, call `forward` for each
  retained source. A rejection determines the batch outcome in either order.
  Unverified hits from an unknown source remain unknown if selected later.
  This preserves the separate evidence of rejected hits and verified cache hits.
  For lazy outputs or hits beyond the 64-hit limit, carry the provenance of
  each selected hit during assembly as described below.
- When filtering an unknown batch, keep its provenance on unverified hits.
  For a hit the adapter read from an opaque list or beyond the inspected
  prefix, use `KnowledgeTelemetry.forward(parent, List.of(retainedHit))`
  before rebuilding it with `forwardHit`. This also applies to custom records
  and deserialized Viking hits. Converting an unregistered object does not
  establish success, even when the original appears in the first 20 hits.
  Mark an independently obtained cache hit with
  `KnowledgeTelemetry.independentHit(hit)` before mixing it in. This preserves
  its individual provenance even beyond the 64-hit registration limit.
- For a complete independent replacement, return
  `KnowledgeTelemetry.independent(cacheResults, knownCount)` using a count
  already available to the adapter. Lazy documents stay unread. For large
  in-memory results, use an immutable list or build the result with
  `KnowledgeTelemetry.mutableResults()` and call `independent` after filling it.
  An ordinary mutable list cannot prove that its tail is unchanged.
- A full `subList(0, size())` of a `mutableResults()` list or its view
  shares the parent's batch evidence, even if created before `forward`.
  Nested full views use the same registration. Creating a full view or
  forwarding the same evidence to it leaves the edit history intact.
  Partial ranges keep their own evidence.
  Inserting or removing members invalidates that evidence for the list and
  affected views. A filter that removes nothing leaves it intact.
  Replacements through the root or any overlapping view invalidate evidence
  for the affected range even if the size stays the same.
  For a nonempty view, telemetry can check up to 64 root edits since
  registration. Beyond that window it discards the batch evidence. An empty
  view cannot be affected by `set`, so it retains its success, failure or
  unknown outcome until a structural edit, even after more than 64 replacements.
  When evidence expires, telemetry checks up to 64 remaining hits already in
  memory. A valid batch can certify a null member. During individual checks
  a null member has no proof of its own, so the outcome stays unknown unless
  a rejection is confirmed. An unverified tail also stays unknown. Content
  previews are limited to 20 hits on success.

Viking keeps metadata as
`Map<String, String>` and fills missing `id` and `score` from `point_id` and
the original score, including zero. Existing metadata wins. Both API key and
AK/SK requests omit point IDs corrupted during decoding from the new metadata
and preview fields. API key requests honor the response charset. A valid
literal or JSON-escaped replacement character (U+FFFD) is preserved. A numeric
score is represented as a number in the document preview.

### Content and privacy

Both layers follow ADK's message capture setting. With tracing enabled,
successful searches include query and result previews by default. Set
`ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS=false` before starting the JVM to
disable previews and ADK tool and model message capture. Duration metrics
and confirmed success counts remain available. When capture is enabled,
ADK may record returned documents in tool and model spans even when
knowledge spans omit previews after a Viking error.

`gen_ai.retrieval.query.text` contains up to 1,024 characters.
`gen_ai.retrieval.documents` is a JSON string with up to 20 hits sharing
1,024 characters of text. IDs longer than 256 characters are omitted.
`veadk.knowledge.viking.request` and `veadk.knowledge.viking.response` contain
bounded JSON summaries.

Avoid sensitive collection names. Even with previews off, the Viking client
span and the `knowledge.client.operation.duration` histogram include
`gen_ai.knowledge.collection`. Removing it requires changes to both export pipelines.

- Drop the attribute from the client span in your trace pipeline.
- Filter it out of **every** metric view matching the histogram. With
  OpenTelemetry Java SDK 1.62.0, the default trace-based exemplar filter
  can still retain the name in a sampled exemplar's `filteredAttributes`.
  Also call `setExemplarFilter(ExemplarFilter.alwaysOff())` on the
  `SdkMeterProviderBuilder` before building the provider (disables exemplars
  for that provider), or remove the attribute from exemplars in your
  metrics export pipeline.

## Run the Project Examples

### Build the Project
In the repository root, run: `./mvnw clean -DskipTests package`

After building, the compiled artifacts needed by the examples will be generated in `example/target`.

Example sources are grouped by feature module:

- `example.basic`: minimal Agent, reusable Ark agent, and CLI runner.
- `example.skills`: local skills, remote Skills Sandbox, and non-blocking remote skill tasks.
- `example.knowledgebase`: Viking and OpenSearch knowledgebase examples.
- `example.memory`: Mem0 memory example.
- `example.web`: ADK Web startup example.

Run the Agent example. It builds an Ark-backed `Agent`, registers a Java
function tool, and calls `Runner.run(...)` directly:

```bash
export MODEL_AGENT_API_KEY="<your-ark-api-key>"
./mvnw -pl example -am -q compile exec:java -Dexec.mainClass=com.volcengine.veadk.example.basic.AgentExample
```

Run the local skills example. It loads a reimbursement policy skill from
`example/src/main/resources/skills` and pre-reviews a realistic expense claim:

```bash
export MODEL_AGENT_API_KEY="<your-ark-api-key>"
./mvnw -pl example -am -q compile exec:java -Dexec.mainClass=com.volcengine.veadk.example.skills.LocalSkillsExpenseReviewAgent
```

### Run the Example (CLI)
Entry class: `com.volcengine.veadk.example.basic.AgentCliRunner`.

Run it (without modifying the POM, directly via Maven Exec plugin coordinates):

```bash
./mvnw -pl example -am -q compile exec:java -Dexec.mainClass=com.volcengine.veadk.example.basic.AgentCliRunner
```

Interaction notes:
- After startup, follow the prompt to input messages and interact with `ArkAgent`.
- Type `quit` to exit.

### Run the Example (Web UI)
Start command:

```bash
./mvnw -pl example -am -q compile exec:java \
    -Dexec.mainClass=com.volcengine.veadk.example.web.AdkWeb
```

- Access URL: `http://localhost:8000`

### Run in IDE
- Import the Maven multi-module project using IntelliJ IDEA or Eclipse.
- Directly run the `main` method of `AgentCliRunner` or `AdkWeb`.
- Ensure the required environment variables are injected in your IDE run configuration (or start the IDE from a shell that has them set).
- If you need `web search`, `Viking Memory`, or `Viking Knowledgebase`, configure these environment variables:
  - `VOLCENGINE_ACCESS_KEY`: Volcengine AccessKey
  - `VOLCENGINE_SECRET_KEY`: Volcengine SecretKey
- For Viking data-plane calls, you can configure API keys instead of AK/SK:
  - `DATABASE_VIKING_API_KEY`: Viking Knowledgebase search API key
  - `DATABASE_VIKINGMEM_API_KEY`: Viking Memory search and add-session API key
- Explicit SDK API key parameters take precedence over the matching environment variable.
  Viking API keys cover Knowledgebase search, Memory search, and Memory add-session only.
  Collection management, Knowledgebase document ingestion, and TOS-backed `addDoc` still
  require AK/SK or IAM credentials.
- If you need `Mem0 Memory`, configure either a direct Mem0 API key:
  - `DATABASE_MEM0_API_KEY`: Mem0 API Key
  - `DATABASE_MEM0_BASE_URL`: Mem0 endpoint, for example `https://api.mem0.ai`
- Or configure Volcengine credentials and a Mem0 project/API key id so VeADK can resolve the Mem0 API key:
  - `VOLCENGINE_ACCESS_KEY`: Volcengine AccessKey
  - `VOLCENGINE_SECRET_KEY`: Volcengine SecretKey
  - `REGION`: Volcengine region, defaults to `cn-beijing`
  - `DATABASE_MEM0_PROJECT_ID`: Mem0 memory project id
  - `DATABASE_MEM0_API_KEY_ID`: optional Mem0 API key id
- If you need TLS Trace, besides AK/SK, also configure the TLS topic:
  - `OBSERVABILITY_OPENTELEMETRY_TLS_SERVICE_NAME`: ID of the TLS service trace log topic

Run the Mem0 memory example:

```bash
./mvnw -q install -DskipTests
./mvnw -pl example -am -q compile exec:java -Dexec.mainClass=com.volcengine.veadk.example.memory.Mem0MemoryAgent
```

## Related Projects
- Python version and documentation: [veadk-python](https://github.com/volcengine/veadk-python).

## Container image

The official SDK base image contains the VeADK Java JAR and its runtime
dependencies. See [Container image](docs/container-image.md) for release tags and
usage.

## Supported Feature Scope

The Java Agent provides a small, typed contract. It matches the Python package
at the user-entry level (`Agent.builder()`, model, tools, sub-agents,
memory/knowledgebase metadata), while Java records metadata from explicit
builder state and ADK public accessors instead of dynamically scanning object
internals.

The Java Agent does not currently support these Python-side capabilities:

- `runtime=codex/piagent`
- `enableResponses`
- `aio_sandbox`
- `enableA2ui`
- `enableTunnel`
- YAML or dynamic tool discovery

## FAQ
- Error on startup `Missing required configuration: <ENV_NAME>`: indicates a required environment variable is not set; please complete it according to the prompt.
- Unable to access memory/knowledgebase/search services: check AK/SK and network connectivity.
- Port occupied: if port `8000` is occupied, adjust via `--server.port` or in the startup parameters of `AdkWeb.main`.

## Security and privacy
This project takes security seriously.
For vulnerability reporting and supported versions, see [SECURITY.md](SECURITY.md)

## License
This project uses the Apache License 2.0; see the `LICENSE` file for details.

## AgentKit Runtime HTTP example

[Run a Java agent with AgentKit Simple App HTTP routes](docs/agentkit-runtime.md).
The example includes local startup, container packaging and HTTP contract tests.
Use an AgentKit CLI build with the `basic_java` lifecycle template for Java scaffolding and builds.

See [Built-in tools](docs/builtin-tools.md) for web fetch, parallel search, TTS, PowerPoint, Lark,
mobile use, and Vanna + ClickHouse setup.
