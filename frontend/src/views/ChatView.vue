<script setup>
import { computed, inject, nextTick, reactive, ref, watch } from 'vue'
import { chatStream } from '../api'

const notify = inject('notify', () => {})

const messages = ref([])
const input = ref('')
const sending = ref(false)
const topK = ref(5)
const scrollEl = ref(null)
const activeCitation = ref(null)

const suggestions = [
  'Recall@k 和 MRR 怎么计算？',
  '部署这个服务需要设置哪些环境变量？',
  '这个项目的评测指标是怎么定义的？',
]

const lastAssistant = computed(
  () => [...messages.value].reverse().find((message) => message.role === 'assistant') || null,
)
const citations = computed(() => (lastAssistant.value && lastAssistant.value.citations) || [])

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

function onAnswerClick(event) {
  const n = event.target && event.target.dataset ? event.target.dataset.cite : null
  if (!n) return
  activeCitation.value = Number(n)
  const el = document.getElementById(`cite-${n}`)
  if (el) el.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
}

function onEnter(event) {
  if (event.isComposing) return
  event.preventDefault()
  send()
}

async function send(preset) {
  const question = (preset != null ? preset : input.value).trim()
  if (!question || sending.value) return
  input.value = ''
  sending.value = true
  activeCitation.value = null

  const userMessage = reactive({ role: 'user', text: question })
  const botMessage = reactive({
    role: 'assistant',
    text: '',
    streaming: true,
    refused: false,
    citations: [],
    latencyMs: null,
    error: '',
  })
  messages.value.push(userMessage, botMessage)

  await chatStream(question, {
    topK: topK.value,
    onMeta(meta) {
      if (!meta) return
      botMessage.citations = meta.citations || []
      botMessage.refused = Boolean(meta.refused)
    },
    onToken(token) {
      if (token && token.delta) botMessage.text += token.delta
    },
    onDone(done) {
      if (done) {
        botMessage.text = done.answer || botMessage.text
        botMessage.citations = done.citations || []
        botMessage.refused = Boolean(done.refused)
        botMessage.latencyMs = done.latencyMs != null ? done.latencyMs : null
      }
      botMessage.streaming = false
      sending.value = false
    },
    onError(err) {
      botMessage.error = err.message
      botMessage.streaming = false
      sending.value = false
      notify(`回答失败：${err.message}`, 'error')
    },
  })

  if (botMessage.streaming) {
    botMessage.streaming = false
    sending.value = false
  }
}

function citationLabel(citation) {
  return citation.heading || `切块 #${citation.chunkIndex}`
}
</script>

<template>
  <div class="page-inner">
    <div class="chat-layout">
      <div class="card chat-card">
        <div ref="scrollEl" class="chat-scroll">
          <div v-if="!messages.length" class="empty" style="padding-top: 30px">
            <div class="empty-icon">💬</div>
            基于你的知识库回答，答案会标注引用来源
            <div style="margin-top: 14px" class="suggest">
              <button
                v-for="item in suggestions"
                :key="item"
                class="suggest-chip"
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
            <div>
              <div
                v-if="message.role === 'user'"
                class="bubble bubble-user"
              >{{ message.text }}</div>

              <template v-else>
                <div
                  class="bubble bubble-bot"
                  :class="{ refused: message.refused }"
                >
                  <div
                    v-if="message.text"
                    class="answer-text"
                    @click="onAnswerClick"
                    v-html="formatAnswer(message.text)"
                  ></div>
                  <div v-else-if="message.streaming" class="typing"></div>
                  <div v-else-if="message.error" class="error-text">{{ message.error }}</div>
                  <div v-if="message.streaming && message.text" class="typing"></div>
                </div>
                <div class="msg-meta">
                  <span v-if="message.refused">未在知识库中找到可靠依据</span>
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
              placeholder="输入问题，Enter 发送，Shift + Enter 换行"
              @keydown.enter.exact="onEnter"
            ></textarea>
            <button class="btn btn-primary" :disabled="sending || !input.trim()" @click="send()">
              <span v-if="sending" class="spinner"></span>
              {{ sending ? '回答中' : '发送' }}
            </button>
          </div>
          <div class="chat-hint">
            <span>答案只基于知识库内容，找不到时会明确拒答</span>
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
            <span class="hint">答案中的 [n]</span>
          </div>
          <div v-if="!citations.length" class="mini-empty">
            提问后，这里会列出答案引用的知识库片段，<br />点击答案中的 [n] 可定位。
          </div>
          <div v-else class="citation-list">
            <div
              v-for="citation in citations"
              :id="'cite-' + citation.index"
              :key="citation.index"
              class="cite-card"
              :style="
                activeCitation === citation.index
                  ? 'border-color: var(--primary); box-shadow: 0 0 0 2px rgba(79,70,229,0.12)'
                  : ''
              "
            >
              <div class="cite-head">
                <span class="cite-num">{{ citation.index }}</span>
                <span>{{ citation.documentName }}</span>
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
  </div>
</template>
