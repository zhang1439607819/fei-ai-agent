<script setup>
import { onMounted, ref } from 'vue'
import { agentApi } from '../api/sse'

const status = ref(null)

onMounted(async () => {
  try {
    status.value = await agentApi.getStatus()
  } catch {
    status.value = null
  }
})

const modules = [
  {
    to: '/agent',
    tag: 'Plan-and-Execute · ReAct · 多轮记忆',
    name: '智能任务执行工作台',
    desc: '支持 Plan-and-Execute 任务规划、多工具并行调度、PostgreSQL+Redis 多轮上下文压缩、真实任务取消及 PDF 交付。',
    cta: '进入工作台 →',
  },
  {
    to: '/knowledge',
    tag: 'Agentic RAG · pgvector + BM25 + RRF',
    name: '企业知识库与混合检索台',
    desc: '支持 Markdown 结构化分块、SHA-256 去重入库，以及 Vector / BM25 / Hybrid(RRF) 三模式实时检索对比与引用溯源。',
    cta: '管理知识库 →',
  },
]
</script>

<template>
  <main class="home">
    <section class="hero glass">
      <p class="eyebrow">Fei Enterprise AI Agent Platform</p>
      <h1>企业级知识与任务执行智能体平台</h1>
      <p class="lead">
        基于 Spring Boot 3.5 · Spring AI · PostgreSQL (pgvector) · Redis 构建，集成 Plan-and-Execute 混合编排、上下文工程与 Agentic RAG 双路检索。
      </p>
      <div v-if="status" class="stats">
        <span>已注册工具 <strong>{{ status.registeredTools }}</strong></span>
        <span>知识库文档 <strong>{{ status.knowledgeDocuments }}</strong></span>
        <span>知识分块 <strong>{{ status.knowledgeChunks }}</strong></span>
        <span>并发容量 <strong>{{ status.activeRuns }}/{{ status.maxConcurrentRuns }}</strong></span>
      </div>
    </section>

    <section class="grid" aria-label="核心模块">
      <router-link v-for="mod in modules" :key="mod.to" :to="mod.to" class="card glass">
        <span class="tag">{{ mod.tag }}</span>
        <h2>{{ mod.name }}</h2>
        <p>{{ mod.desc }}</p>
        <span class="cta">{{ mod.cta }}</span>
      </router-link>
    </section>
  </main>
</template>

<style scoped>
.home {
  max-width: 980px;
  margin: 0 auto;
  padding: 40px 20px 56px;
}

.glass {
  background: var(--color-surface);
  border: 1px solid rgba(203, 213, 225, 0.7);
  box-shadow: var(--shadow-card);
  backdrop-filter: blur(14px);
}

.hero {
  padding: 36px 32px;
  border-radius: 24px;
  margin-bottom: 24px;
}

.eyebrow {
  margin: 0 0 8px;
  font-weight: 700;
  letter-spacing: 0.08em;
  text-transform: uppercase;
  font-size: 0.78rem;
  color: var(--color-primary);
}

h1 {
  margin: 0 0 12px;
  font-size: clamp(1.75rem, 3.8vw, 2.4rem);
  line-height: 1.2;
}

.lead {
  margin: 0;
  max-width: 48rem;
  color: #475569;
  font-size: 0.98rem;
}

.stats {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  margin-top: 20px;
}

.stats span {
  padding: 6px 14px;
  border-radius: 999px;
  background: rgba(37, 99, 235, 0.08);
  color: #1e3a8a;
  font-size: 0.84rem;
}

.stats strong {
  margin-left: 4px;
  color: var(--color-primary);
}

.grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 18px;
}

.card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 26px;
  border-radius: 22px;
  min-height: 220px;
  transition: transform 180ms ease, border-color 180ms ease;
}

.card:hover {
  transform: translateY(-3px);
  border-color: var(--color-primary);
}

.tag,
.cta {
  font-size: 0.82rem;
  font-weight: 700;
  color: var(--color-primary);
}

h2 {
  margin: 0;
  font-size: 1.3rem;
}

.card p {
  margin: 0;
  flex: 1;
  color: #475569;
  font-size: 0.94rem;
}

.cta {
  margin-top: 8px;
}

@media (max-width: 768px) {
  .grid {
    grid-template-columns: 1fr;
  }
}
</style>
