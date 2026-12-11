<script setup>
import { computed, inject, onBeforeUnmount, onMounted, ref } from 'vue'
import { api, formatBytes, formatDateTime } from '../api'
import StatusBadge from '../components/StatusBadge.vue'
import ChunkDrawer from '../components/ChunkDrawer.vue'

const notify = inject('notify', () => {})

const documents = ref([])
const loading = ref(false)
const uploading = ref(false)
const error = ref('')
const drawerDoc = ref(null)
const fileInput = ref(null)
const busy = ref({})

const PROCESSING = new Set(['UPLOADED', 'PARSING', 'CHUNKED'])

let pollTimer = null

const counts = computed(() => {
  const result = { total: documents.value.length, processing: 0, embedded: 0, failed: 0 }
  for (const doc of documents.value) {
    if (PROCESSING.has(doc.status)) result.processing += 1
    else if (doc.status === 'EMBEDDED') result.embedded += 1
    else if (doc.status === 'FAILED') result.failed += 1
  }
  return result
})

const hasProcessing = computed(() => documents.value.some((doc) => PROCESSING.has(doc.status)))

function syncPolling() {
  if (hasProcessing.value && !pollTimer) {
    pollTimer = setInterval(refresh, 2500)
  } else if (!hasProcessing.value && pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

async function refresh() {
  loading.value = true
  error.value = ''
  try {
    documents.value = await api.listDocuments()
  } catch (e) {
    error.value = e.message
  } finally {
    loading.value = false
    syncPolling()
  }
}

function onPickFile() {
  fileInput.value?.click()
}

async function onFileChange(event) {
  const file = event.target.files && event.target.files[0]
  event.target.value = ''
  if (!file) return
  uploading.value = true
  try {
    const result = await api.upload(file)
    notify(`已上传：${result.originalName}（后台处理中）`)
    await refresh()
  } catch (e) {
    notify(`上传失败：${e.message}`, 'error')
  } finally {
    uploading.value = false
  }
}

async function reparse(doc) {
  busy.value = { ...busy.value, [doc.id]: true }
  try {
    await api.reparse(doc.id)
    notify(`已触发重新解析：${doc.originalName}`)
    await refresh()
  } catch (e) {
    notify(`重新解析失败：${e.message}`, 'error')
  } finally {
    const next = { ...busy.value }
    delete next[doc.id]
    busy.value = next
  }
}

function extensionOf(name) {
  const dot = name ? name.lastIndexOf('.') : -1
  return dot > 0 ? name.slice(dot + 1) : 'doc'
}

function canReparse(doc) {
  return doc.status === 'UPLOADED' || doc.status === 'FAILED'
}

onMounted(refresh)
onBeforeUnmount(() => {
  if (pollTimer) clearInterval(pollTimer)
})
</script>

<template>
  <div class="page-inner">
    <div class="stats-grid">
      <div class="card stat">
        <div class="stat-label">文档总数</div>
        <div class="stat-value">{{ counts.total }}</div>
        <div class="stat-foot">知识库中的全部文件</div>
      </div>
      <div class="card stat">
        <div class="stat-label">处理中</div>
        <div class="stat-value">{{ counts.processing }}</div>
        <div class="stat-foot">解析 / 切块 / 向量化</div>
      </div>
      <div class="card stat">
        <div class="stat-label">已完成</div>
        <div class="stat-value">{{ counts.embedded }}</div>
        <div class="stat-foot">可被问答检索（EMBEDDED）</div>
      </div>
      <div class="card stat">
        <div class="stat-label">失败</div>
        <div class="stat-value">{{ counts.failed }}</div>
        <div class="stat-foot">可手动重新解析</div>
      </div>
    </div>

    <div class="card">
      <div class="card-title">
        <h2>
          文档列表
          <span class="hint">· {{ documents.length }} 篇</span>
        </h2>
        <div class="toolbar">
          <input
            ref="fileInput"
            type="file"
            accept=".pdf,.docx,.txt,.md"
            hidden
            @change="onFileChange"
          />
          <button class="btn btn-ghost" :disabled="loading" @click="refresh">刷新</button>
          <button class="btn btn-primary" :disabled="uploading" @click="onPickFile">
            <span v-if="uploading" class="spinner"></span>
            {{ uploading ? '上传中…' : '上传文档' }}
          </button>
        </div>
      </div>

      <div v-if="error" class="empty error-text">
        加载失败：{{ error }}
        <div style="margin-top: 8px; color: var(--text-faint)">
          请确认后端已启动（默认 http://localhost:8080）
        </div>
      </div>
      <div v-else-if="!documents.length" class="empty">
        <div class="empty-icon">📄</div>
        还没有文档，点击右上角「上传文档」开始
        <div style="margin-top: 6px; font-size: 12px">支持 PDF / Word(.docx) / Markdown / TXT，单文件最大 20MB</div>
      </div>
      <div v-else class="table-wrap">
        <table class="data">
          <thead>
            <tr>
              <th>文档</th>
              <th>状态</th>
              <th>大小</th>
              <th>切块数</th>
              <th>上传时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="doc in documents" :key="doc.id">
              <td>
                <div class="cell-name">
                  <div class="file-icon">{{ extensionOf(doc.originalName) }}</div>
                  <div>
                    <div class="file-name">{{ doc.originalName }}</div>
                    <div class="file-sub">ID {{ doc.id }} · {{ doc.contentType || '未知类型' }}</div>
                  </div>
                </div>
              </td>
              <td>
                <StatusBadge :status="doc.status" />
                <div v-if="doc.errorMessage" class="error-text" style="margin-top: 4px">
                  {{ doc.errorMessage }}
                </div>
              </td>
              <td>{{ formatBytes(doc.sizeBytes) }}</td>
              <td>{{ doc.chunkCount ?? '-' }}</td>
              <td>{{ formatDateTime(doc.createdAt) }}</td>
              <td>
                <div class="toolbar">
                  <button
                    class="btn btn-link"
                    :disabled="!doc.chunkCount"
                    @click="drawerDoc = doc"
                  >
                    切块预览
                  </button>
                  <button
                    v-if="canReparse(doc)"
                    class="btn btn-link"
                    :disabled="busy[doc.id]"
                    @click="reparse(doc)"
                  >
                    {{ busy[doc.id] ? '触发中…' : '重新解析' }}
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <ChunkDrawer v-if="drawerDoc" :document="drawerDoc" @close="drawerDoc = null" />
  </div>
</template>
