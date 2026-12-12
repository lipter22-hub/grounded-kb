<script setup>
import { computed, onMounted, ref } from 'vue'
import { api } from '../api'

const props = defineProps({
  document: { type: Object, required: true },
})

defineEmits(['close'])

const size = 10
const loading = ref(true)
const error = ref('')
const page = ref(1)
const data = ref({ total: 0, items: [], totalPages: 0 })

const totalPages = computed(() => (data.value ? data.value.totalPages : 0))

function headingOf(chunk) {
  if (!chunk.metadata) return ''
  try {
    const meta = JSON.parse(chunk.metadata)
    return meta && meta.heading ? meta.heading : ''
  } catch {
    return ''
  }
}

async function load(targetPage) {
  loading.value = true
  error.value = ''
  try {
    data.value = await api.chunks(props.document.id, targetPage, size)
    page.value = targetPage
  } catch (e) {
    error.value = e.message
  } finally {
    loading.value = false
  }
}

onMounted(() => load(1))
</script>

<template>
  <div class="drawer-mask" @click.self="$emit('close')">
    <div class="drawer">
      <div class="drawer-head">
        <div>
          <h3>切块预览</h3>
          <p>{{ props.document.originalName }} · 共 {{ data.total }} 块</p>
        </div>
        <button class="close-btn" title="关闭" @click="$emit('close')">✕</button>
      </div>

      <div class="drawer-body">
        <div v-if="loading" class="empty"><span class="spinner dark"></span></div>
        <div v-else-if="error" class="empty error-text">{{ error }}</div>
        <template v-else>
          <div v-for="chunk in data.items" :key="chunk.chunkIndex" class="chunk-item">
            <div class="chunk-meta">
              <span class="chunk-index">#{{ chunk.chunkIndex }}</span>
              <span>{{ chunk.tokenCount }} tokens</span>
              <span v-if="headingOf(chunk)">· {{ headingOf(chunk) }}</span>
            </div>
            <div class="chunk-text">{{ chunk.content }}</div>
          </div>
          <div v-if="!data.items.length" class="empty">暂无切块</div>
        </template>
      </div>

      <div class="drawer-foot">
        <span>第 {{ totalPages ? page : 0 }} / {{ totalPages }} 页</span>
        <div class="toolbar">
          <button class="btn btn-ghost btn-sm" :disabled="page <= 1 || loading" @click="load(page - 1)">
            上一页
          </button>
          <button class="btn btn-ghost btn-sm" :disabled="page >= totalPages || loading" @click="load(page + 1)">
            下一页
          </button>
        </div>
      </div>
    </div>
  </div>
</template>
