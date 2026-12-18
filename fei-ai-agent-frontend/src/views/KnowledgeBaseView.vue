<script setup>
import { onMounted, ref } from 'vue'
import { agentApi } from '../api/sse'

const documents = ref([])
const totalChunks = ref(0)
const loadingDocs = ref(false)

const form = ref({ title: '', category: 'architecture', content: '' })
const ingestMsg = ref('')

const searchQuery = ref('proxy_buffering off SSE 流式转发')
const searchMode = ref('HYBRID')
const searchCategory = ref('all')
const searchResult = ref(null)
const searching = ref(false)

async function loadDocuments() {
  loadingDocs.value = true
  try {
    const data = await agentApi.listKbDocuments()
    documents.value = data.documents || []
    totalChunks.value = data.totalChunks || 0
  } finally {
    loadingDocs.value = false
  }
}

async function submitDoc() {
  ingestMsg.value = ''
  try {
    const doc = await agentApi.ingestKbDocument(form.value)
    ingestMsg.value = `已入库《${doc.title}》，切分为 ${doc.chunkCount} 个语义分块`
    form.value = { title: '', category: 'architecture', content: '' }
    await loadDocuments()
  } catch (e) {
    ingestMsg.value = e?.response?.data?.error || '入库失败'
  }
}

async function removeDoc(docId) {
  await agentApi.deleteKbDocument(docId)
  await loadDocuments()
}

async function runSearch() {
  if (!searchQuery.value.trim()) return
  searching.value = true
  try {
    searchResult.value = await agentApi.searchKb({
      query: searchQuery.value,
      mode: searchMode.value,
      category: searchCategory.value,
      topK: 5,
    })
  } finally {
    searching.value = false
  }
}

onMounted(async () => {
  await loadDocuments()
  await runSearch()
})
</script>

<template>
  <main class="kb-page">
    <header class="kb-head glass">
      <div>
        <h1>企业知识库与混合检索台</h1>
        <p>Markdown 标题层级分块 · SHA-256 去重 · pgvector + Okapi BM25 + RRF 倒数排名融合</p>
      </div>
      <div class="nav-links">
        <router-link to="/">首页</router-link>
        <router-link to="/agent" class="primary-link">进入智能体工作台</router-link>
      </div>
    </header>

    <section class="grid">
      <div class="panel glass">
        <h2>混合检索调试（对比 HYBRID / BM25 / VECTOR）</h2>
        <div class="search-bar">
          <input v-model="searchQuery" placeholder="输入技术词或自然语言问题..." @keyup.enter="runSearch" />
          <select v-model="searchMode">
            <option value="HYBRID">HYBRID (RRF 融合)</option>
            <option value="BM25">BM25 (稀疏关键词)</option>
            <option value="VECTOR">VECTOR (稠密向量)</option>
          </select>
          <select v-model="searchCategory">
            <option value="all">全部分类</option>
            <option value="architecture">architecture</option>
            <option value="ai-agent">ai-agent</option>
            <option value="devops">devops</option>
          </select>
          <button type="button" :disabled="searching" @click="runSearch">检索</button>
        </div>

        <div v-if="searchResult" class="result-meta">
          模式 <strong>{{ searchResult.mode }}</strong> · 命中 <strong>{{ searchResult.count }}</strong> 条 · 耗时 <strong>{{ searchResult.elapsedMs }} ms</strong>
        </div>

        <div v-if="searchResult?.results?.length" class="hits">
          <article v-for="hit in searchResult.results" :key="hit.chunk.chunkId" class="hit">
            <div class="hit-top">
              <strong>{{ hit.citation }}</strong>
              <span class="scores">
                RRF: {{ hit.score }} · 通道: {{ hit.channels.join('+') }}
                <template v-if="hit.vectorRank"> · Vec#{{ hit.vectorRank }}</template>
                <template v-if="hit.bm25Rank"> · BM25#{{ hit.bm25Rank }}</template>
              </span>
            </div>
            <p>{{ hit.chunk.content }}</p>
          </article>
        </div>
      </div>

      <div class="side-col">
        <div class="panel glass">
          <h2>已入库文档（{{ documents.length }} 篇 / {{ totalChunks }} 分块）</h2>
          <p v-if="loadingDocs" class="muted">加载中...</p>
          <ul class="doc-list">
            <li v-for="doc in documents" :key="doc.docId">
              <div>
                <strong>{{ doc.title }}</strong>
                <small>{{ doc.category }} · {{ doc.chunkCount }} chunks · {{ doc.charCount }} chars</small>
              </div>
              <button type="button" class="danger-btn" @click="removeDoc(doc.docId)">删除</button>
            </li>
          </ul>
        </div>

        <form class="panel glass" @submit.prevent="submitDoc">
          <h2>录入新文档（支持 Markdown）</h2>
          <input v-model="form.title" placeholder="文档标题（如：订单系统幂等设计规范）" required />
          <select v-model="form.category">
            <option value="architecture">architecture</option>
            <option value="ai-agent">ai-agent</option>
            <option value="devops">devops</option>
          </select>
          <textarea v-model="form.content" rows="6" placeholder="粘贴 Markdown 正文，系统将自动按标题切分并构建双路索引..." required />
          <button type="submit">切分并入库</button>
          <p v-if="ingestMsg" class="ingest-msg">{{ ingestMsg }}</p>
        </form>
      </div>
    </section>
  </main>
