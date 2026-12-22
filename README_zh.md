# veadk-java

一款集成火山引擎强大能力的开源智能体（Agent）开发工具包。

## 快速开始

### 环境要求
- JDK `17` 或以上版本

```xml
<dependency>
    <groupId>com.volcengine.veadk</groupId>
    <artifactId>veadk-java</artifactId>
    <version>0.0.2</version>
</dependency>
```

### Agent

建议优先使用 `Agent.builder()` 作为 VeADK 的 Java 入口。它仍复用 ADK Java
`LlmAgent` 的执行链路，同时补充 VeADK 默认值和可被集成侧读取的 metadata。

```java
import com.volcengine.veadk.Agent;

Agent agent = Agent.builder()
    .name("quickstart-agent")
    .description("回答用户问题。")
    .instruction("你是一个有帮助的助手。")
    .model("doubao-seed-2-1-pro-260628")
    .modelApiKey(System.getenv("MODEL_AGENT_API_KEY"))
    .build();
```

没有显式 provider 时，VeADK 和 veadk-python 一样默认走 OpenAI-compatible 路径。
可以通过 `modelApiKey(...)` 显式传入 API key；如果不传，则从环境变量
`MODEL_AGENT_API_KEY` 读取。默认 base URL 是 Ark 的 OpenAI-compatible endpoint；
需要使用 OpenAI 官方、LiteLLM Proxy 或其他兼容网关时，可使用
`modelApiBase(...)` / `modelBaseUrl(...)`。

OpenAI-compatible endpoint 也可以用同一套配置方式，业务代码不需要自己创建 ADK
`BaseLlm`：

```java
Agent agent = Agent.builder()
    .name("openai-agent")
    .instruction("你是一个有帮助的助手。")
    .model("openai/gpt-4o")
    .modelApiKey(System.getenv("OPENAI_API_KEY"))
    .modelBaseUrl("https://api.openai.com/v1")
    .build();
```

只有需要 Ark 专用 `ArkLlm` 适配器时，才显式指定 `modelProvider("ark")`：

```java
Agent agent = Agent.builder()
    .name("ark-agent")
    .modelProvider("ark")
    .model("doubao-seed-2-1-pro-260628")
    .modelApiKey(System.getenv("MODEL_AGENT_API_KEY"))
    .modelApiBase("https://ark.cn-beijing.volces.com/api/v3")
    .build();
```

如果使用 LiteLLM Proxy 或内部 OpenAI-compatible 网关，把 base URL 指到对应 endpoint
即可。模型名本身带 provider 路由信息时，可以显式指定 `modelProvider("openai")`：

```java
Agent agent = Agent.builder()
    .name("litellm-agent")
    .modelProvider("openai")
    .model("anthropic/claude-sonnet-4")
    .modelApiKey(System.getenv("LITELLM_API_KEY"))
    .modelBaseUrl("http://localhost:4000/v1")
    .build();
```

如果你希望自己控制模型配置，也可以直接传入 ADK `BaseLlm` 实例：

```java
import com.google.adk.models.BaseLlm;
import com.volcengine.veadk.Agent;
import com.volcengine.veadk.model.ArkLlm;

BaseLlm model = new ArkLlm("doubao-seed-2-1-pro-260628");

Agent agent = Agent.builder()
    .name("custom-model-agent")
    .instruction("你是一个有帮助的助手。")
    .model(model)
    .build();
```

metadata 通过类型化 extractor 输出。VeADK `Agent` 会读取
`Agent.metadataSnapshot()`；普通 ADK `LlmAgent` 会降级使用 ADK public getter。

```java
import com.volcengine.veadk.AgentMetadata;
import com.volcengine.veadk.AgentMetadataExtractor;

AgentMetadata metadata = AgentMetadataExtractor.extract(agent);
System.out.println(metadata.tools());
```

如果需要简单的阻塞式交互入口，可以使用 VeADK runner 便捷 API：

```java
import com.volcengine.veadk.Runner;

String answer = new Runner(agent).run("你好");
```

#### 本地 Skills

