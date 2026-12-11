<script setup>
import { computed } from 'vue'

const props = defineProps({
  status: { type: String, default: '' },
})

const STATUS = {
  UPLOADED: { text: '已上传', cls: 'gray' },
  PARSING: { text: '处理中', cls: 'amber' },
  CHUNKED: { text: '已切块', cls: 'blue' },
  EMBEDDED: { text: '已向量化', cls: 'green' },
  FAILED: { text: '失败', cls: 'red' },
}

const meta = computed(() => STATUS[props.status] || { text: props.status || '未知', cls: 'gray' })
</script>

<template>
  <span class="badge" :class="'badge-' + meta.cls">{{ meta.text }}</span>
</template>
