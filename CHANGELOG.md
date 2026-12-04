# 变更记录

记录关键变更；历史由人和 Agent 共同维护。

## Unreleased

- 解决 [PR #37](https://github.com/volcengine/veadk-java/pull/37) 与 main `43ebd66` 的 `ArkLlm` 冲突：复用 main 的流式观测 HTTP 客户端，同时保留 PR 的逐尝试响应 ID 捕获，避免冲突处理丢失响应 ID 或 TPOT。影响范围为 core 模型适配与追踪；对外接口、数据结构和依赖未新增，规格/契约无需额外更新。
  - 回归入口：[ModelResponseIdTest.streamingResponseIdAndTpotSurviveTogether](core/src/test/java/com/volcengine/veadk/model/ModelResponseIdTest.java)，验证同一次受控 HTTP/SSE 调用保留 `gen_ai.response.id` 的响应头优先级及有效 TPOT；相关来源为 PR #37 与 [PR #38](https://github.com/volcengine/veadk-java/pull/38)。
  - 验证：JDK 17；模型/追踪定向测试 167 项全部通过，编译与 Spotless 通过。`./mvnw -B verify` 执行 529 项，2 项失败、0 errors/skips：`A2AExecutionLifecycleTest.timeoutCancelsModel` 与 `interruptedProducerCancelsWorkAndRejectsDuplicateExecution`；同两项失败在 main `43ebd66` 定向执行该类时复现（6 项，2 项失败）。
  - 补充验证：`./mvnw -B -pl example -am '-Dtest=AgentKit*Test' -Dsurefire.failIfNoSpecifiedTests=false verify` 通过；example 23 项测试及匹配的 core 15 项测试全部通过，两个模块的打包与 Javadoc 通过。该定向命令不替代失败的全量门禁。
  - 已知限制：全量门禁仍失败；本次仅解决分支冲突，未修复基线 A2A 取消问题，也未重新执行真实云模型验收；PR 已记录的原需求验收缺口继续保留。尚未合并或发布。