本地 skills 通过 ADK Java 的 `SkillToolset` 支持。配置
`Agent.builder().skills(...)` 后，VeADK Java 会自动注入一个 `SkillToolset`；如果
用户已经通过 `tools(...)` 显式传入 `SkillToolset`，则不会重复注入。

一个 skill 是包含必需 `SKILL.md` 文件的目录：

```text
skills/
  expense-policy-reviewer/
    SKILL.md
    references/
    assets/
    scripts/
```

`SKILL.md` 必须以 frontmatter 开头，且其中的 `name` 需要与 skill 目录名一致：

```markdown
---
name: expense-policy-reviewer
description: 根据公司制度审核员工报销申请。
---

根据报销制度进行判断，并输出简洁的预审结论。
```

可以传入 skills 根目录、单个 skill 目录、`SKILL.md`/`skill.md` 文件，或显式的 ADK
`SkillSource`：

```java
import java.nio.file.Path;

Agent agent = Agent.builder()
    .name("expense-review-agent")
    .instruction("回答制度问题前先使用本地 skills。")
    .modelName("doubao-seed-2-1-pro-260628")
    .skills(Path.of("example/src/main/resources/skills"))
    .skillsMode("local")
    .build();
```

`skills(...)` 支持以下条目：

- `Path` 或 `String`：本地文件系统路径。包含 `SKILL.md` 或 `skill.md` 的目录会被
  视为单个 skill；否则该目录会被视为包含多个 skill 子目录的 skills root。
- `SkillSource`：任意 ADK Java skill source，例如 `LocalSkillSource` 或
  `ClassPathSkillSource`。

多个 skill 条目会按传入顺序合并。如果多个条目暴露同名 skill，后传入的条目在
`list_skills` 和 `load_skill` 中都会覆盖先传入的条目。

如果 skill 打包在应用 resources/classpath 中，可以显式传入 ADK 的 classpath source：

```java
import com.google.adk.skills.ClassPathSkillSource;

Agent agent = Agent.builder()
    .name("classpath-skill-agent")
    .skills(new ClassPathSkillSource("skills"))
    .skillsMode("local")
    .build();
```

远端 skill source 的元信息和 skill 包可以通过 `VeSkillSource` 暴露给 ADK Java
`SkillToolset`。source ID 可以是 AgentKit Skill Space（`ss-...`），也可以是
SkillHub space（`sp-...`）：

```java
import com.google.adk.tools.skills.SkillToolset;
import com.volcengine.veadk.skills.VeSkillSource;

Agent agent = Agent.builder()
    .name("remote-skill-agent")
    .tools(new SkillToolset(new VeSkillSource(System.getenv("SKILL_SOURCE_ID"))))
    .build();
```

`SkillToolset` 会在每次 LLM 请求时重新读取 source 元信息，因此本地文件变化、远端
元信息或版本变化会在下一次请求中生效，无需重建 Agent。刷新失败会直接返回给本次请求，
不会静默复用过期元信息。

如果要委托 Skills Sandbox 执行，传入 AgentKit Skill Space ID，并只暴露 `execute_skills`
工具：

```java
import com.volcengine.veadk.tools.builtin.sandbox.ExecuteSkillsTool;

Agent agent = Agent.builder()
    .name("remote-sandbox-agent")
    .skills(System.getenv("SKILL_SPACE_ID"))
    .skillsMode("skills_sandbox")
    .tools(new ExecuteSkillsTool())
    .build();
```

Sandbox 工具调用失败时会返回结构化错误。Agent 可以读取 `error.code`、
`error.message`、`error.suggestion` 和 `error.retryable` 来解释失败原因或判断是否重试：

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

`McpRouterToolset` 通过 ADK Java 的 Streamable HTTP MCP 客户端接入火山引擎 MCP
Router，并把 Router 聚合的工具暴露给 Agent：

```java
import com.volcengine.veadk.tools.builtin.mcp.McpRouterToolset;

Agent agent = Agent.builder()
    .name("mcp-router-agent")
    .tools(McpRouterToolset.create())
    .build();

try {
    new Runner(agent).run("调用天气工具查询北京天气。");
} finally {
    agent.close().blockingAwait();
}
```

