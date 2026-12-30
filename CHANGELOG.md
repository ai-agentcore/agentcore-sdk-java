# Release notes

## SDK 0.3.2 — 2026-12-30

- 托管 Skill 的下载和归档读取上限从 10 MiB 提高到 30 MiB。解压后的文件总大小上限仍为 50 MiB。

## SDK 0.3.1 — 2026-12-21

- LangChain4j 适配器使用默认 JDK 客户端访问明文 HTTP 模型地址时，固定使用 HTTP/1.1，避免代理拒绝 h2c 升级。HTTPS 仍使用原有协议协商。

## Collaboration 0.1.2 — 2026-12-21

- 修复 Java 协作工具读取任务事件、结果和子任务列表时无法解析顶层 JSON 数组的问题。保留对象响应及分页字段，兼容基础 SDK `0.1.3`。
- 协作模块支持 Team 和 Workspace Direct 任务的查询、启动、进度、文件、阻塞、失败与结果提交。保留旧 Team 请求和子任务工具。Workspace 需要平台授权和 Matrix 转发支持。

## SDK 0.3.0 — 2026-12-16

- 新增原生知识库检索入口 `core.knowledgeBase(knowledgeBaseId)`。
- 托管 MCP 支持 Modern 协议。Java MCP SDK 已升级到 `io.modelcontextprotocol.sdk:mcp:2.2.1`。如果项目通过直接依赖或 BOM 固定了旧版本，请移除旧版本约束或将 MCP 相关模块统一到 2.2.1。即使只使用旧协议或 stdio，运行时加载 2.0.1 也会导致 `NoClassDefFoundError`。

## SDK 0.1.9 — 2026-11-19

- 高代码本地调试支持省略 `matrixUrl` 的调试 Token。模型和 MCP 可继续使用平台网关，已有携带 Matrix 地址的纳管 Token 仍可使用。

## SDK 0.1.8 — 2026-11-19

- 绑定凭据使用的 Workload Access Token（WAT）在到期前 30 秒按需刷新。刷新遇到临时故障时，可继续使用仍有效且未被拒绝的旧票。
- AgentIdentityData 拒绝 WAT 时，清除缓存并换票重试一次。第二次也被拒绝时，清除该票并返回错误。
- 移除此前未发布的独立 Memory Plugin 源码和构建配置。

## SDK 0.1.7 — 2026-11-17

- Spring AI、LangChain4j 和 AgentScope 的 Memory 适配器支持通过 ContextMemoryBinding 使用基础 Context Memory 客户端检索记忆和写入本轮对话事件。
- 保留原有 MemoryContext 构造方法和写回行为；自动写回仍需显式开启，仅保存正常完成的本轮用户输入和最终文本答案。
- 检查逐事件写入回执，失败时记录请求 ID；更新框架用法示例与普通、流式、取消和并发回归测试。

## SDK 0.1.6

- Add native Context Memory CreateEvents, paginated ListEvents and rich SearchMemories using context credentials, independent scope dimensions and explicit uncertain-write errors.
- Add the optional plugin's native adapter while preserving gateway constructors and existing MemoryStore APIs.
- Require aligned core 0.1.6 from the plugin because released 0.1.5 does not export the native client. Plugin and collaboration retain their independent versions.

## SDK 0.1.5 — 2026-11-03

- 支持通过环境变量选择默认模型和 AgentSpec，以及批量加载多个 MCP 和带独立版本的 Skill。
- 显式资源参数保持优先，默认模型和版本不跨资源继承；新增使用示例和配置解析、公共入口回归测试。

## SDK 0.1.4 — 2026-10-30

- 平台 MCP 调用从当前请求上下文透传 WAT，按请求隔离身份；直接连接第三方 MCP 时不自动附加平台身份。
- 支持每次 MCP 工具调用传入业务 Header，并在同一请求内复用 MCP 会话，请求结束后关闭会话。
- 框架工具适配器保留调用时的请求上下文，使工具调用使用对应入站请求的身份。

## Collaboration 0.1.1 — 2026-10-22

- 新增房间附件下载与发送工具，按当前房间中的 Matrix Event ID 下载附件到工作区，并将本地文件或图片作为原生 Matrix 消息回复。
- 内置 `room-files` Skill；文件解析和图片理解继续使用应用已有的工具，无需加入 Team 即可处理房间文件。
- 支持取消下载时关闭输入流并清理临时文件；发送结果不确定时保留事务信息，避免盲目重传导致重复消息。
- 依赖已发布的基础 SDK `0.1.3`，包含 Task Service 明文 HTTP/1.1 修复；本次不重新发布基础 SDK。

## 0.1.3 — 2026-10-19

- 新增响应式 Agent 模版读取入口 `core.templates().get()`，按指定版本或 `latest` 标签加载 Workspace 中的模版。
- 通过 `template.instruction()` 获取主 Agent 的 Prompt，通过 `loadSkills()` 按需加载随包静态 Skill 和引用的云端 Skill；模型仍由应用独立选择。
- Skill 加载支持并发复用和成功结果缓存，物化目录随 Core 关闭而清理，复用已有 Skill 和框架工具接口。
- 补充 LangChain4j 使用示例和 HTTP 协议回归测试。

## 0.1.2 — 2026-10-19

- 明文 HTTP 请求使用 HTTP/1.1，避免默认 h2c 升级被 AgentCore Task Service 网关拒绝并返回 HTTP 426，恢复原生协作中的任务查询、接单、文件上传和结果提交。HTTPS 保持原有协议协商。
- 新增协议回归测试，覆盖 JSON、SSE、multipart 上传及文件下载。

## 0.1.1 — 2026-10-18

- Memory 写入默认改为异步提取，`addMemories()` 和 `addMessages()` 返回值的 `data.taskId` 为任务 ID。原先依赖 `data.memories` 的调用需使用带 `sync` 参数的重载并传入 `true`。
- 新增 `getMemoryTask(taskId)`，用于查询提取进度、记忆 ID 和任务错误。
- Spring AI、LangChain4j 和 AgentScope 的记忆回写改为等待任务受理，不等待提取完成。回写开关、消息范围和错误处理方式保持不变。
