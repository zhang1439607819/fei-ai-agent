<script setup>
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import AgentReply from './AgentReply.vue'
import http from '../api/http'

const apiBase = http.defaults.baseURL || '/api'

const props = defineProps({
  title: { type: String, required: true },
  subtitle: { type: String, default: '' },
  badge: { type: String, default: '' },
  placeholder: { type: String, default: '输入消息后回车发送' },
  emptyTitle: { type: String, default: '开始任务' },
  emptyHint: { type: String, default: '输入目标后，智能体会规划步骤、并行调用工具并流式交付结果。' },
  theme: { type: String, default: 'manus' },
  initialMessages: { type: Array, default: () => [] },
  rollingSummary: { type: String, default: '' },
  send: { type: Function, required: true },
  onCancelRun: { type: Function, default: null },
  onTurnFinished: { type: Function, default: null },
})

const router = useRouter()
const messages = ref([...props.initialMessages])
const draft = ref('')
const sending = ref(false)
const errorText = ref('')
const listRef = ref(null)
const inputRef = ref(null)

let abortController = null
let activeRunId = null
let requestVersion = 0
let timer = null
let pending = []
let drainResolve = null

const phase = ref('')
const deliveryNotice = ref('')
const activePlan = ref(null)
const lastMetrics = ref(null)
const followBottom = ref(true)

watch(
  () => props.initialMessages,
  (next) => {
    stop(false)
    messages.value = [...(next || [])]
    activePlan.value = null
    lastMetrics.value = null
    phase.value = ''
    deliveryNotice.value = ''
    errorText.value = ''
  },
)

function tick() {
  if (pending.length) {
    appendAssistantChunk(pending.splice(0, Math.max(1, Math.ceil(pending.length / 80))).join(''))
    timer = setTimeout(tick, 24)
  } else {
    timer = null
    drainResolve?.()
    drainResolve = null
  }
}

function enqueue(chunk) {
  if (props.theme === 'manus' && /工具\s+[^\s]+返回的结果：/.test(chunk)) {
    clearTimeout(timer)
    timer = null
    if (pending.length) appendAssistantChunk(pending.splice(0).join(''))
    appendAssistantChunk(chunk)
    phase.value = '工具执行完成，等待下一步响应'
    return
  }
  phase.value = '正在输出'
  pending.push(...Array.from(chunk))
  if (timer === null) tick()
}

function stop(notifyBackend = true) {
  requestVersion++
  const controller = abortController
  const runId = activeRunId
  abortController = null
  activeRunId = null
  sending.value = false
  controller?.abort()
  if (notifyBackend && runId) {
    props.onCancelRun?.(runId)
  }
  clearTimeout(timer)
  timer = null
  pending = []
  drainResolve?.()
  drainResolve = null
  if (notifyBackend) phase.value = '已中止执行'
}

function onScroll() {
  const el = listRef.value
  followBottom.value = el.scrollHeight - el.scrollTop - el.clientHeight < 100
}

watch(
  messages,
  async () => {
    await nextTick()
    const el = listRef.value
    if (el && followBottom.value) {
      el.scrollTop = el.scrollHeight
    }
  },
  { deep: true },
)

function goHome() {
  router.push({ name: 'home' })
}

function appendAssistantChunk(chunk) {
  const last = messages.value[messages.value.length - 1]
  if (last?.role === 'assistant') {
    last.content += chunk
    return
  }
  messages.value.push({ id: crypto.randomUUID?.() ?? String(Date.now()), role: 'assistant', content: chunk })
}

function stepStatusIcon(status) {
  switch (status) {
    case 'COMPLETED': return '✓'
    case 'IN_PROGRESS': return '●'
    case 'FAILED': return '!'
    default: return '○'
  }
}

async function submit() {
  const text = draft.value.trim()
  if (!text || sending.value) return

  errorText.value = ''
  deliveryNotice.value = ''
  activePlan.value = null
  lastMetrics.value = null
  draft.value = ''
  messages.value.push({
    id: crypto.randomUUID?.() ?? String(Date.now()),
    role: 'user',
    content: text,
  })
  followBottom.value = true
  phase.value = '正在连接，等待响应'
  sending.value = true
  const version = ++requestVersion
  const controller = new AbortController()
  abortController = controller
  activeRunId = null

  try {
    await props.send({
      message: text,
      onMeta: (meta) => {
        if (version !== requestVersion) return
        if (meta?.runId) activeRunId = meta.runId
      },
      onPlan: (plan) => {
        if (version !== requestVersion) return
        activePlan.value = plan
      },
      onMetrics: (metrics) => {
        if (version !== requestVersion) return
        lastMetrics.value = metrics
      },
      onChunk: (chunk) => {
        if (version === requestVersion) enqueue(chunk)
      },
      onStatus: (status) => {
        if (version !== requestVersion) return
        if (status.startsWith('能力提示：') || status.startsWith('上下文工程：')) {
          deliveryNotice.value = status
        } else {
          phase.value = status
        }
      },
      signal: controller.signal,
    })
    if (version !== requestVersion) return
    phase.value = '正在完成渲染'
    if (timer !== null) await new Promise((resolve) => { drainResolve = resolve })
    if (version === requestVersion && phase.value !== '已中止执行') {
      phase.value = '执行完成'
      props.onTurnFinished?.()
    }
  } catch (error) {
    if (version !== requestVersion) return
    if (error?.name === 'AbortError' || error?.code === 'ERR_CANCELED' || error?.name === 'CanceledError') {
      return
    }
    const message = error?.response?.data || error?.message || '请求失败，请稍后重试。'
    stop(false)
    phase.value = '连接中断'
    errorText.value = typeof message === 'string' ? message : '请求失败，请稍后重试。'
  } finally {
    if (version !== requestVersion) return
    sending.value = false
    abortController = null
    activeRunId = null
    await nextTick()
    inputRef.value?.focus()
  }
}