使用 `TOOL_MCP_ROUTER_URL` 配置 Router 地址；可选的
`TOOL_MCP_ROUTER_API_KEY` 会作为 Bearer Token 发送。只希望暴露部分工具时，可调用
`McpRouterToolset.create(url, apiKey, allowedToolNames)`。关闭 Agent 时会同步关闭 MCP
会话。

#### 短期记忆

短期记忆表示会话级上下文。把它配置在 Agent 上，并在追问时复用同一个
`userId` 和 `sessionId`：

```java
import com.volcengine.veadk.Agent;
import com.volcengine.veadk.Runner;
import com.volcengine.veadk.memory.ShortTermMemory;

ShortTermMemory shortTermMemory = ShortTermMemory.builder()
    .local()
    .numRecentInvocationsToKeep(3)
    .build();

Agent agent = Agent.builder()
    .name("memory_agent")
    .instruction("Remember what the user tells you.")
    .modelName("doubao-seed-2-1-pro-260628")
    .shortTermMemory(shortTermMemory)
    .build();

Runner runner = new Runner(agent, "memory_demo");

runner.run("user_1", "session_1", "我叫小明。");
runner.run("user_1", "session_1", "我叫什么？");
```

`numRecentInvocationsToKeep(...)` 只限制每次发送给模型的历史范围。会话服务仍会保存
完整事件历史，并且窗口边界不会拆开工具调用及其响应。

Mem0 默认异步保存：调用完成只表示 Mem0 已接受请求，新记忆不保证立即可检索。如果下一步
操作必须等待 Mem0 完成请求处理，请使用同步模式；确切的可检索时间仍取决于所配置服务的
一致性保证：

```java
import com.volcengine.veadk.memory.mem0.Mem0MemoryService;

Mem0MemoryService memoryService = Mem0MemoryService.builder()
    .appName("memory_agent")
    .writeMode(Mem0MemoryService.WriteMode.SYNCHRONOUS)
    .build();
```

metadata 输出包含：

- Agent 基础字段：`id`、`name`、`description`、`instructionSummary`、`modelName`、
  `autoSaveSession`。
- `tools`：工具名及来源。`explicit` 表示用户通过
  `Agent.builder().tools(...)` 传入；`auto` 表示 builder 根据 VeADK 组件自动注入，
  例如 `loadKnowledgebase`、`loadMemory` 或 `SkillToolset`；`adk` 表示从普通
  ADK `LlmAgent` 降级提取。
- `subAgents`：每个子 Agent 使用同样的 metadata 结构。
- `components`：稳定组件槽位，包括 `knowledgebase`、`longTermMemory`、
  `shortTermMemory`、`tracer`、`toolset`、`plugin`。
- `searchSources`：`web`、`knowledge`、`memory`，每项包含 `enabled` 状态和对应工具名。
  规范工具名是 `web_search`、`loadKnowledgebase`、`loadMemory`。

### 模型凭证
自动创建模型适配器或调用 `ArkLlm` 的示例需要模型凭证，解析顺序如下：

- `modelApiKey(...)`：builder 上显式传入的 API key。
- `MODEL_AGENT_API_KEY`：环境变量中的模型原始 API key。
- `MODEL_AGENT_API_KEY_ID`：Ark API key ID。配置后，VeADK 会通过 Ark OpenAPI
  解析出原始 key。
- `MODEL_AGENT_API_KEY_NAME`：Ark API key 名称。配置后，VeADK 会通过 Ark OpenAPI
  解析出原始 key。
- 火山 AK/SK fallback：未配置 key 值或 key 名称时，VeADK 会通过 Ark OpenAPI 解析账号
  下的第一个 Ark API key。

Ark OpenAPI fallback 需要：

- `VOLCENGINE_ACCESS_KEY`
- `VOLCENGINE_SECRET_KEY`
- 可选：`VOLCENGINE_SESSION_TOKEN` 或 `VOLC_SESSIONTOKEN`
- 可选：`REGION`，默认 `cn-beijing`
- 可选：`MODEL_AGENT_PROJECT_NAME`，默认 `default`
- 可选：`CLOUD_PROVIDER=byteplus`，用于 BytePlus 控制面路由
 
