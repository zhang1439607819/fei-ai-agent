# SAE 首轮部署准备

当前文件用于打包与小范围验收，尚不是匿名公开上线完成版。未创建任何云资源。

## 镜像与配置

- 根目录 `Dockerfile`：Java 21 后端、中文字体、图片 MCP jar。以非 root 用户运行。
- `frontend.Dockerfile`：Vue 构建产物 + Nginx，包含 history 路由回退和 SSE 不缓冲代理。
- `application-prod.yml`：仅通过运行时环境变量提供密钥，关闭文档页面、演示调用及终端/通用文件操作工具。
- `.dockerignore`：排除本地配置、MCP 开发配置、demo 源码、产物和环境变量文件。不要把旧 jar 当作构建输入。
- `mcp-servers.prod.json`：仅包含容器内的图片 MCP，默认不开启。没有 Mac 绝对路径或密钥。

现有开发配置不变。生产默认不连接 PostgreSQL，使用内存向量存储；同时关闭启动时知识库模型调用。基础聊天和 Manus 可用；恋爱知识库检索内容为空。确需知识库时设置 `RAG_BOOTSTRAP_ENABLED=true`，会在启动时调用外部模型处理文档，增加启动时间与费用。

## 本地构建（需先安装并启动 Docker）

在项目根目录：

```sh
cp deploy/sae.env.example deploy/sae.env
# 用编辑器填入自己的密钥，不把文件提交到 Git，也不要截图发密钥。
docker compose -f deploy/compose.yaml build
docker compose -f deploy/compose.yaml up -d
curl -f http://127.0.0.1:8123/api/health
# 浏览器访问 http://127.0.0.1:8080
```

Maven 构建使用 `deploy/maven-settings.xml` 中的阿里云 Central 镜像；两个阶段共享加锁的 BuildKit 依赖缓存。下载传输错误最多尝试三次，编译错误立即停止，保留 HTTPS 校验。构建脚本在每次尝试结束后输出日志，首次下载期间可能暂时没有新输出。

Docker 构建跳过测试，避免旧有集成测试请求外部模型；发布前单独执行指定的回归测试。构建需访问 Maven 仓库、npm 仓库和镜像源。Mac 构建发布到 x86 SAE 时使用 `docker buildx build --platform linux/amd64 ...`，不能直接使用 ARM 本地镜像。

构建结果标签示例（上传镜像前再确定仓库地址）：

```sh
docker buildx build --platform linux/amd64 -t fei-ai-agent:sae-v1 --load .
docker buildx build --platform linux/amd64 -f deploy/frontend.Dockerfile -t fei-ai-agent-web:sae-v1 --load .
```

`Dockerfile` 中镜像标签会随上游更新；正式发布时记录实际镜像 digest 和本次版本标签，避免用 `latest` 做回滚依据。

## SAE 后端表单

| 项目 | 内容 |
| --- | --- |
| 镜像 | 构建并推送到同地域镜像仓库后填写真实地址 |
| 端口 | 8123 |
| 启动命令 | 留空，沿用镜像 ENTRYPOINT |
| 健康检查 | HTTP `/api/health`，端口 8123；启动等待建议先设 180 秒，再根据日志调整 |
| 实例数 | 首轮验证 1 个，暂不开弹性 |
| 必填 Secret | `DASHSCOPE_API_KEY` |
| 可选 Secret | `SEARCH_API_KEY`；缺失时搜索明确失败，智能体降级 |
| 普通变量 | `SPRING_PROFILES_ACTIVE=prod`、`MCP_ENABLED=false` |

先验收 `/api/health`、普通点赞只回答一次、SSE 在结束前逐段到达、PDF 中文和下载。健康检查不调用模型，只证明服务响应。应用需要出公网访问模型和搜索 API；创建前确认 EIP/带宽费用。

## MCP 增强

首轮验收后设置 `MCP_ENABLED=true`、Secret `UNSPLASH_ACCESS_KEY`，启用镜像内图片搜索 MCP。子进程继承运行时环境变量；未配置图片密钥时会返回明确错误并降级。图片项目密钥已从源码改为环境变量，本地 IDEA 启动该项目时也需要设置 `UNSPLASH_ACCESS_KEY`。

本镜像没有 Node/npx，不包含高德 MCP。后续若要高德，需要准备固定版本的 Node/高德依赖并提供独立 MCP 配置，不能使用当前开发配置中的 npx 临时下载方案。自定义配置通过 `MCP_SERVERS_CONFIGURATION=file:/path/to/mcp-servers.json` 挂载覆盖，不能把真实密钥写入镜像。

## 尚未完成的上线工作

1. OSS 上传和签名下载尚未接入。目前 `/app/data` 为本地文件，Compose 数据卷仅在本地持久化；SAE 重启或迁移可能丢失，跨实例下载也不能保证。不能依赖它做正式文件交付。
2. 访问口令/鉴权和调用限额尚未实现，禁止直接将测试实例作为匿名公开演示。平台网络访问先限制在测试范围。
3. 前端在 SAE 独立部署时，将 `BACKEND_ORIGIN` 设为实际可达的后端地址（不带 `/api` 和末尾 `/`）；Compose 的 `backend` 主机名在 SAE 不存在。前端容器监听 80。
4. HTTPS、域名、访问范围、OSS 和预算告警需要在核实费用后逐项配置。
5. 检查已有开发密钥是否曾提交到仓库；迁移生产时更换为独立密钥，删除源码字面值不会清除 Git 历史。

## 停止本地验证

```sh
docker compose -f deploy/compose.yaml down
```

不要加 `-v`，除非确实要删除测试生成的 PDF 数据卷。云端 EIP 等独立资源的费用不一定随应用停止而停止，部署后需分别检查。
