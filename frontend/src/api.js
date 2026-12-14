// 后端接口封装：统一解包 ApiResponse{code,message,data}，失败抛出带 message 的 Error。
const BASE = ''

async function request(path, options = {}) {
  const response = await fetch(BASE + path, options)
  let body = null
  try {
    body = await response.json()
  } catch {
    body = null
  }
  if (!response.ok || (body && body.code != null && body.code !== 200)) {
    const error = new Error((body && body.message) || `请求失败（HTTP ${response.status}）`)
    error.status = response.status
    error.code = body ? body.code : response.status
    throw error
  }
  return body ? body.data : null
}

function jsonOptions(payload) {
  return {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  }
}

// 问答请求体：conversationId 仅当非空时携带，兼容旧后端与首次提问。
function chatPayload(question, topK, conversationId) {
  const payload = { question, topK }
  if (conversationId) payload.conversationId = conversationId
  return payload
}

export const api = {
  listDocuments: () => request('/api/documents'),
  summary: () => request('/api/documents/summary'),
  getDocument: (id) => request(`/api/documents/${id}`),
  chunks: (id, page = 1, size = 20) => request(`/api/documents/${id}/chunks?page=${page}&size=${size}`),
  reparse: (id) => request(`/api/documents/${id}/parse`, { method: 'POST' }),
  upload(file) {
    const form = new FormData()
    form.append('file', file)
    return request('/api/documents', { method: 'POST', body: form })
  },
  search: (query, topK = 5, candidates = 20) => request('/api/search', jsonOptions({ query, topK, candidates })),
  chat: (question, topK = 5, conversationId) =>
    request('/api/chat', jsonOptions(chatPayload(question, topK, conversationId))),
  // 轻量 Agent 模式：非流式，一次性返回答案、引用与工具调用步骤。
  agentChat: (question, topK = 5) => request('/api/agent/chat', jsonOptions({ question, topK })),
  // 读取历史会话（不存在时后端返回 404，由调用方决定是否静默清理）。
  getConversation: (id) => request('/api/conversations/' + encodeURIComponent(id)),
  evaluation: () => request('/api/evaluation/report'),
  health: () => request('/health'),
}

/**
 * SSE 流式问答：POST /api/chat/stream，逐事件回调。
 * 事件协议：meta{refused,citations,conversationId,rewrittenQuery,cached} → token{delta}（多次）
 * → done{answer,refused,citations,latencyMs,conversationId,rewrittenQuery,cached}；
 * 出错时服务端发 error{message}。
 */
export async function chatStream(question, { topK = 5, conversationId, onMeta, onToken, onDone, onError } = {}) {
  let response
  try {
    response = await fetch('/api/chat/stream', jsonOptions(chatPayload(question, topK, conversationId)))
  } catch (e) {
    onError?.(new Error(`连接失败：${e.message}`))
    return
  }
  if (!response.ok || !response.body) {
    let message = `请求失败（HTTP ${response.status}）`
    try {
      const body = await response.json()
      if (body && body.message) message = body.message
    } catch {
      /* ignore */
    }
    onError?.(new Error(message))
    return
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''
  const dispatch = (block) => {
    const eventLine = block.split('\n').find((line) => line.startsWith('event:'))
    const dataLines = block.split('\n').filter((line) => line.startsWith('data:'))
    if (!eventLine || dataLines.length === 0) return
    const event = eventLine.slice(6).trim()
    const raw = dataLines.map((line) => line.slice(5).trim()).join('\n')
    let data = null
    try {
      data = JSON.parse(raw)
    } catch {
      data = raw
    }
    if (event === 'meta') onMeta?.(data)
    else if (event === 'token') onToken?.(data)
    else if (event === 'done') onDone?.(data)
    else if (event === 'error') onError?.(new Error((data && data.message) || '生成失败'))
  }

  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      let index
      while ((index = buffer.indexOf('\n\n')) >= 0) {
        const block = buffer.slice(0, index)
        buffer = buffer.slice(index + 2)
        if (block.trim()) dispatch(block)
      }
    }
    if (buffer.trim()) dispatch(buffer)
  } catch (e) {
    onError?.(new Error(`读取流失败：${e.message}`))
  }
}

export function formatBytes(bytes) {
  if (bytes == null) return '-'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

export function formatDateTime(value) {
  if (!value) return '-'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value).replace('T', ' ').slice(0, 19)
  const pad = (n) => String(n).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`
}