示例设置（macOS / Linux）：

```bash
export MODEL_AGENT_API_KEY="<your-ark-api-key>"
```

## 知识库检索

| 观测范围 | Span | 耗时直方图（秒） |
| --- | --- | --- |
| 一次完整检索，包含客户端耗时 | `retrieval`（INTERNAL） | `gen_ai.retrieval.duration` |
| 一次 Viking 搜索请求 | `knowledge_search_knowledge`（CLIENT） | `knowledge.client.operation.duration` |

通过 `KnowledgeBase.search`、`searchAsync` 或 `searchKnowledgebase` 记录外层 Span。
创建 `Single` 时不发起检索，每次订阅（包括重试）按实际执行单独计量。
父 Span 和 Baggage 取自执行时的上下文。复用冷 `Single` 时不会沿用创建它的线程当时的链路。
普通 `subscribeOn` 不会自动传递订阅线程的上下文。已有线程池时，可使用
`Schedulers.from(Context.taskWrapping(executor))` 显式传递。

取消订阅会结束其执行上下文中仍在进行的观测，包括嵌套检索。
创建冷查询的请求被取消时，不影响其他请求独立发起的订阅。
遥测按取消时刻异步导出。如果阻塞的后端忽略中断，请求仍可能在取消后返回。
已取消的订阅会在转换工具响应前丢弃迟到结果。Span 和耗时指标都从采样前开始计时。
成功或异常结束时，Span 的结束时间等于起点加上直方图记录的同一段单调时钟耗时，
即使 SDK 的时钟有偏移也保持一致。如果在采样或初始化期间取消，客户端 Span 会在初始化完成后按原取消时刻结束。

外层检索按实际返回的命中判定结果。即使先前请求失败，独立的缓存兜底仍可成功。

| 结果 | 检索 Span | 耗时直方图 |
| --- | --- | --- |
| 确认成功 | 记录 `veadk.retrieval.result_count`（包括零）及允许采集的预览 | 无错误或未知标签 |
| 确认失败 | 状态为 ERROR，记录 `error.type`，省略命中数和预览 | `error.type` |
| 未知 | 状态为 UNSET，记录 `veadk.retrieval.outcome=unknown`，省略错误、命中数和预览 | `veadk.retrieval.outcome=unknown` |

未知结果只统计耗时，不计入成功或失败。只要确认返回列表中有一条被拒绝的命中，整批就记为失败。
仅凭前 20 条正常不能判定整批成功。检索预览最多检查内存中的 20 条现有命中，不会为判断结果
读取自定义列表的分页数据。若无法确认自定义列表或剩余命中的来源，结果记为未知。
同步检索返回 null 时也记为未知，异步接口仍以 `NullPointerException` 报错。
工具制作不可变副本时保留未知状态，包括空结果。如果复制时遇到被拒命中，整批记为失败，无需再次读取。

工具返回的不可变列表固定了成员及其顺序，列表中的 `KnowledgebaseEntry` 对象仍与后端结果共享。
共享命中的来源信息发生变化时，原副本保存的批次记录、已结束的 Span 和已导出的指标保持不变。
**再次检索**返回同一份副本时，`search`、`searchAsync` 和 `searchKnowledgebase` 都会核验内存中
最多 64 条命中的最新来源。

Guava 的 `ImmutableList.copyOf` 可能直接返回后端缓存列表。对该缓存再次调用 `independent` 时，
首次工具调用的批次记录和共享命中的核验上限都保持不变。若 `forward` 两个参数是同一份工具副本，
此次转发不会增加来源信息。转发其他来源时，新增的凭据仍可使后续检索记为未知或确认失败。

正文预览仍限前 20 条。第 21 条命中虽然不会出现在预览里，其来源变化仍可能使本次检索省略查询、预览和命中数。
副本超过 64 条时，仅凭历史计数无法确认尾部命中的当前来源。再次使用该副本时，除非已确认存在被拒命中，
否则结果记为未知。组装新结果时，若已知保留了核验范围外的被拒命中，请按下文说明用 `forward` 传递其来源。