</template>

<style scoped>
.kb-page {
  max-width: 1200px;
  margin: 0 auto;
  padding: 24px 20px 48px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.glass {
  background: var(--color-surface);
  border: 1px solid rgba(203, 213, 225, 0.75);
  box-shadow: var(--shadow-card);
  border-radius: 20px;
}

.kb-head {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  padding: 20px 24px;
}

.kb-head h1 {
  margin: 0 0 4px;
  font-size: 1.35rem;
}

.kb-head p {
  margin: 0;
  font-size: 0.88rem;
  color: #64748b;
}

.nav-links {
  display: flex;
  gap: 10px;
}

.nav-links a {
  padding: 8px 14px;
  border-radius: 10px;
  background: #e2e8f0;
  font-size: 0.85rem;
  font-weight: 600;
}

.nav-links a.primary-link {
  background: var(--color-primary);
  color: white;
}

.grid {
  display: grid;
  grid-template-columns: 1.4fr 1fr;
  gap: 18px;
}

.side-col {
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.panel {
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.panel h2 {
  margin: 0;
  font-size: 1.02rem;
}

.search-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.search-bar input,
.panel input,
.panel select,
.panel textarea {
  padding: 9px 12px;
  border-radius: 10px;
  border: 1px solid var(--color-border);
  background: white;
}

.search-bar input {
  flex: 1;
  min-width: 180px;
}

.panel button {
  padding: 9px 16px;
  border: 0;
  border-radius: 10px;
  background: var(--color-primary);
  color: white;
  font-weight: 600;
}

.result-meta {
  font-size: 0.82rem;
  color: #475569;
}

.hits {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.hit {
  padding: 12px 14px;
  border-radius: 14px;
  background: white;
  border: 1px solid #e2e8f0;
}

.hit-top {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 6px;
  margin-bottom: 6px;
  font-size: 0.84rem;
}

.hit-top strong {
  color: var(--color-primary);
}

.scores {
  font-size: 0.75rem;
  color: #64748b;
}

.hit p {
  margin: 0;
  font-size: 0.86rem;
  white-space: pre-wrap;
  color: #334155;
}

.doc-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.doc-list li {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  border-radius: 12px;
  background: white;
  border: 1px solid #e2e8f0;
}

.doc-list strong {
  display: block;
  font-size: 0.88rem;
}

.doc-list small {
  color: #64748b;
  font-size: 0.76rem;
}

.danger-btn {
  background: #fee2e2 !important;
  color: #b91c1c !important;
  padding: 5px 10px !important;
  font-size: 0.78rem;
}

.ingest-msg {
  margin: 0;
  font-size: 0.84rem;
  color: var(--color-success);
  font-weight: 600;
}

@media (max-width: 900px) {
  .grid {
    grid-template-columns: 1fr;
  }
}
</style>
