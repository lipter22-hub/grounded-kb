<script setup>
import { computed, onMounted, ref } from 'vue'
import { api } from '../api'

const loading = ref(true)
const error = ref('')
const report = ref(null)

async function load() {
  loading.value = true
  error.value = ''
  try {
    report.value = await api.evaluation()
  } catch (e) {
    error.value = e.message
  } finally {
    loading.value = false
  }
}

onMounted(load)

const strategies = computed(() => (report.value && report.value.strategies) || [])
const bestStrategy = computed(() => strategies.value.find((item) => item.key === 'C') || strategies.value[0])
const chatMetrics = computed(() => (report.value && report.value.chat) || {})

const metrics = computed(() => {
  const best = bestStrategy.value || {}
  const chat = chatMetrics.value
  return [
    {
      label: 'Recall@5',
      value: best.recallAt5 != null ? best.recallAt5.toFixed(3) : '-',
      foot: '策略 C（混合召回 + Rerank）',
      good: (best.recallAt5 ?? 0) >= 0.9,
    },
    {
      label: 'MRR@10',
      value: best.mrrAt10 != null ? best.mrrAt10.toFixed(3) : '-',
      foot: '首个相关结果平均排名倒数',
      good: (best.mrrAt10 ?? 0) >= 0.9,
    },
    {
      label: '引用准确率',
      value:
        chat.citationAccuracy != null ? `${(chat.citationAccuracy * 100).toFixed(1)}%` : '-',
      foot: chat.citationTotal ? `${chat.citationCorrect}/${chat.citationTotal} 条引用命中` : '',
      good: (chat.citationAccuracy ?? 0) >= 0.8,
    },
    {
      label: '拒答正确率',
      value:
        chat.refusalAccuracy != null ? `${(chat.refusalAccuracy * 100).toFixed(1)}%` : '-',
      foot: chat.refusalTotal ? `${chat.refusalCorrect}/${chat.refusalTotal} 条应拒答` : '',
      good: (chat.refusalAccuracy ?? 0) >= 0.9,
    },
    {
      label: 'P95 延迟',
      value: chat.p95LatencyMs != null ? `${(chat.p95LatencyMs / 1000).toFixed(1)}s` : '-',
      foot: '端到端问答（策略 C）',
      good: false,
      warn: (chat.p95LatencyMs ?? 0) > 15000,
    },
  ]
})

function typeLabel(type) {
  return type === 'refusal' ? '应拒答' : '可回答'
}

function rankClass(rank) {
  if (rank === 1) return 'rank-1'
  if (!rank || rank > 5) return 'rank-bad'
  return ''
}

function questionRows() {
  return (report.value && report.value.perQuestion) || []
}

function formatGeneratedAt(value) {
  if (!value) return '-'
  return String(value).replace('T', ' ').slice(0, 19)
}
</script>