例如，工具首次检索成功并返回一条命中。若适配器随后用 `KnowledgeTelemetry.forward` 将不透明来源
转发给原列表的完整视图，缺少独立凭据的共享命中会变为未知。此时复用工具副本的新检索只记带
`veadk.retrieval.outcome=unknown` 标签的耗时，省略查询、文档和命中数。若确认命中被拒，新检索记为失败。
已确认来自独立缓存的命中仍记为成功。

现有 API 返回空列表的已知 Viking 错误也按失败记录。响应体为空，根节点、`data` 或命中项不是对象，
或 `result_list` 既非 null 也非数组时，记录 `VikingInvalidResponse`，返回的列表保持不变。

### 自定义检索适配器

构造结果时使用 `com.volcengine.veadk.knowledgebase.KnowledgeTelemetry` 传递来源。
来源按对象身份跨线程保留，不写入用户元数据或序列化结果。每次组合结果时请使用新列表。

- 尽量保留原命中对象。重建条目时，在转换处调用 `KnowledgeTelemetry.forwardHit(original, rebuilt)`。
  如果需要对整批命中做一对一转换，可像 Viking 后端一样使用 `KnowledgeTelemetry.mapHits(source, mapper)`，
  在业务读取时传递来源并生成不可变列表。对于非空的不透明列表，若每条转换后的命中都有独立的
  成功凭据，整批可确认成功。被拒命中优先判定为失败。没有凭据的不透明列表仍记为未知，包括空列表。
- 重排时返回 `KnowledgeTelemetry.forward(source, reordered)`，只传入实际保留的来源。
  目标可使用不可变列表或 `mutableResults()`。对于不超过 64 项的内存批次，`forward` 按对象身份或
  仍有效的 `forwardHit` 转换链进行整体匹配，每个来源位置只能使用一次，结果与目标排列顺序无关。
  即使是短列表，若有多余或无法匹配的命中，整批也记为未知。只有真实的 null 元素才能匹配原列表的 null，
  缺失或已失效的映射不能代替它。更大批次的重排若无现成凭据则记为未知，遥测不会为核验而遍历
  两个大列表或建立大小不受限的身份映射。
  若已知第 21 条是被拒的原始命中，可用 `KnowledgeTelemetry.forward(List.of(retainedHit), reordered)`
  传递这一信息，无需读取下一页。过滤后只传递保留项的来源，避免把已丢弃的错误传给缓存条目。
- 将多份来源合到同一个新列表时，对每份保留的来源分别调用 `forward`。只要有被拒命中，无论调用顺序
  如何，整批都记为失败。之后单独筛出未知来源中未经确认的条目时，这些条目仍记为未知。被拒命中和
  已确认的独立缓存各自保留原有凭据。对于惰性输出或超过 64 项核验范围的命中，请在构造结果时按下文
  的方法逐项传递来源。
- 过滤未知批次时，未能确认来源的条目仍应保留原批次的未知状态。若适配器从不透明列表或检查范围外
  取到了这样的条目，先用 `KnowledgeTelemetry.forward(parent, List.of(retainedHit))` 传递来源，
  再用 `forwardHit` 重建。自定义 record 和反序列化的 Viking 命中也适用。即使原件出现在前 20 项中，
  转换未登记的对象也不能证明成功。将已确认独立的缓存项混入前，调用 `KnowledgeTelemetry.independentHit(hit)`
  逐项标记。即使超出批次登记的前 64 项，这些命中也能保留独立来源。
- 结果全部由独立缓存替换时，用已有的命中数返回
  `KnowledgeTelemetry.independent(cacheResults, knownCount)`，无需加载惰性文档。
  对于较长的内存列表，可使用不可变列表，或用 `KnowledgeTelemetry.mutableResults()` 创建可变列表，
  填充完成后再调用 `independent`。普通可变列表无法证明尾部没有被替换。
