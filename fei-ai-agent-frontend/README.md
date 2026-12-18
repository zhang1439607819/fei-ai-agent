# 飞 AI Agent 前端

Vue 3 + Vite + Axios 聊天室，对接后端 `http://localhost:8123/api`。

## 页面

- `/` 应用切换首页
- `/love` AI 恋爱大师，进入后自动生成 `chatId`，SSE 调用 `GET /ai/love_app/chat/sse`
- `/manus` AI 超级智能体，SSE 调用 `GET /ai/manus/chat`

## 启动

```bash
npm install
npm run dev
```

开发服务默认 `http://localhost:5173`，并通过 Vite 代理将 `/api` 转发到 `http://localhost:8123`。请先启动 Spring Boot 后端。
