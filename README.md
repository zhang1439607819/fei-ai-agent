# Fei AI Agent — 企业级知识与任务执行智能体平台

基于 **Java 21 · Spring Boot 3.5 · Spring AI · PostgreSQL (pgvector) · Redis · MCP · Vue 3 · Docker** 构建的企业级 AI Agent 平台，面向私有知识库问答、多源资料调研与可核实方案交付。

## 执行架构流程图

```mermaid
flowchart TD
    U["1. 用户输入任务 (Vue 3 工作台)"] --> N["Nginx 无缓冲反向代理 (SSE)"]
    N --> C["AiController 创建 SseEmitter"]
    C --> RC["RunCoordinator: Semaphore 并发限流 + 签发 runId / CancelToken"]
    RC --> POOL["提交至独立有界线程池 agentTaskExecutor"]

    subgraph CTX["上下文工程与任务规划"]
        POOL --> MEM["HybridSessionStore: Redis 缓存 / PostgreSQL 读取多轮历史"]
        MEM --> COMP["ContextCompactionService: 超窗压缩为 Rolling Summary"]
        COMP --> ROUTE{"TaskPlanner 复杂度判断"}
        ROUTE -- "简单问询 / 闲聊" --> THINK
        ROUTE -- "复合任务" --> PLAN["生成结构化 TaskPlan 并推送 SSE plan 事件"]
        PLAN --> THINK
    end

    subgraph LOOP["ReAct 并发执行循环 (受 CancelToken 与 maxSteps 保护)"]
        THINK["think(): 流式调用 LLM，实时推送 text 增量"] --> NEED{"是否调用工具?"}
        NEED -- "是" --> PAR["act() -> ParallelToolExecutor: 独立线程池并发 + 单工具 15s 超时"]
        PAR --> GUARD["LoopDetector 防死循环 + ResilientToolCallback 会话级熔断"]
        GUARD --> TOOLS["执行工具: Agentic RAG(pgvector+BM25+RRF) / 联网与MCP / 生成PDF"]
        TOOLS --> TRUNC["ToolOutputTruncator: 超长输出落盘归档并裁剪上下文"]
        TRUNC --> UPD["更新 TaskPlan 进度，推送 tool / plan 事件"]
        UPD --> CANCEL{"用户是否点击停止?"}
        CANCEL -- "否" --> THINK
        CANCEL -- "是 (Redis 跨实例标记)" --> STOP["Disposable 中断上游流，状态置为 CANCELLED"]
    end

    NEED -- "否 / 调用 doTerminate" --> SAVE["持久化消息与审计至 PG，删除 Redis 缓存"]
    STOP --> SAVE
    SAVE --> DONE["推送 metrics 指标与 PDF 下载卡片，释放并发许可并结束 SSE"]
```

## 核心架构特性

1. **Plan-and-Execute + ReAct 混合编排与并发执行引擎**
   - **复杂度路由与动态规划**：`TaskPlanner` 对闲聊/简单问询零延迟直答，对复合任务生成结构化 `TaskPlan` 并通过 SSE `plan` 事件实时推送步骤进度。
   - **多工具并发调度与超时隔离**：`ParallelToolExecutor` 基于自定义有界线程池（`toolCallExecutor`）+ `CompletableFuture.orTimeout` 并行执行同轮多工具调用，按原始顺序聚合结果，单工具超时不影响同批健康工具。
   - **独立线程池与跨实例真实取消**：隔离 `agentTaskExecutor` 与 `toolCallExecutor`，结合 `RunCoordinator` + Redis `agent:cancel:{runId}` 在流式接收（Reactive `Disposable.dispose()`）、步间切换和工具调度前多点协作中断。
   - **防死循环与容错降级**：`LoopDetector` 基于规范化 JSON 签名拦截重复调用与 `A -> B -> A -> B` 乒乓循环；`ResilientToolCallback` 实现会话级连续失败熔断；`OptionalMcpTools` 后台异步发现与定时重连 MCP 服务，不阻塞主链路。

2. **多轮会话持久化与上下文工程（Context Engineering）**
   - **PostgreSQL + Redis Cache-Aside**：`HybridSessionStore` 持久化会话、消息与执行审计（`agent_session` / `agent_message` / `agent_run`），Redis 缓存热点会话并支持写入失效；离线或单测环境自动降级内存存储。
   - **三层分层记忆压缩**：`ContextCompactionService` 按窗口条数与 Token 预算双阈值触发超窗历史摘要压缩（Rolling Summary），自动持久化并回注后续轮次。
   - **大工具输出裁剪归档**：`ToolOutputTruncator` 将超长网页抓取/检索结果原文归档落盘，仅向模型注入高密度头尾摘要并量化记录节省 Token。

3. **Agentic RAG 双路混合检索与引用溯源**
   - **结构化分块与去重**：`MarkdownChunker` 按 `# / ## / ###` 标题层级保留章节面包屑并带重叠窗口切分，基于 SHA-256 防止重复入库。
   - **pgvector + Okapi BM25 + RRF 融合**：结合 HNSW 余弦向量检索与自研中英双语 Okapi BM25 倒排索引，通过 RRF（`k = 60`）融合重排；向量服务不可用时自动降级至 BM25 单路检索。
   - **Agentic 工具集成**：封装 `searchKnowledgeBase` 工具注册给主 Agent，支持按需自主检索并强制输出 `[KB-n][文档名 > 章节]` 引用来源。

## 离线基准测试实测指标（22/22 全量通过）

| 评估维度 | 实测指标 | 复现测试类 |
|---|---|---|
| 多工具并发加速 | 3 路 250ms 工具并行耗时 **255 ms**（较串行 750ms 降低约 **66%**），单工具 1s 超时隔离 | `OrchestrationAndConcurrencyTest` |
| 上下文输出裁剪 | 9,755 字符网页抓取裁剪至 1,197 字符，单次节省 **4,673 tokens（88.5%）** | `ContextEngineeringTest` |
| 混合检索精度 | 技术术语+语义基准集 `Hybrid(RRF)` 达 **Recall@3 = 6/6（100%）、MRR@3 = 1.000**，支持向量故障降级 BM25 | `HybridRetrievalBenchmarkTest` |
| 流式与容错回归 | 覆盖无 MCP 降级、PDF 交付守卫、防路径穿越下载与流式不提前终止 | `StreamAgentRegressionTest` / `ToolFallbackTest` |

## 本地全栈启动（Docker Compose）

```bash
cp deploy/sae.env.example deploy/sae.env
# 编辑 deploy/sae.env 填入 DASHSCOPE_API_KEY 等环境变量
docker compose -f deploy/compose.yaml up -d --build
```

启动后访问：
- 前端工作台与知识库：`http://127.0.0.1:8080`
- 后端健康检查与运行态：`http://127.0.0.1:8123/api/ai/agent/status`

## 运行单元测试与离线基准评测

```bash
./mvnw test -Dtest=StreamAgentRegressionTest,ToolFallbackTest,ProductionConfigurationTest,FeiManusTest,HybridRetrievalBenchmarkTest,OrchestrationAndConcurrencyTest,ContextEngineeringTest
```
