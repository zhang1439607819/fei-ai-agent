import http from './http'

function extractSseData(eventBlock) {
  const dataLines = eventBlock
    .split('\n')
    .filter((line) => line.startsWith('data:'))
    .map((line) => line.replace(/^data:\s?/, ''))

  return dataLines.length ? dataLines.join('\n') : ''
}

function consumeBuffer(buffer, { complete = false } = {}) {
  const parts = buffer.replace(/\r\n/g, '\n').split('\n\n')
  const rest = complete ? '' : parts.pop() ?? ''
  const chunks = []

  for (const block of parts) {
    const data = extractSseData(block)
    if (data && data !== '[DONE]') {
      const event = block.split('\n').find((line) => line.startsWith('event:'))?.slice(6).trim()
      chunks.push({ data, event })
    }
  }
  return { chunks, rest }
}

export async function streamSse({
  url,
  params,
  onChunk,
  onStatus,
  onMeta,
  onPlan,
  onMetrics,
  signal,
}) {
  const base = http.defaults.baseURL || '/api'
  const endpoint = new URL(`${base.replace(/\/$/, '')}/${url.replace(/^\//, '')}`, window.location.origin)
  Object.entries(params || {}).forEach(([key, value]) => {
    if (value !== undefined && value !== null && value !== '') {
      endpoint.searchParams.set(key, value)
    }
  })

  const response = await fetch(endpoint, {
    signal,
    headers: { Accept: 'text/event-stream', 'Cache-Control': 'no-cache' },
  })
  if (!response.ok) throw new Error(`请求失败（HTTP ${response.status}）`)
  if (!response.headers.get('content-type')?.includes('text/event-stream')) {
    throw new Error('后端未返回 SSE 数据流，请检查接口地址和代理配置')
  }
  if (!response.body) throw new Error('浏览器不支持流式读取')

  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  try {
    while (true) {
      const { value, done } = await reader.read()
      buffer += decoder.decode(value, { stream: !done })
      const parsed = consumeBuffer(buffer, { complete: done })
      buffer = parsed.rest
      parsed.chunks.forEach(({ data, event }) => {
        if (event === 'status') onStatus?.(data)
        else if (event === 'meta') {
          try { onMeta?.(JSON.parse(data)) } catch { /* ignore */ }
        } else if (event === 'plan') {
          try { onPlan?.(JSON.parse(data)) } catch { /* ignore */ }
        } else if (event === 'metrics') {
          try { onMetrics?.(JSON.parse(data)) } catch { /* ignore */ }
        } else {
          onChunk(data, event)
        }
      })
      if (done) break
    }
  } finally {
    await reader.cancel().catch(() => {})
    reader.releaseLock()
  }
}

export function chatWithManusSse({
  message,
  sessionId,
  onChunk,
  onStatus,
  onMeta,
  onPlan,
  onMetrics,
  signal,
}) {
  return streamSse({
    url: '/ai/agent/chat',
    params: { message, sessionId },
    onStatus,
    onMeta,
    onPlan,
    onMetrics,
    onChunk: (chunk, event) => onChunk(event === 'text' ? chunk : `${chunk}\n<!--tool-end-->\n`),
    signal,
  })
}

export function cancelAgentRun(runId) {
  if (!runId) return Promise.resolve()
  return http.post(`/ai/agent/cancel/${encodeURIComponent(runId)}`).catch(() => {})
}

export const agentApi = {
  getStatus: () => http.get('/ai/agent/status').then((r) => r.data),
  listSessions: (limit = 30) => http.get('/sessions', { params: { limit } }).then((r) => r.data),
  getSessionDetail: (sessionId) => http.get(`/sessions/${encodeURIComponent(sessionId)}`).then((r) => r.data),
  deleteSession: (sessionId) => http.delete(`/sessions/${encodeURIComponent(sessionId)}`).then((r) => r.data),
  listKbDocuments: () => http.get('/kb/documents').then((r) => r.data),
  ingestKbDocument: (payload) => http.post('/kb/documents', payload).then((r) => r.data),
  deleteKbDocument: (docId) => http.delete(`/kb/documents/${encodeURIComponent(docId)}`).then((r) => r.data),
  searchKb: (params) => http.get('/kb/search', { params }).then((r) => r.data),
}