function onKeydown(event) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    submit()
  }
}

onBeforeUnmount(() => {
  stop(true)
})
</script>

<template>
  <div class="chat-page" :data-theme="theme">
    <header class="chat-header glass">
      <button class="icon-btn" type="button" aria-label="返回首页" @click="goHome">
        <svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true">
          <path fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" d="M15 18l-6-6 6-6" />
        </svg>
      </button>
      <div class="header-copy">
        <h1>{{ title }}</h1>
        <p v-if="subtitle">{{ subtitle }}</p>
      </div>
      <span v-if="badge" class="badge" :title="badge">会话 {{ badge.slice(0, 8) }}</span>
    </header>

    <details v-if="rollingSummary" class="summary-banner glass">
      <summary>已启用分层记忆压缩（Rolling Summary）· 点击查看早期会话摘要</summary>
      <p>{{ rollingSummary }}</p>
    </details>

    <section v-if="activePlan?.requiresPlan && activePlan.steps?.length" class="plan-card glass">
      <div class="plan-header">
        <strong>执行计划（Plan-and-Execute）</strong>
        <span class="plan-count">{{ activePlan.steps.filter((s) => s.status === 'COMPLETED').length }}/{{ activePlan.steps.length }} 完成</span>
      </div>
      <ol class="plan-steps">
        <li v-for="step in activePlan.steps" :key="step.id" :class="step.status.toLowerCase()">
          <span class="step-icon">{{ stepStatusIcon(step.status) }}</span>
          <span>{{ step.title }}</span>
          <code v-if="step.toolHint" class="tool-hint">{{ step.toolHint }}</code>
        </li>
      </ol>
    </section>

    <main ref="listRef" class="chat-list" @scroll="onScroll">
      <div v-if="!messages.length" class="empty">
        <h2>{{ emptyTitle }}</h2>
        <p>{{ emptyHint }}</p>
      </div>

      <article v-for="item in messages" :key="item.id" class="bubble-row" :class="item.role">
        <div class="avatar" aria-hidden="true">{{ item.role === 'user' ? '我' : 'AI' }}</div>
        <div class="bubble">
          <AgentReply v-if="theme === 'manus' && item.role === 'assistant'" :content="item.content" :api-base="apiBase" :active="sending" />
          <template v-else>{{ item.content }}</template>
          <span v-if="sending && item.role === 'assistant' && item === messages[messages.length - 1]" class="cursor" aria-hidden="true">▍</span>
        </div>
      </article>

      <div v-if="deliveryNotice" class="delivery-notice" role="status">{{ deliveryNotice }}</div>
      <div v-if="lastMetrics" class="metrics-bar">
        <span>状态: <strong>{{ lastMetrics.status }}</strong></span>
        <span>步数: <strong>{{ lastMetrics.steps }}</strong></span>
        <span>工具调用: <strong>{{ lastMetrics.toolCalls }}</strong></span>
        <span>上下文节省: <strong>{{ lastMetrics.savedTokens }} tokens</strong></span>
        <span>耗时: <strong>{{ lastMetrics.latencyMs }} ms</strong></span>
      </div>
      <div v-if="phase" class="typing" role="status">{{ phase }}</div>
    </main>

    <form class="composer glass" @submit.prevent="submit">
      <p v-if="errorText" class="error" role="alert">{{ errorText }}</p>
      <label class="sr-only" for="chat-input">消息</label>
      <div class="composer-row">
        <textarea
          id="chat-input"
          ref="inputRef"
          v-model="draft"
          rows="1"
          :placeholder="placeholder"
          @keydown="onKeydown"
        />
        <button v-if="sending" class="send-btn stop-btn" type="button" @click="stop(true)">停止生成</button>
        <button v-else class="send-btn" type="submit" :disabled="sending || !draft.trim()">发送</button>
      </div>
      <p class="hint">Enter 发送，Shift + Enter 换行 · 支持多轮追问、企业知识库混合检索与 PDF 交付</p>
    </form>
  </div>
</template>

