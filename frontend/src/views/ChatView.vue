<script setup>
import { computed, inject, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { api, chatStream } from '../api'

const notify = inject('notify', () => {})

// 会话 ID 持久化 key：刷新页面后自动恢复历史消息。
const STORAGE_KEY = 'zhiyuan-kb.conversationId'

const messages = ref([])
const input = ref('')
const sending = ref(false)
const restoring = ref(false)
const agentMode = ref(false)
const topK = ref(5)
const conversationId = ref('')
const scrollEl = ref(null)
const activeCitation = ref(null)
// 右侧「引用来源」当前展示哪条 assistant 消息的引用；-1 表示跟随最新一条回答。
const activeCiteMessage = ref(-1)
// 引用原文抽屉当前展示的引用。
const drawerCitation = ref(null)
// Agent 步骤展开状态：key 为 `${消息下标}-${步骤下标}`。
const expandedSteps = ref(new Set())

const suggestions = [
  'Recall@k 和 MRR 怎么计算？',
  '部署这个服务需要设置哪些环境变量？',
  '这个项目的评测指标是怎么定义的？',
]

const lastAssistantIndex = computed(() => {
  for (let i = messages.value.length - 1; i >= 0; i -= 1) {
    if (messages.value[i].role === 'assistant') return i
  }
  return -1
})

const lastAssistant = computed(() =>
  lastAssistantIndex.value >= 0 ? messages.value[lastAssistantIndex.value] : null,
)

const sidebarAssistant = computed(() => {
  const index = activeCiteMessage.value
  if (index >= 0 && messages.value[index] && messages.value[index].role === 'assistant') {
    return messages.value[index]
  }
  return lastAssistant.value
})

const citations = computed(() => (sidebarAssistant.value && sidebarAssistant.value.citations) || [])

// 点击历史回答的引用时，右侧提示当前查看的是历史引用，可一键回到最新回答。
const viewingHistoryCitations = computed(
  () =>
    activeCiteMessage.value >= 0 &&
    activeCiteMessage.value !== lastAssistantIndex.value &&
    Boolean(messages.value[activeCiteMessage.value]) &&
    messages.value[activeCiteMessage.value].role === 'assistant',
)

watch(
  messages,
  () => {
    nextTick(() => {
      const el = scrollEl.value
      if (el) el.scrollTop = el.scrollHeight
    })
  },
  { deep: true },
)

onMounted(restoreConversation)

/* ---------------- 会话 ID 持久化 ---------------- */

function readStoredConversationId() {
  try {
    return localStorage.getItem(STORAGE_KEY) || ''
  } catch {
    return ''
  }
}

function persistConversationId(id) {
  try {
    if (id) localStorage.setItem(STORAGE_KEY, id)
    else localStorage.removeItem(STORAGE_KEY)
  } catch {
    /* 隐私模式等场景 localStorage 不可用，忽略持久化失败 */
  }
}

function setConversationId(id) {
  if (!id) return
  conversationId.value = id
  persistConversationId(id)
}

function clearConversationId() {
  conversationId.value = ''
  persistConversationId('')
}

/* ---------------- 历史会话恢复 ---------------- */

function normalizeHistoryMessage(raw) {
  if (!raw) return null
  if (raw.role === 'user') {
    return {
      role: 'user',
      content: raw.content || '',
      citations: [],
      refused: false,
      latencyMs: null,
      rewrittenQuery: '',
      cached: false,
      createdAt: raw.createdAt || null,
    }
  }
  return {
    role: 'assistant',
    mode: '',
    content: raw.content || '',
    citations: Array.isArray(raw.citations) ? raw.citations : [],
    // 契约里历史消息只保证 role/content/citations/createdAt；若后端额外返回以下字段则一并还原。
    refused: Boolean(raw.refused),
    latencyMs: raw.latencyMs != null ? raw.latencyMs : null,
    rewrittenQuery: raw.rewrittenQuery || '',
    cached: Boolean(raw.cached),
    steps: null,
    streaming: false,
    error: '',
    originalQuestion: '',
    createdAt: raw.createdAt || null,
  }
}

async function restoreConversation() {
  const id = readStoredConversationId()
  if (!id) return
  conversationId.value = id
  restoring.value = true
  try {
    const data = await api.getConversation(id)
    // 加载期间用户可能已开始新会话或发送新问题，此时放弃覆盖当前消息列表。
    if (conversationId.value !== id || messages.value.length) return
    const list = data && Array.isArray(data.messages) ? data.messages : []
    messages.value = list.map(normalizeHistoryMessage).filter(Boolean)
    activeCiteMessage.value = -1
  } catch {
    // 会话不存在（404）或读取失败：静默清理失效的 conversationId，不阻塞页面。
    if (conversationId.value === id && !messages.value.length) clearConversationId()
  } finally {
    restoring.value = false
  }
}

/* ---------------- 会话与模式切换 ---------------- */

function startNewSession() {
  if (sending.value || restoring.value) return
  messages.value = []
  clearConversationId()
  activeCitation.value = null
  activeCiteMessage.value = -1
  drawerCitation.value = null
  expandedSteps.value = new Set()
  notify('已开启新会话')
}

function setMode(agent) {
  if (sending.value) return
  agentMode.value = agent
  activeCitation.value = null
  activeCiteMessage.value = -1
}

/* ---------------- 消息构造与渲染 ---------------- */

function createUserMessage(question) {
  return {
    role: 'user',
    content: question,
    citations: [],
    refused: false,
    latencyMs: null,
    rewrittenQuery: '',
    cached: false,
    createdAt: new Date().toISOString(),
  }
}

function createAssistantMessage(question, mode) {
  return {
    role: 'assistant',
    mode,
    content: '',
    citations: [],
    refused: false,
    latencyMs: null,
    rewrittenQuery: '',
    cached: false,
    steps: null,
    streaming: true,
    error: '',
    originalQuestion: question,
    createdAt: null,
  }
}

function showRewriteHint(message) {
  const rewritten = (message.rewrittenQuery || '').trim()
  const original = (message.originalQuestion || '').trim()
  return Boolean(rewritten) && rewritten !== original
}

function escapeHtml(value) {
  return String(value || '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
}

function formatAnswer(text) {
  const safe = escapeHtml(text)
  return safe.replace(/\[(\d{1,2})\]/g, (_, n) => `<span class="cite" data-cite="${n}">[${n}]</span>`)
}

function citationLabel(citation) {
  if (!citation) return ''
  return citation.heading || `切块 #${citation.chunkIndex}`
}

function formatStepValue(value) {
  if (value == null || value === '') return '—'
  if (typeof value === 'string') return value
  try {
    return JSON.stringify(value, null, 2)
  } catch {
    return String(value)
  }
}

function stepValueExpandable(value) {
  return formatStepValue(value).length > 160
}

function stepExpandable(step) {
  if (!step) return false
  return stepValueExpandable(step.input) || stepValueExpandable(step.output)
}

function stepKey(messageIndex, stepIndex) {
  return `${messageIndex}-${stepIndex}`
}

function isStepExpanded(messageIndex, stepIndex) {
  return expandedSteps.value.has(stepKey(messageIndex, stepIndex))
}

function toggleStep(messageIndex, stepIndex) {
  const key = stepKey(messageIndex, stepIndex)
  const next = new Set(expandedSteps.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  expandedSteps.value = next
}

/* ---------------- 引用交互 ---------------- */

async function focusCitation(messageIndex, n) {
  const index = Number(n)
  if (!index) return
  activeCiteMessage.value = messageIndex
  activeCitation.value = index
  await nextTick()
  const el = document.getElementById(`cite-${index}`)
  if (el) el.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
}

function onAnswerClick(event, messageIndex) {
  const n = event.target && event.target.dataset ? event.target.dataset.cite : null
  if (!n) return
  focusCitation(messageIndex, n)
}

function openCitation(citation) {
  if (!citation) return
  activeCitation.value = citation.index
  drawerCitation.value = citation
}

function backToLatest() {
  activeCiteMessage.value = -1
  activeCitation.value = null
}

/* ---------------- 发送：多轮流式问答 / Agent 模式 ---------------- */

function onEnter(event) {
  if (event.isComposing) return
  event.preventDefault()
  send()
}

async function send(preset) {
  const question = (typeof preset === 'string' ? preset : input.value).trim()
  if (!question || sending.value || restoring.value) return
  input.value = ''
  sending.value = true
  activeCitation.value = null
  activeCiteMessage.value = -1
  drawerCitation.value = null

  if (agentMode.value) await sendAgent(question)
  else await sendStream(question)
}

function failMessage(botMessage, err) {
  botMessage.error = (err && err.message) || '生成失败'
  botMessage.streaming = false
  sending.value = false
}

async function sendStream(question) {
  const userMessage = createUserMessage(question)
  const botMessage = reactive(createAssistantMessage(question, 'chat'))
  messages.value.push(userMessage, botMessage)

  let settled = false
  try {
    await chatStream(question, {
      topK: topK.value,
      conversationId: conversationId.value || undefined,
      onMeta(meta) {
        if (!meta) return
        botMessage.citations = meta.citations || []
        botMessage.refused = Boolean(meta.refused)
        if (meta.cached != null) botMessage.cached = Boolean(meta.cached)
        if (meta.rewrittenQuery != null) botMessage.rewrittenQuery = meta.rewrittenQuery || ''
        if (meta.conversationId) setConversationId(meta.conversationId)
      },
      onToken(token) {
        if (token && token.delta) botMessage.content += token.delta
      },
      onDone(done) {
        settled = true
        if (done) {
          botMessage.content = done.answer || botMessage.content
          botMessage.citations = done.citations || []
          botMessage.refused = Boolean(done.refused)
          botMessage.latencyMs = done.latencyMs != null ? done.latencyMs : null
          if (done.cached != null) botMessage.cached = Boolean(done.cached)
          if (done.rewrittenQuery != null) {
            botMessage.rewrittenQuery = done.rewrittenQuery || botMessage.rewrittenQuery || ''
          }
          if (done.conversationId) setConversationId(done.conversationId)
        }
        botMessage.streaming = false
        sending.value = false
      },
      onError(err) {
        settled = true
        failMessage(botMessage, err)
        notify(`回答失败：${err.message}`, 'error')
      },
    })
  } finally {
    // 兜底：流意外结束（既无 done 也无 error）时收尾，避免界面卡在“回答中”。
    if (botMessage.streaming) {
      botMessage.streaming = false
      if (!settled && !botMessage.error) botMessage.error = '连接已中断，回答可能不完整'
    }
    sending.value = false
  }
}

async function sendAgent(question) {
  const userMessage = createUserMessage(question)
  const botMessage = reactive(createAssistantMessage(question, 'agent'))
  messages.value.push(userMessage, botMessage)

  try {
    const data = await api.agentChat(question, topK.value)
    if (data) {
      botMessage.content = data.answer || ''
      botMessage.refused = Boolean(data.refused)
      botMessage.citations = data.citations || []
      botMessage.steps = Array.isArray(data.steps) ? data.steps : []
      botMessage.latencyMs = data.latencyMs != null ? data.latencyMs : null
    } else {
      botMessage.error = 'Agent 未返回内容'
    }
  } catch (e) {
    botMessage.error = (e && e.message) || 'Agent 请求失败'
    notify(`Agent 回答失败：${(e && e.message) || '请求失败'}`, 'error')
  } finally {
    botMessage.streaming = false
    sending.value = false
  }
}
</script>

<template>
  <div class="page-inner">
    <div class="chat-layout">
      <div class="card chat-card">
        <!-- 工具栏：多轮问答 / Agent 模式切换 + 新会话 -->
        <div class="toolbar chat-toolbar">
          <div class="chat-mode-switch" role="group" aria-label="问答模式">
            <button
              type="button"
              class="mode-btn"
              :class="{ active: !agentMode }"
              :disabled="sending"
              title="多轮会话：结合上下文追问，流式输出"
              @click="setMode(false)"
            >
              多轮问答
            </button>
            <button
              type="button"
              class="mode-btn"
              :class="{ active: agentMode }"
              :disabled="sending"
              title="Agent 模式：模型会调用工具分步检索，非流式输出"
              @click="setMode(true)"
            >
              Agent 模式（工具调用）
            </button>
          </div>
          <div class="spacer"></div>
          <span v-if="conversationId" class="conv-hint" :title="'会话 ID：' + conversationId">会话进行中</span>
          <button
            type="button"
            class="btn btn-ghost btn-sm"
            :disabled="sending || restoring"
            @click="startNewSession"
          >
            新会话
          </button>
        </div>

        <div ref="scrollEl" class="chat-scroll">
          <div v-if="restoring && !messages.length" class="empty" style="padding-top: 30px">
            <span class="spinner dark"></span>
            <div style="margin-top: 10px">正在恢复历史会话…</div>
          </div>

          <div v-else-if="!messages.length" class="empty" style="padding-top: 30px">
            <div class="empty-icon">💬</div>
            {{
              agentMode
                ? 'Agent 模式会调用工具检索知识库，并展示每一步工具调用过程'
                : '基于你的知识库回答，支持多轮追问，答案会标注引用来源'
            }}
            <div style="margin-top: 14px" class="suggest">
              <button
                v-for="item in suggestions"
                :key="item"
                type="button"
                class="suggest-chip"
                :disabled="sending || restoring"
                @click="send(item)"
              >
                {{ item }}
              </button>
            </div>
          </div>

          <div v-for="(message, index) in messages" :key="index" class="msg" :class="'msg-' + message.role">
            <div class="avatar" :class="message.role === 'assistant' ? 'avatar-bot' : 'avatar-user'">
              {{ message.role === 'assistant' ? '知' : '我' }}
            </div>
            <div class="msg-body">
              <div v-if="message.role === 'user'" class="bubble bubble-user">{{ message.content }}</div>

              <template v-else>
                <!-- 上下文改写提示：仅当改写结果与原始问题不同才显示 -->
                <div v-if="showRewriteHint(message)" class="rewrite-hint">
                  <span class="rewrite-label">已结合上下文改写为：</span>{{ message.rewrittenQuery }}
                </div>

                <!-- 回答气泡之上展示本条回答的引用，点击可定位到右侧引用来源 -->
                <div v-if="message.citations && message.citations.length" class="cite-chips">
                  <button
                    v-for="citation in message.citations"
                    :key="citation.index"
                    type="button"
                    class="cite-chip"
                    :class="{ active: activeCiteMessage === index && activeCitation === citation.index }"
                    :title="`${citation.documentName} · ${citationLabel(citation)}`"
                    @click="focusCitation(index, citation.index)"
                  >
                    <span class="cite-num">{{ citation.index }}</span>
                    <span class="cite-chip-doc">{{ citation.documentName }}</span>
                    <span class="cite-chip-head">{{ citationLabel(citation) }}</span>
                  </button>
                </div>

                <div class="bubble bubble-bot" :class="{ refused: message.refused }">
                  <div
                    v-if="message.content"
                    class="answer-text"
                    @click="onAnswerClick($event, index)"
                    v-html="formatAnswer(message.content)"
                  ></div>
                  <div v-else-if="message.streaming" class="typing"></div>
                  <div v-else-if="message.error" class="error-text">{{ message.error }}</div>
                  <div v-if="message.streaming && message.content" class="typing"></div>
                  <div v-if="message.error && message.content" class="error-text" style="margin-top: 6px">
                    {{ message.error }}
                  </div>
                </div>

                <!-- Agent 模式：工具调用步骤时间线 -->
                <div v-if="message.steps && message.steps.length" class="agent-steps">
                  <div class="agent-steps-title">
                    工具调用步骤
                    <span class="hint">共 {{ message.steps.length }} 步</span>
                  </div>
                  <div v-for="(step, stepIndex) in message.steps" :key="stepIndex" class="agent-step">
                    <span class="agent-step-no">{{ step.step != null ? step.step : stepIndex + 1 }}</span>
                    <div class="agent-step-head">
                      <span class="agent-step-tool">{{ step.tool || '工具调用' }}</span>
                      <button
                        v-if="stepExpandable(step)"
                        type="button"
                        class="btn-link agent-step-toggle"
                        @click="toggleStep(index, stepIndex)"
                      >
                        {{ isStepExpanded(index, stepIndex) ? '收起' : '展开' }}
                      </button>
                    </div>
                    <div class="agent-step-row">
                      <span class="agent-step-label">输入</span>
                      <div
                        class="agent-step-value"
                        :class="{ collapsed: stepValueExpandable(step.input) && !isStepExpanded(index, stepIndex) }"
                      >
                        {{ formatStepValue(step.input) }}
                      </div>
                    </div>
                    <div class="agent-step-row">
                      <span class="agent-step-label">输出</span>
                      <div
                        class="agent-step-value"
                        :class="{ collapsed: stepValueExpandable(step.output) && !isStepExpanded(index, stepIndex) }"
                      >
                        {{ formatStepValue(step.output) }}
                      </div>
                    </div>
                  </div>
                </div>

                <div class="msg-meta">
                  <span v-if="message.mode === 'agent'" class="mode-tag">Agent 模式</span>
                  <span v-if="message.cached" class="cache-tag">命中缓存</span>
                  <span v-if="message.refused">未在知识库中找到可靠依据</span>
                  <span v-if="message.streaming && message.mode === 'agent'">Agent 正在调用工具…</span>
                  <span v-if="message.latencyMs != null">{{ (message.latencyMs / 1000).toFixed(1) }}s</span>
                </div>
              </template>
            </div>
          </div>
        </div>

        <div class="chat-input">
          <div class="chat-input-box">
            <textarea
              v-model="input"
              rows="2"
              :placeholder="
                agentMode
                  ? '输入问题，Agent 会调用工具检索知识库（非流式）'
                  : '输入问题，Enter 发送，Shift + Enter 换行'
              "
              @keydown.enter.exact="onEnter"
            ></textarea>
            <button
              type="button"
              class="btn btn-primary"
              :disabled="sending || restoring || !input.trim()"
              @click="send()"
            >
              <span v-if="sending" class="spinner"></span>
              {{ sending ? '回答中' : '发送' }}
            </button>
          </div>
          <div class="chat-hint">
            <span>{{
              agentMode
                ? 'Agent 模式：展示工具调用步骤，回答一次性返回（非流式）'
                : '答案只基于知识库内容，支持多轮追问，找不到时会明确拒答'
            }}</span>
            <span>
              检索 Top-K
              <select v-model.number="topK" style="margin-left: 4px">
                <option :value="3">3</option>
                <option :value="5">5</option>
                <option :value="8">8</option>
              </select>
            </span>
          </div>
        </div>
      </div>

      <aside class="chat-side">
        <div class="card">
          <div class="card-title">
            <h2>引用来源</h2>
            <span class="hint">点击卡片查看原文</span>
          </div>
          <div v-if="viewingHistoryCitations" class="cite-context">
            <span>正在查看历史回答的引用</span>
            <button type="button" class="btn-link" @click="backToLatest">回到最新</button>
          </div>
          <div v-if="!citations.length" class="mini-empty">
            提问后，这里会列出答案引用的知识库片段，<br />点击答案中的 [n] 可定位。
          </div>
          <div v-else class="citation-list">
            <div
              v-for="citation in citations"
              :id="'cite-' + citation.index"
              :key="citation.index"
              class="cite-card clickable"
              :style="
                activeCitation === citation.index
                  ? 'border-color: var(--primary); box-shadow: 0 0 0 2px rgba(79,70,229,0.12)'
                  : ''
              "
              :title="'点击查看原文：' + citation.documentName"
              @click="openCitation(citation)"
            >
              <div class="cite-head">
                <span class="cite-num">{{ citation.index }}</span>
                <span class="cite-doc">{{ citation.documentName }}</span>
                <span class="cite-open">原文 ↗</span>
              </div>
              <div style="font-size: 11.5px; color: var(--text-faint); margin-bottom: 4px">
                {{ citationLabel(citation) }}
              </div>
              <div
                class="cite-text"
                :style="activeCitation === citation.index ? '-webkit-line-clamp: unset' : ''"
              >
                {{ citation.content }}
              </div>
            </div>
          </div>
        </div>
      </aside>
    </div>

    <!-- 引用原文抽屉：点击右侧引用卡片打开，复用全局抽屉样式 -->
    <div v-if="drawerCitation" class="drawer-mask" @click.self="drawerCitation = null">
      <div class="drawer">
        <div class="drawer-head">
          <div>
            <h3>{{ drawerCitation.documentName }}</h3>
            <p>引用 [{{ drawerCitation.index }}] · {{ citationLabel(drawerCitation) }}</p>
          </div>
          <button type="button" class="close-btn" title="关闭" @click="drawerCitation = null">✕</button>
        </div>
        <div class="drawer-body">
          <div class="chunk-item">
            <div class="chunk-meta">
              <span class="chunk-index">#{{ drawerCitation.chunkIndex }}</span>
              <span v-if="drawerCitation.heading">{{ drawerCitation.heading }}</span>
              <span v-if="drawerCitation.chunkId">chunkId：{{ drawerCitation.chunkId }}</span>
            </div>
            <div class="chunk-text">{{ drawerCitation.content }}</div>
          </div>
        </div>
        <div class="drawer-foot">
          <span>来自文档：{{ drawerCitation.documentName }}</span>
          <button type="button" class="btn btn-ghost btn-sm" @click="drawerCitation = null">关闭</button>
        </div>
      </div>
    </div>
  </div>
</template>
