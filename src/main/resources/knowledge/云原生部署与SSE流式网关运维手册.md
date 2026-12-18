# 云原生部署与 SSE 流式网关运维手册

## 1. Docker Compose 与多中间件编排

### 1.1 标准服务拓扑
生产与预发环境由四个核心容器组成：
- **PostgreSQL 16 + pgvector（`pgvector/pgvector:pg16`）**：负责持久化多轮会话、执行记录、知识库文档分块以及 1536 维向量 HNSW 索引。
- **Redis 7（`redis:7-alpine`）**：开启 AOF 持久化，承担会话缓存、并发限流计数和跨实例取消信号同步。
- **Java Backend（Spring Boot 3.5 + JDK 21）**：对外提供 `/api` REST 与 SSE 流式服务，配置优雅停机 `server.shutdown=graceful`。
- **Nginx Frontend（Vue 3 静态构建 + 反向代理）**：负责静态资源分发与 `/api/` 流式代理。

### 1.2 健康检查与启动顺序
`backend` 必须声明 `depends_on` 且依赖 `postgres`（`pg_isready`）与 `redis`（`redis-cli ping`）的 `service_healthy` 状态；`frontend` 依赖 `backend` 的健康检查接口 `/api/health`。

## 2. Nginx SSE 流式转发关键配置

### 2.1 禁用缓冲与压缩
Server-Sent Events（`text/event-stream`）要求服务端推送的每个事件帧立即送达浏览器。Nginx 代理 `/api/` 时必须显式配置：
- `proxy_http_version 1.1;` 与 `proxy_set_header Connection "";`（保持上游长连接）
- `proxy_buffering off;` 与 `proxy_cache off;`（禁止 Nginx 攒包缓冲导致流式卡顿）
- `gzip off;`（防止 gzip 压缩缓冲延迟实时事件推送）
- `proxy_read_timeout 360s;`（匹配后端 Agent 长任务执行时长）

## 3. 安全基线与文件交付隔离

### 3.1 文件下载防越界
生成的 PDF 交付物按随机 UUID 子目录隔离存放，下载接口 `/api/files/pdf/{id}/{fileName}` 严格校验 UUID 格式、禁止路径分隔符与 `..`，并使用 `Path.normalize()` 校验目标文件严格位于指定根目录下，同时以 RFC 5987 UTF-8 `Content-Disposition` 正确处理中文文件名。

### 3.2 生产工具最小权限原则
生产环境默认关闭本地终端执行（`terminal-enabled: false`）与通用本地文件读写工具（`file-operation-enabled: false`），仅开放受控检索、知识库查询、MCP 扩展与安全 PDF 交付工具；所有敏感密钥（`DASHSCOPE_API_KEY`、`SEARCH_API_KEY`、数据库密码）严禁硬编码提交至代码仓库，必须通过环境变量注入。
