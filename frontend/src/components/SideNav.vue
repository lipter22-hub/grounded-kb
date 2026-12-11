<script setup>
defineProps({
  active: { type: String, required: true },
})

defineEmits(['change'])

const items = [
  { key: 'documents', label: '文档管理', icon: '📄' },
  { key: 'chat', label: '知识问答', icon: '💬' },
  { key: 'evaluation', label: '评测报告', icon: '📊' },
]
</script>

<template>
  <aside class="sidebar">
    <div class="brand">
      <div class="brand-mark">知</div>
      <div>
        <div class="brand-name">知源知识库</div>
        <div class="brand-sub">Grounded KB</div>
      </div>
    </div>

    <nav class="nav">
      <button
        v-for="item in items"
        :key="item.key"
        class="nav-item"
        :class="{ active: item.key === active }"
        @click="$emit('change', item.key)"
      >
        <span class="nav-icon">{{ item.icon }}</span>
        <span>{{ item.label }}</span>
      </button>
    </nav>

    <div class="sidebar-foot">
      RAG 文档问答演示<br />
      Vue 3 + Vite · Day 8
    </div>
  </aside>
</template>