<template>
  <div class="page-inner">
    <div v-if="loading" class="card card-pad empty">
      <span class="spinner dark"></span> 加载评测报告…
    </div>

    <div v-else-if="error" class="card card-pad">
      <div class="empty">
        <div class="empty-icon">📊</div>
        评测报告接口未就绪：{{ error }}
        <div style="margin-top: 10px; font-size: 12.5px; line-height: 1.8; color: var(--text-muted)">
          评测报告由后端集成测试生成（真实 Embedding / Rerank / LLM + 评测集）。<br />
          先生成报告：
          <code style="background: #f1f5f9; padding: 2px 6px; border-radius: 4px">
            cd backend &amp;&amp; mvn test -Dtest=EvaluationTest -Deval.enabled=true
          </code>
        </div>
      </div>
    </div>

    <template v-else-if="report">
      <div class="report-meta">
        <span>生成时间：{{ formatGeneratedAt(report.generatedAt) }}</span>
        <span>评测集：{{ report.questionCount }} 条（{{ report.answerableCount }} 可回答 + {{ report.refusalCount }} 应拒答）</span>
        <span>知识库：{{ report.documentCount }} 篇文档</span>
        <span>策略：3 组对比（纯向量 / 混合召回 / 混合召回 + Rerank）</span>
      </div>

      <div class="metric-grid">
        <div
          v-for="metric in metrics"
          :key="metric.label"
          class="card metric"
          :class="{ good: metric.good, warn: metric.warn }"
        >
          <div class="metric-label">{{ metric.label }}</div>
          <div class="metric-value">{{ metric.value }}</div>
          <div class="metric-foot">{{ metric.foot }}</div>
        </div>
      </div>

      <div class="card">
        <div class="card-title">
          <h2>检索策略对比</h2>
          <span class="hint">同一评测集、同一 Top-10 深度</span>
        </div>
        <div class="table-wrap">
          <table class="data">
            <thead>
              <tr>
                <th>策略</th>
                <th>Recall@5</th>
                <th>Recall@10</th>
                <th>MRR@10</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="strategy in strategies" :key="strategy.key">
                <td>
                  <span class="badge" :class="'badge-' + (strategy.key === 'C' ? 'green' : 'gray')">
                    策略 {{ strategy.key }}
                  </span>
                  {{ strategy.name }}
                </td>
                <td>{{ strategy.recallAt5 != null ? strategy.recallAt5.toFixed(3) : '-' }}</td>
                <td>{{ strategy.recallAt10 != null ? strategy.recallAt10.toFixed(3) : '-' }}</td>
                <td>
                  <strong>{{ strategy.mrrAt10 != null ? strategy.mrrAt10.toFixed(3) : '-' }}</strong>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div style="padding: 0 20px 18px">
          <div class="strategy-note">
            结论：小语料下 Recall 已饱和，MRR 才能体现差异；Rerank 对排序提升明显。混合召回在
            当前语料上略低于纯向量（BM25 噪声被 RRF 放大），属如实记录，评测集仍待扩充。
          </div>
        </div>
      </div>

      <div class="card">
        <div class="card-title">
          <h2>逐题检索结果</h2>
          <span class="hint">数字为首个相关切块的排名（-1 表示未命中）</span>
        </div>
        <div class="table-wrap">
          <table class="data per-question">
            <thead>
              <tr>
                <th>#</th>
                <th>类型</th>
                <th style="min-width: 320px">问题</th>
                <th>纯向量</th>
                <th>混合召回</th>
                <th>+ Rerank</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in questionRows()" :key="row.id">
                <td>{{ row.id }}</td>
                <td>
                  <span class="badge" :class="'badge-' + (row.type === 'refusal' ? 'amber' : 'gray')">
                    {{ typeLabel(row.type) }}
                  </span>
                </td>
                <td class="cell-wrap">{{ row.question }}</td>
                <td><span class="rank-pill" :class="rankClass(row.ranks && row.ranks.A)">{{ row.ranks && row.ranks.A ? row.ranks.A : '-' }}</span></td>
                <td><span class="rank-pill" :class="rankClass(row.ranks && row.ranks.B)">{{ row.ranks && row.ranks.B ? row.ranks.B : '-' }}</span></td>
                <td><span class="rank-pill" :class="rankClass(row.ranks && row.ranks.C)">{{ row.ranks && row.ranks.C ? row.ranks.C : '-' }}</span></td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <div class="card card-pad">
        <div class="card-title" style="padding: 0 0 10px; border: none">
          <h2>端到端问答指标（策略 C）</h2>
        </div>
        <div class="toolbar" style="gap: 26px; color: var(--text-muted); font-size: 13px">
          <span>拒答正确率：<strong style="color: var(--text)">{{ chatMetrics.refusalAccuracy != null ? (chatMetrics.refusalAccuracy * 100).toFixed(1) + '%' : '-' }}</strong></span>
          <span>引用准确率：<strong style="color: var(--text)">{{ chatMetrics.citationAccuracy != null ? (chatMetrics.citationAccuracy * 100).toFixed(1) + '%' : '-' }}</strong></span>
          <span>答案带引用比例：<strong style="color: var(--text)">{{ chatMetrics.answersWithCitation != null ? chatMetrics.answersWithCitation + '/' + chatMetrics.answeredCount : '-' }}</strong></span>
          <span>P95 延迟：<strong style="color: var(--text)">{{ chatMetrics.p95LatencyMs != null ? (chatMetrics.p95LatencyMs / 1000).toFixed(1) + 's' : '-' }}</strong></span>
        </div>
      </div>
    </template>
  </div>
</template>