- 对 `mutableResults()` 创建的列表或其视图调用 `subList(0, size())` 时，即使先创建完整子视图再调用
  `forward`，子视图也与父列表共享批次凭据。嵌套的完整视图沿用同一登记。
  创建完整视图或向它转发同一份凭据都不会重置编辑历史。
  部分范围的视图各自保留凭据。
  增删成员会使列表和受影响视图的凭据失效，过滤时若没有删除任何成员，凭据继续有效。
  即使长度不变，通过根列表或重叠视图替换成员也会使受影响范围的凭据失效。
  对于非空视图，遥测最多回查自登记起的 64 次根列表编辑，超过此范围会丢弃原批次凭据。
  空视图没有可被 `set` 替换的成员，因此只要没有发生结构性修改，即使替换超过 64 次，
  也会保留原有的成功、失败或未知状态。凭据失效后，遥测最多核验已在内存中的 64 个剩余成员。
  有效的批次凭据可覆盖 null 成员。逐项核验时，null 没有独立凭据，除非确认存在被拒命中，
  否则结果记为未知。无法确认的尾部也记为未知。仅在成功时采集正文预览，最多预览 20 条。

Viking 保持元数据的 `Map<String, String>` 类型，
根据 `point_id` 和原始分数补入缺失的 `id` 和 `score`，包括零分。已有元数据优先。
使用 API Key 或 AK/SK 时，若 `point_id` 在解码时发生替换，则不补入该 ID，也不在预览中记录它。
API Key 响应按声明的字符集解码。合法编码或经 JSON 转义的替换字符（U+FFFD）会保留。
可解析为有效数字的分数在文档预览中以数值表示。

### 正文与隐私

两层埋点沿用 ADK 的消息采集开关。启用追踪后，成功的检索默认包含查询和结果预览。
在启动 JVM 前设置 `ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS=false`，可同时关闭检索预览
和 ADK 工具及模型的消息正文采集。耗时指标和成功检索的命中数仍会保留。
开启正文采集时，即使知识库 Span 在 Viking 报错后省略了预览，
ADK 仍可能在工具和模型 Span 中记录返回给应用的文档。

`gen_ai.retrieval.query.text` 最多保留 1,024 个字符。`gen_ai.retrieval.documents` 为 JSON 字符串，
最多包含 20 条命中，正文合计最多 1,024 个字符。超过 256 个字符的标识符会被省略。
`veadk.knowledge.viking.request` 和 `veadk.knowledge.viking.response` 记录有长度限制的 JSON 摘要。

请避免在集合名中使用敏感信息。即使关闭预览，Viking 客户端 Span 和
`knowledge.client.operation.duration` 直方图仍包含集合名（`gen_ai.knowledge.collection`）。
如需在导出前移除集合名，请同时处理链路和指标。

- 在链路导出流程中移除客户端 Span 的集合名属性。
- 在匹配该直方图的**所有**指标视图中排除集合名。OpenTelemetry Java SDK 1.62.0
  默认按链路采样状态记录 exemplar，采样后仍可能在 exemplar 的 `filteredAttributes` 中保留集合名。
  还需在构建前对 `SdkMeterProviderBuilder` 调用 `setExemplarFilter(ExemplarFilter.alwaysOff())`，
  关闭该 provider 的所有 exemplar，或在指标导出流程中移除 exemplar 中的集合名属性。

## 运行项目示例

### 构建项目
在仓库根目录执行：`./mvnw clean -DskipTests package`

构建完成后，`example/target` 会生成示例所需的编译产物。

运行 Agent 示例。它会构建一个使用 Ark 模型的 `Agent`，注册一个 Java 函数工具，并直接
调用 `Runner.run(...)`：

```bash
export MODEL_AGENT_API_KEY="<your-ark-api-key>"
./mvnw -pl example -am -q compile exec:java -Dexec.mainClass=com.volcengine.veadk.example.AgentExample
```

运行本地 skills 示例。它会从 `example/src/main/resources/skills` 加载报销制度
skill，并对一笔真实风格的报销申请做预审：

```bash
export MODEL_AGENT_API_KEY="<your-ark-api-key>"
./mvnw -pl example -am -q compile exec:java -Dexec.mainClass=com.volcengine.veadk.example.LocalSkillsExpenseReviewAgent
```

### 运行示例（CLI）
示例入口：`com.volcengine.veadk.example.AgentCliRunner`。

运行方式（无需修改 POM，直接通过 Maven Exec 插件坐标）：