<style scoped>
.chat-page {
  --theme-accent: var(--color-primary);
  display: flex;
  flex-direction: column;
  height: 100dvh;
  min-width: 0;
  flex: 1;
  padding: 16px;
  gap: 10px;
}

.glass {
  background: var(--color-surface);
  border: 1px solid rgba(203, 213, 225, 0.75);
  box-shadow: var(--shadow-card);
  backdrop-filter: blur(14px);
}

.chat-header {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 14px;
  border-radius: var(--radius-lg);
}

.summary-banner {
  padding: 8px 14px;
  border-radius: 14px;
  font-size: 0.84rem;
  color: #334155;
}

.summary-banner summary {
  cursor: pointer;
  font-weight: 600;
  color: var(--color-primary);
}

.summary-banner p {
  margin: 8px 0 2px;
  white-space: pre-wrap;
}

.plan-card {
  padding: 12px 16px;
  border-radius: 16px;
  font-size: 0.86rem;
}

.plan-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 8px;
}

.plan-count {
  font-size: 0.78rem;
  color: var(--color-primary);
  font-weight: 600;
}

.plan-steps {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-wrap: wrap;
  gap: 8px 14px;
}

.plan-steps li {
  display: flex;
  align-items: center;
  gap: 6px;
  color: #64748b;
}

.plan-steps li.in_progress {
  color: var(--color-primary);
  font-weight: 600;
}

.plan-steps li.completed {
  color: var(--color-success);
}

.plan-steps li.failed {
  color: var(--color-destructive);
}

.tool-hint {
  font-size: 0.75rem;
  padding: 1px 6px;
  border-radius: 6px;
  background: #e2e8f0;
  color: #334155;
}

.icon-btn,
.send-btn {
  min-height: 44px;
  min-width: 44px;
  border: 0;
  border-radius: 12px;
  transition: transform 160ms ease, opacity 160ms ease;
}

.icon-btn {
  display: grid;
  place-items: center;
  background: rgba(241, 245, 249, 0.9);
  color: var(--color-foreground);
}

.header-copy {
  min-width: 0;
  flex: 1;
}

.header-copy h1 {
  margin: 0;
  font-size: 1.08rem;
}

.header-copy p {
  margin: 2px 0 0;
  font-size: 0.84rem;
  color: #64748b;
}

.badge {
  padding: 5px 10px;
  border-radius: 999px;
  background: rgba(37, 99, 235, 0.1);
  color: var(--theme-accent);
  font-size: 0.75rem;
  font-weight: 600;
}

.chat-list {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 8px 4px 14px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.empty {
  margin: auto;
  text-align: center;
  padding: 32px 16px;
  color: #475569;
}

.bubble-row {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  max-width: min(100%, 740px);
}

.bubble-row.user {
  margin-left: auto;
  flex-direction: row-reverse;
}

.avatar {
  flex-shrink: 0;
  width: 34px;
  height: 34px;
  border-radius: 10px;
  display: grid;
  place-items: center;
  font-size: 0.74rem;
  font-weight: 700;
  background: #e2e8f0;
  color: var(--theme-accent);
}

.bubble-row.user .avatar {
  background: var(--theme-accent);
  color: white;
}

.bubble {
  padding: 12px 14px;
  border-radius: 16px 16px 16px 6px;
  background: rgba(255, 255, 255, 0.92);
  border: 1px solid rgba(203, 213, 225, 0.7);
  white-space: pre-wrap;
  word-break: break-word;
}

.bubble-row.user .bubble {
  border-radius: 16px 16px 6px 16px;
  background: var(--theme-accent);
  border-color: var(--theme-accent);
  color: white;
}

.delivery-notice {
  padding: 10px 14px;
  border-radius: 12px;
  background: #fef3c7;
  color: #92400e;
  font-size: 0.84rem;
}

.metrics-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  padding: 8px 12px;
  border-radius: 12px;
  background: rgba(37, 99, 235, 0.07);
  font-size: 0.78rem;
  color: #334155;
}

.metrics-bar strong {
  color: var(--color-primary);
}

.typing {
  font-size: 0.84rem;
  color: #64748b;
}

.cursor {
  color: var(--theme-accent);
  animation: blink 0.8s steps(2) infinite;
}

@keyframes blink {
  50% { opacity: 0; }
}

.composer {
  padding: 12px;
  border-radius: var(--radius-lg);
}

.composer-row {
  display: flex;
  gap: 8px;
}

textarea {
  flex: 1;
  min-height: 46px;
  max-height: 150px;
  resize: none;
  padding: 11px 14px;
  border: 1px solid var(--color-border);
  border-radius: 12px;
  background: white;
}

.send-btn {
  padding: 0 18px;
  background: var(--theme-accent);
  color: white;
  font-weight: 600;
}

.stop-btn {
  background: var(--color-destructive);
}

.send-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.error {
  margin: 0 0 8px;
  color: var(--color-destructive);
  font-size: 0.86rem;
}

.hint {
  margin: 8px 0 0;
  font-size: 0.76rem;
  color: #64748b;
}

.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
}
</style>
