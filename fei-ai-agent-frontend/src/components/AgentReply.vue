<script setup>
import { computed } from 'vue'
const props = defineProps({ content: { type: String, default: '' }, active: Boolean, apiBase: { type: String, default: '/api' } })
function safeUrl(value) {
  try { const url = new URL(value); return ['https:', 'http:'].includes(url.protocol) ? url.href : null } catch { return null }
}
// Tool results can contain concatenated JSON objects rather than a JSON array.
function searchResults(text) {
  const results = []
  let start = -1, depth = 0, quoted = false, escaped = false
  for (let i = 0; i < text.length; i++) {
    const char = text[i]
    if (quoted) {
      if (escaped) escaped = false
      else if (char === '\\') escaped = true
      else if (char === '"') quoted = false
      continue
    }
    if (char === '"') quoted = true
    if (char === '{') { if (!depth) start = i; depth++ }
    if (char === '}' && depth && --depth === 0) {
      try {
        const item = JSON.parse(text.slice(start, i + 1))
        const href = safeUrl(item.link)
        if (href && item.title && !results.some((entry) => entry.href === href)) {
          results.push({ title: item.title, snippet: item.snippet, href, hostname: new URL(href).hostname })
        }
      } catch { /* Partial streaming objects remain in the raw output. */ }
    }
  }
  return results
}
const sections = computed(() => props.content.split('<!--tool-end-->').flatMap((part) =>
  part.split(/(?=Step \d+:)/)).filter((text) => text.trim()).map((text) => {
  const clean = text.trim()
  const step = clean.match(/^Step (\d+):\s*/)
  const body = clean.replace(/^Step \d+:\s*/, '')
  const tool = body.match(/^工具\s+([^\s]+)返回的结果：/)
  return { body, step: step?.[1], tool: tool?.[1], failed: /Error |错误|失败/.test(body), results: tool ? searchResults(body) : [] }
}))
const latestText = computed(() => sections.value.filter((section) => !section.tool).at(-1))
const history = computed(() => sections.value.filter((section) => section !== latestText.value))
// File cards come only from successful tool results, never from model-written Markdown.
// The server URL-encodes filenames, so punctuation outside the URL cannot become part of it.
const artifacts = computed(() => {
  const files = new Map()
  for (const section of sections.value) {
    if (section.tool !== 'generatePDF' || !section.body.includes('PDF generated successfully')) continue
    const match = section.body.match(/downloadUrl:\s*(\/files\/pdf\/([0-9a-f-]{36})\/((?:%[0-9a-fA-F]{2}|[A-Za-z0-9_.~-])+))/)
    if (!match) continue
    const [, path, id, name] = match
    if (files.has(id)) continue
    let label
    try { label = decodeURIComponent(name) } catch { continue }
    files.set(id, { id, label, href: `${props.apiBase.replace(/\/$/, '')}${path}` })
  }
  return [...files.values()]
})
const answerText = computed(() => {
  const text = latestText.value?.body || ''
  if (!artifacts.value.length) return text
  return text.replace(/\[[^\]]*\]\(\/files\/pdf\/[^\s)]+\)/g, '请使用下方文件卡片下载。')
})
</script>

<template>
  <div class="agent-reply">
    <div v-if="latestText" class="answer">{{ answerText }}</div>
    <a v-for="artifact in artifacts" :key="artifact.id" :href="artifact.href" class="artifact" target="_blank" rel="noopener noreferrer">
      <span>PDF · {{ artifact.label }}</span><strong>下载文件 ↗</strong>
    </a>
    <details v-if="history.length" class="history">
      <summary>{{ active ? '查看已完成的执行过程' : '查看执行过程与来源' }} · {{ history.length }} 条</summary>
      <section v-for="(section, index) in history" :key="index">
        <template v-if="section.tool">
          <div class="step-label">步骤 {{ section.step }} · {{ section.tool === 'searchWeb' ? '联网搜索' : section.tool === 'searchKnowledgeBase' ? '检索企业知识库（混合检索）' : section.tool }}{{ section.failed ? ' · 未成功' : '' }}</div>
          <div v-if="section.results.length" class="results">
            <a v-for="result in section.results" :key="result.href" :href="result.href" target="_blank" rel="noopener noreferrer" class="result">
              <strong>{{ result.title }} ↗</strong><p v-if="result.snippet">{{ result.snippet }}</p><small>{{ result.hostname }}</small>
            </a>
          </div>
          <p v-else class="step-label">{{ section.failed ? '本次工具调用未取得有效结果，请查看详情。' : '工具执行完成' }}</p>
          <details><summary>查看工具详情</summary><pre>{{ section.body }}</pre></details>
        </template>
        <div v-else class="answer">{{ section.body }}</div>
      </section>
    </details>
  </div>
</template>

<style scoped>
.artifact { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 12px; padding: 16px; margin-top: 16px; border: 1px solid var(--color-border); border-radius: 12px; color: inherit; text-decoration: none; background: white; }
.history { margin-top: 18px; }
.history > summary { padding: 8px 0; }
.history section { margin-top: 14px; }
.agent-reply { white-space: normal; min-width: 0; }
section + section { margin-top: 20px; padding-top: 16px; border-top: 1px solid var(--color-border); }
.step-label, small { font-size: 12px; opacity: .65; margin-bottom: 8px; }
.results { display: grid; gap: 10px; }
.result { display: block; padding: 12px; border: 1px solid var(--color-border); border-radius: 12px; color: inherit; text-decoration: none; background: rgba(255,255,255,.6); }
.result:hover { border-color: var(--theme-accent); }
strong { color: var(--theme-accent); font-size: 14px; }
p { margin: 6px 0; font-size: 13px; line-height: 1.6; }
.answer, pre { white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.7; }
details { margin-top: 10px; font-size: 12px; }
summary { cursor: pointer; opacity: .65; }
pre { max-height: 240px; overflow: auto; font-family: inherit; }
</style>