```bash
./mvnw -pl example -am -q compile exec:java -Dexec.mainClass=com.volcengine.veadk.example.AgentCliRunner
```

交互说明：
- 启动后按提示输入对话内容，与 `ArkAgent` 进行交互。
- 输入 `quit` 退出。

### 运行示例（Web UI）
启动命令：

```bash
./mvnw -pl example -am -q compile exec:java \
    -Dexec.mainClass="com.google.adk.web.AdkWebServer" \
    -Dexec.args="--adk.agents.source-dir=example/target --server.port=8000"  
```

- 访问地址：`http://localhost:8000`

### 在 IDE 中运行
- 使用 IntelliJ IDEA 或 Eclipse 导入 Maven 多模块工程。
- 直接运行 `AgentCliRunner` 或 `AdkWeb` 的 `main` 方法即可。
- 确保在 IDE 的运行配置中注入必需环境变量（或使用 shell 启动 IDE）。
- 如果需要使用web search、viking memory、viking knowledgebase，需要配置环境变化：
  - VOLCENGINE_ACCESS_KEY：火山引擎AccessKey
  - VOLCENGINE_SECRET_KEY：火山引擎SecretKey
- 如果需要使用 Mem0 Memory，可以直接配置 Mem0 API Key：
  - `DATABASE_MEM0_API_KEY`：Mem0 API Key
  - `DATABASE_MEM0_BASE_URL`：Mem0 服务地址，例如 `https://api.mem0.ai`
- 也可以配置火山 AK/SK 和 Mem0 项目信息，由 VeADK 自动解析 Mem0 API Key：
  - `VOLCENGINE_ACCESS_KEY`：火山引擎 AccessKey
  - `VOLCENGINE_SECRET_KEY`：火山引擎 SecretKey
  - `REGION`：火山引擎 Region，默认 `cn-beijing`
  - `DATABASE_MEM0_PROJECT_ID`：Mem0 记忆项目 ID
  - `DATABASE_MEM0_API_KEY_ID`：可选，Mem0 API Key ID
- 如果需要使用TLS Trace，除了AK/SK，还需要配置TLS Topic
  - OBSERVABILITY_OPENTELEMETRY_TLS_SERVICE_NAME：TLS服务trace日志主题的id

运行 Mem0 记忆示例：

```bash
./mvnw -q install -DskipTests
./mvnw -pl example -am -q compile exec:java -Dexec.mainClass=com.volcengine.veadk.example.Mem0MemoryAgent
```

## 相关项目
- Python 版本与文档参考：[veadk-python](https://github.com/volcengine/veadk-python)。

## 当前功能范围

Java Agent 当前提供小而稳定的类型化契约。它在用户入口上对齐 Python 版本
（`Agent.builder()`、模型、工具、sub-agents、memory/knowledgebase metadata），但
metadata 来自 builder 阶段记录的显式状态和 ADK public getter，不通过运行时反射扫
对象内部字段。

Java Agent 当前不支持以下 Python 侧能力：

- `runtime=codex/piagent`
- `enableResponses`
- `aio_sandbox`
- `enableA2ui`
- `enableTunnel`
- YAML 或动态工具发现

## 常见问题
- 启动时报错 `Missing required configuration: <ENV_NAME>`：表示必需环境变量未设置，请根据提示进行补全。
- 无法访问内存/知识库/搜索服务：请检查 AK/SK 与网络连通性。
- 端口占用：如 `8000` 端口被占用，可通过`--server.port`或者`AdkWeb.main`中调整启动参数。

## 许可证
本项目使用 Apache License 2.0，详见 `LICENSE` 文件。

## AgentKit Runtime HTTP 示例

[通过 AgentKit Simple App HTTP 接口运行 Java Agent](docs/agentkit-runtime.md)，
包含本地启动、容器封装与 HTTP 契约测试。Java 脚手架和构建需使用包含 `basic_java` 生命周期模板的 AgentKit CLI。

Web 抓取、并行搜索、TTS、PPT、飞书、云手机及 Vanna + ClickHouse 的接入方式见
[内置工具说明](docs/builtin-tools.md)。
