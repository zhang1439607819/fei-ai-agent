<script setup>
import { onMounted, ref } from 'vue'
import ChatRoom from '../components/ChatRoom.vue'
import { agentApi, cancelAgentRun, chatWithManusSse } from '../api/sse'

const sessions = ref([])
const currentSessionId = ref(crypto.randomUUID?.() ?? `sess-${Date.now()}`)
const initialMessages = ref([])
const rollingSummary = ref('')

async function refreshSessions() {
  try {
    sessions.value = await agentApi.listSessions(30)
  } catch {
    sessions.value = []
  }
}

async function selectSession(sessionId) {
  currentSessionId.value = sessionId
  try {
    const detail = await agentApi.getSessionDetail(sessionId)
    rollingSummary.value = detail.session?.rollingSummary || ''
    initialMessages.value = (detail.messages || []).map((m) => ({
      id: String(m.id),
      role: m.role,
      content: m.content,
    }))
  } catch {
    initialMessages.value = []
    rollingSummary.value = ''
  }
}

function createNewSession() {
  currentSessionId.value = crypto.randomUUID?.() ?? `sess-${Date.now()}`
  initialMessages.value = []
  rollingSummary.value = ''
}

async function removeSession(sessionId) {
  await agentApi.deleteSession(sessionId).catch(() => {})
  if (sessionId === currentSessionId.value) {
    createNewSession()
  }
  await refreshSessions()
}

function send({ message, onChunk, onStatus, onMeta, onPlan, onMetrics, signal }) {
  return chatWithManusSse({
    message,
    sessionId: currentSessionId.value,
    onChunk,
    onStatus,
    onMeta,
    onPlan,
    onMetrics,
    signal,
  })
}

async function handleTurnFinished() {
  await refreshSessions()
  try {
    const detail = await agentApi.getSessionDetail(currentSessionId.value)
    rollingSummary.value = detail.session?.rollingSummary || ''
  } catch {
    // ignore
  }
}

onMounted(refreshSessions)
</script>

<template>
  <div class="workspace">
    <aside class="sidebar">
      <div class="sidebar-head">
        <strong>多轮会话记忆</strong>
        <button class="new-btn" type="button" @click="createNewSession">+ 新会话</button>
      </div>
      <div class="session-list">
        <div
          v-for="sess in sessions"
          :key="sess.sessionId"
          class="session-item"
          :class="{ active: sess.sessionId === currentSessionId }"
          @click="selectSession(sess.sessionId)"
        >
          <div class="session-title">{{ sess.title }}</div>
          <div class="session-meta">
            <span>{{ sess.totalTokens }} tok</span>
            <span v-if="sess.rollingSummary" class="compacted-tag">已压缩</span>
            <button class="del-btn" type="button" title="删除会话" @click.stop="removeSession(sess.sessionId)">×</button>
          </div>
        </div>
        <p v-if="!sessions.length" class="empty-sess">发送第一条消息后自动持久化会话</p>
      </div>
      <router-link to="/knowledge" class="kb-link">管理企业知识库 &amp; 混合检索 →</router-link>
    </aside>

    <ChatRoom
      title="FeiAgent 智能任务工作台"
      subtitle="Plan-and-Execute · 并行工具调度 · Agentic RAG · 多轮上下文压缩"
      :badge="currentSessionId"
      theme="manus"
      placeholder="例如：结合内部架构规范，总结线程池隔离和 Nginx SSE 配置要点并生成 PDF 报告..."
      empty-title="企业级 AI Agent 已就绪"
      empty-hint="支持多轮记忆、知识库混合检索（[KB-n] 引用）、联网调研与 PDF 文件交付。"
      :initial-messages="initialMessages"
      :rolling-summary="rollingSummary"
      :send="send"
      :on-cancel-run="cancelAgentRun"
      :on-turn-finished="handleTurnFinished"
    />
  </div>
</template>

<style scoped>
.workspace {
  display: flex;
  height: 100dvh;
  max-width: 1280px;
  margin: 0 auto;
}

.sidebar {
  width: 264px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  padding: 16px 12px;
  border-right: 1px solid rgba(203, 213, 225, 0.7);
  background: rgba(255, 255, 255, 0.65);
  backdrop-filter: blur(12px);
}

.sidebar-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
}

.new-btn {
  padding: 6px 10px;
  border: 0;
  border-radius: 10px;
  background: var(--color-primary);
  color: white;
  font-size: 0.8rem;
  font-weight: 600;
}

.session-list {
  flex: 1;
  overflow: auto;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.session-item {
  padding: 10px;
  border-radius: 12px;
  border: 1px solid transparent;
  background: rgba(255, 255, 255, 0.75);
  cursor: pointer;
}

.session-item.active {
  border-color: var(--color-primary);
  background: rgba(37, 99, 235, 0.08);
}

.session-title {
  font-size: 0.86rem;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.session-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 4px;
  font-size: 0.74rem;
  color: #64748b;
}

.compacted-tag {
  padding: 1px 6px;
  border-radius: 999px;
  background: #dbeafe;
  color: #1d4ed8;
}

.del-btn {
  margin-left: auto;
  border: 0;
  background: transparent;
  color: #94a3b8;
  font-size: 1rem;
  line-height: 1;
}

.del-btn:hover {
  color: var(--color-destructive);
}

.empty-sess {
  font-size: 0.8rem;
  color: #64748b;
  text-align: center;
  margin-top: 24px;
}

.kb-link {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 12px;
  background: rgba(37, 99, 235, 0.08);
  color: var(--color-primary);
  font-size: 0.82rem;
  font-weight: 600;
  text-align: center;
}

@media (max-width: 820px) {
  .sidebar {
    display: none;
  }
}
</style>
