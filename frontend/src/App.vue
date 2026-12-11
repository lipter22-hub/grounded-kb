<script setup>
import { onMounted, provide, reactive, ref } from 'vue'
import SideNav from './components/SideNav.vue'
import ToastHost from './components/ToastHost.vue'
import DocumentsView from './views/DocumentsView.vue'
import ChatView from './views/ChatView.vue'
import EvaluationView from './views/EvaluationView.vue'
import { api } from './api'

const activeView = ref('documents')
const toasts = ref([])
let toastSeq = 0

function notify(text, type = 'success') {
  const id = ++toastSeq
  toasts.value.push({ id, text, type })
  setTimeout(() => {
    toasts.value = toasts.value.filter((item) => item.id !== id)
  }, 3200)
}

provide('notify', notify)

const health = reactive({ ok: false, checked: false })

onMounted(async () => {
  try {
    await api.health()
    health.ok = true
  } catch {
    health.ok = false
  } finally {
    health.checked = true
  }
})

const titles = {
  documents: { title: '文档管理', subtitle: '上传文档，查看解析、切块与向量化状态' },
  chat: { title: '知识问答', subtitle: '基于知识库的检索增强问答，答案带引用来源' },
  evaluation: { title: '评测报告', subtitle: 'Recall / MRR / 引用准确率 / 拒答 / 延迟' },
}
</script>

<template>
  <div class="app-shell">
    <SideNav :active="activeView" @change="activeView = $event" />

    <main class="main">
      <header class="topbar">
        <div>
          <h1>{{ titles[activeView].title }}</h1>
          <p>{{ titles[activeView].subtitle }}</p>
        </div>
        <div class="topbar-right">
          <span class="dot" :class="{ bad: health.checked && !health.ok }"></span>
          <span>{{ health.checked ? (health.ok ? '后端连接正常' : '后端未连接') : '检查中…' }}</span>
        </div>
      </header>

      <div class="page">
        <DocumentsView v-show="activeView === 'documents'" />
        <ChatView v-show="activeView === 'chat'" />
        <EvaluationView v-show="activeView === 'evaluation'" />
      </div>
    </main>

    <ToastHost :toasts="toasts" />
  </div>
</template>
