import fs from 'node:fs'
import assert from 'node:assert/strict'
import { parse, compileScript } from '@vue/compiler-sfc'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
const componentPath = new URL('../src/components/AgentReply.vue', import.meta.url)
const { descriptor } = parse(fs.readFileSync(componentPath, 'utf8'))
const compiled = compileScript(descriptor, { id: 'test', inlineTemplate: true }).content
const code = compiled.replace(/from (['"])vue\1/g, `from '${import.meta.resolve('vue')}'`)
const { default: Reply } = await import(`data:text/javascript;base64,${Buffer.from(code).toString('base64')}`)
const content = '正在查找资料\n\nStep 1: 工具 searchWeb返回的结果： {"title":"学校地图","link":"https://www.snnu.edu.cn/xxgk/xxdt.htm","snippet":"学校位置"}\n\n'
const html = await renderToString(createSSRApp(Reply, { content }))
assert.ok(html.includes('学校地图'))
assert.ok(html.includes('www.snnu.edu.cn'))
assert.ok(html.includes('学校位置'))
console.log('PASS: 搜索结果组件实际渲染，标题、摘要、域名均正常')
const delivered = await renderToString(createSSRApp(Reply, { content: content + '\n<!--tool-end-->\n完成，文件可下载。\nStep 2: 工具 generatePDF返回的结果： PDF generated successfully. downloadUrl: /files/pdf/12345678-1234-1234-1234-123456789abc/report.pdf\n<!--tool-end-->\n', apiBase: 'https://api.example.com/api' }))
assert.ok(delivered.includes('https://api.example.com/api/files/pdf/12345678-1234-1234-1234-123456789abc/report.pdf'))
assert.ok(delivered.includes('完成，文件可下载。'))
assert.ok(delivered.indexOf('完成，文件可下载。') < delivered.indexOf('查看执行过程'))
console.log('PASS: 最终正文在折叠区外展示，下载地址适配独立 API 域名')

const fileId = '2e5024c1-6b82-4d2b-ae09-084cf92e23d1'
const encodedName = encodeURIComponent('陕师大约会地点推荐.pdf')
const fileUrl = `/files/pdf/${fileId}/${encodedName}`
const mixed = `Step 9: 工具 generatePDF返回的结果： "PDF generated successfully. imagesEmbedded: 0 fileName: 陕师大约会地点推荐.pdf downloadUrl: ${fileUrl}"\n<!--tool-end-->\nPDF已生成：[下载PDF](${fileUrl})\n<!--tool-end-->\nStep 10: 工具 doTerminate返回的结果： "任务结束"\n<!--tool-end-->\n`
const fixed = await renderToString(createSSRApp(Reply, { content: mixed }))
assert.ok(fixed.includes(`href="/api${fileUrl}"`))
assert.ok(!fixed.includes(`href="/api${fileUrl})"`))
assert.ok(fixed.includes('PDF · 陕师大约会地点推荐.pdf</span>'))
assert.equal((fixed.match(/class="artifact"/g) || []).length, 1)
assert.ok(fixed.includes('请使用下方文件卡片下载。'))
const invented = await renderToString(createSSRApp(Reply, {content:`[下载PDF](${fileUrl})`}))
assert.ok(!invented.includes('class="artifact"'))
const failed = await renderToString(createSSRApp(Reply, {content:`Step 1: 工具 generatePDF返回的结果： Error generating PDF downloadUrl: ${fileUrl}\n<!--tool-end-->\n`}))
assert.ok(!failed.includes('class="artifact"'))
const actualParentheses = encodeURIComponent('约会（推荐）.pdf')
const named = await renderToString(createSSRApp(Reply, { content: `Step 1: 工具 generatePDF返回的结果： PDF generated successfully. downloadUrl: /files/pdf/${fileId}/${actualParentheses}\n<!--tool-end-->\n` }))
assert.ok(named.includes(`href="/api/files/pdf/${fileId}/${actualParentheses}"`))
console.log('PASS: Markdown 右括号不污染下载地址，正文不能伪造下载卡片，中文文件名正常')

const ssePath = new URL('../src/api/sse.js', import.meta.url)
const source = fs.readFileSync(ssePath, 'utf8').replace("import http from './http'", "const http = { defaults: { baseURL: '/api' } }")
const { chatWithManusSse } = await import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`)
globalThis.window = { location: { origin: 'http://localhost:5173' } }
let controller
const encoder = new TextEncoder()
globalThis.fetch = async () => new Response(new ReadableStream({ start(c) { controller = c } }), { headers: { 'Content-Type': 'text/event-stream' } })
const chunks = [], statuses = []
const work = chatWithManusSse({message:'test', onChunk:c=>chunks.push(c), onStatus:s=>statuses.push(s)})
await new Promise(r=>setTimeout(r,0))
controller.enqueue(encoder.encode('event:status\ndata:正在执行\n\nevent:text\ndata:你好\n\n'))
await new Promise(r=>setTimeout(r,0))
assert.deepEqual(chunks, ['你好'])
assert.deepEqual(statuses, ['正在执行'])
controller.enqueue(encoder.encode('data:Step 1: 工具结果\r'))
controller.enqueue(encoder.encode('\n\r\n'))
controller.close()
await work
assert.equal(chunks[1], 'Step 1: 工具结果\n<!--tool-end-->\n')
console.log('PASS: 流关闭前正文已接收，状态和工具结果独立处理，请求正常结束')
