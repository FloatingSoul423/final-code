<script setup lang="ts">
/**
 * Kùzu 500 万 / 亿级学术检索工作台（无右侧详情侧边栏，点击任意论文进入统一详情页 /achievements/:id）。
 *
 * - 检索条件与标签页状态自动同步至 URL，从论文详情页返回时完整保留结果与筛选；
 * - 每条检索结果直接提供「开放全文 ↗」「OpenAlex 原文页 ↗」与「统一论文详情页 →」；
 * - 支持 BM25 游标检索、AD #3 在线语义向量检索、按 ID 直达详情页以及 500 万最短路径查询。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import {
  queryApi,
  type KuzuIndexedOverview,
  type KuzuSearchPage,
  type KuzuSemanticPage,
  type KuzuSemanticStatus,
} from '@/api'
import type { PathResult } from '@/api/types'
import { describeError } from '@/composables/useAsync'
import { useKeyboardWorkspace } from '@/composables/useKeyboardWorkspace'
import { useScopeStore } from '@/stores/scope'
import AsyncBlock from '@/components/AsyncBlock.vue'
import NatureBadge from '@/components/NatureBadge.vue'
import YearTrend from '@/components/YearTrend.vue'

const route = useRoute()
const router = useRouter()
const scope = useScopeStore()

type WorkspaceTab = 'bm25' | 'semantic' | 'path'

function readStr(val: unknown, fallback = ''): string {
  if (typeof val === 'string') return val
  if (Array.isArray(val) && typeof val[0] === 'string') return val[0]
  return fallback
}

function initialTab(): WorkspaceTab {
  const raw = readStr(route.query.tab)
  if (raw === 'semantic' || raw === 'path') return raw
  return 'bm25'
}

const activeTab = ref<WorkspaceTab>(initialTab())
const showYearChart = ref(false)
const filtersOpen = ref(
  Boolean(route.query.yearFrom || route.query.yearTo || route.query.topic || route.query.organization),
)

// ---------------------------------------------------------------------------
// 1. Kùzu 索引概览
// ---------------------------------------------------------------------------
const overview = ref<KuzuIndexedOverview | null>(null)
const overviewLoading = ref(false)
const overviewError = ref('')

async function loadOverview() {
  overviewLoading.value = true
  overviewError.value = ''
  try {
    overview.value = await queryApi.indexedOverview(scope.nature)
  } catch (cause) {
    overview.value = null
    overviewError.value = describeError(cause).message
  } finally {
    overviewLoading.value = false
  }
}

const yearRows = computed(() =>
  (overview.value?.byYear ?? [])
    .slice()
    .sort((a, b) => a.year - b.year)
    .map((row) => ({ year: row.year, amount: row.count })),
)

// ---------------------------------------------------------------------------
// 2. BM25 游标检索（状态同步到 URL）
// ---------------------------------------------------------------------------
const keyword = ref(readStr(route.query.q, 'neural network'))
const yearFrom = ref(readStr(route.query.yearFrom))
const yearTo = ref(readStr(route.query.yearTo))
const topic = ref(readStr(route.query.topic))
const organization = ref(readStr(route.query.organization))
const limit = ref(20)
const manualWorkId = ref('OPENALEX:W2013873031')

const searchLoading = ref(false)
const searchError = ref('')
const searchErrorCode = ref('')
const searchElapsedMs = ref<number | null>(null)
const pageData = ref<KuzuSearchPage | null>(null)
const cursorStack = ref<(string | undefined)[]>([undefined])
const pageNumber = ref(1)

const PRESET_KEYWORDS = [
  'neural network',
  'graph database',
  'machine learning',
  'quantum',
  'large language model',
  'cancer',
]

function paperDetailLink(workId: string) {
  return {
    name: 'achievement',
    params: { id: workId },
    query: { source: 'indexed' },
  }
}

function deriveSourceUrl(workId: string, provided?: string | null): string | null {
  if (provided) return provided
  const idx = workId.indexOf(':')
  if (idx <= 0) return null
  const prefix = workId.slice(0, idx).toUpperCase()
  const suffix = workId.slice(idx + 1).trim()
  if (!suffix) return null
  if (prefix === 'OPENALEX') return `https://openalex.org/${suffix}`
  if (prefix === 'DOI') return `https://doi.org/${suffix}`
  if (prefix === 'ARXIV') return `https://arxiv.org/abs/${suffix}`
  if (prefix === 'DBLP') return `https://dblp.org/rec/${suffix}`
  return null
}

function syncRouteQuery() {
  const nextQuery: Record<string, string> = {}
  if (activeTab.value !== 'bm25') nextQuery.tab = activeTab.value
  if (keyword.value.trim()) nextQuery.q = keyword.value.trim()
  if (yearFrom.value.trim()) nextQuery.yearFrom = yearFrom.value.trim()
  if (yearTo.value.trim()) nextQuery.yearTo = yearTo.value.trim()
  if (topic.value.trim()) nextQuery.topic = topic.value.trim()
  if (organization.value.trim()) nextQuery.organization = organization.value.trim()
  if (activeTab.value === 'path') {
    if (pathFrom.value.trim()) nextQuery.from = pathFrom.value.trim()
    if (pathTo.value.trim()) nextQuery.to = pathTo.value.trim()
  }
  router.replace({ path: '/indexed', query: nextQuery }).catch(() => {})
}

function jumpToWork() {
  const clean = manualWorkId.value.trim()
  if (!clean) return
  router.push(paperDetailLink(clean))
}

async function runSearch(cursor?: string, resetHistory = true) {
  const q = keyword.value.trim()
  if (!q) {
    searchError.value = '请输入至少一个检索关键词（BM25 全文检索要求非空关键词）。'
    searchErrorCode.value = ''
    return
  }
  syncRouteQuery()
  searchLoading.value = true
  searchError.value = ''
  searchErrorCode.value = ''
  const t0 = performance.now()
  try {
    const res = await queryApi.indexedSearch({
      q,
      dataNature: scope.nature,
      yearFrom: yearFrom.value ? Number(yearFrom.value) : undefined,
      yearTo: yearTo.value ? Number(yearTo.value) : undefined,
      topic: topic.value.trim() || undefined,
      organization: organization.value.trim() || undefined,
      limit: limit.value,
      cursor,
    })
    pageData.value = res
    searchElapsedMs.value = Math.round(performance.now() - t0)
    if (resetHistory) {
      cursorStack.value = [undefined]
      pageNumber.value = 1
    }
  } catch (cause) {
    const described = describeError(cause)
    searchError.value = described.message
    searchErrorCode.value = described.code
    pageData.value = null
  } finally {
    searchLoading.value = false
  }
}

async function nextPage() {
  const next = pageData.value?.nextCursor
  if (!next || searchLoading.value) return
  cursorStack.value.push(next)
  pageNumber.value += 1
  await runSearch(next, false)
}

async function prevPage() {
  if (pageNumber.value <= 1 || searchLoading.value) return
  cursorStack.value.pop()
  pageNumber.value -= 1
  const prev = cursorStack.value[cursorStack.value.length - 1]
  await runSearch(prev, false)
}

function pickPreset(word: string) {
  activeTab.value = 'bm25'
  keyword.value = word
  runSearch(undefined, true)
}

// ---------------------------------------------------------------------------
// 3. AD #3 在线语义向量检索
// ---------------------------------------------------------------------------
const semanticStatus = ref<KuzuSemanticStatus | null>(null)
const semanticStatusLoading = ref(false)
const semanticStatusError = ref('')
const semanticQuery = ref('deep learning for molecular graph representation')
const semanticLimit = ref(15)
const semanticLoading = ref(false)
const semanticError = ref('')
const semanticErrorCode = ref('')
const semanticData = ref<KuzuSemanticPage | null>(null)
const semanticElapsedMs = ref<number | null>(null)

async function loadSemanticStatus() {
  semanticStatusLoading.value = true
  semanticStatusError.value = ''
  try {
    semanticStatus.value = await queryApi.indexedSemanticStatus()
  } catch (cause) {
    semanticStatus.value = null
    semanticStatusError.value = describeError(cause).message
  } finally {
    semanticStatusLoading.value = false
  }
}

async function runSemanticSearch() {
  const q = semanticQuery.value.trim()
  if (!q) {
    semanticError.value = '请输入自然语言问题或研究主题进行语义召回。'
    return
  }
  semanticLoading.value = true
  semanticError.value = ''
  semanticErrorCode.value = ''
  const t0 = performance.now()
  try {
    semanticData.value = await queryApi.indexedSemanticSearch({
      q,
      dataNature: scope.nature,
      limit: semanticLimit.value,
    })
    semanticElapsedMs.value = Math.round(performance.now() - t0)
  } catch (cause) {
    const described = describeError(cause)
    semanticError.value = described.message
    semanticErrorCode.value = described.code
    semanticData.value = null
  } finally {
    semanticLoading.value = false
  }
}

// ---------------------------------------------------------------------------
// 4. 500 万学者合作最短路径
// ---------------------------------------------------------------------------
const pathFrom = ref(readStr(route.query.from, 'OA:A5074510607'))
const pathTo = ref(readStr(route.query.to, 'OA:A5036667256'))
const pathLoading = ref(false)
const pathError = ref('')
const pathResult = ref<PathResult | null>(null)
const pathElapsedMs = ref<number | null>(null)

async function runShortestPath() {
  if (!pathFrom.value.trim() || !pathTo.value.trim()) {
    pathError.value = '请填写起点与终点学者 ID（如 OA:A... 或 NAME:...）。'
    return
  }
  syncRouteQuery()
  pathLoading.value = true
  pathError.value = ''
  const t0 = performance.now()
  try {
    pathResult.value = await queryApi.shortestPath({
      from: pathFrom.value.trim(),
      to: pathTo.value.trim(),
      dataNature: scope.nature,
    })
    pathElapsedMs.value = Math.round(performance.now() - t0)
  } catch (cause) {
    pathError.value = describeError(cause).message
    pathResult.value = null
  } finally {
    pathLoading.value = false
  }
}

useKeyboardWorkspace({})

onMounted(() => {
  loadOverview()
  loadSemanticStatus()
  if (activeTab.value === 'path' && route.query.from && route.query.to) {
    runShortestPath()
  } else {
    runSearch(undefined, true)
  }
})

watch(
  () => scope.nature,
  () => {
    loadOverview()
    loadSemanticStatus()
    if (activeTab.value === 'bm25') runSearch(undefined, true)
  },
)
</script>

<template>
  <div class="cn-indexed-page">
    <div class="cn-workspace-head">
      <div>
        <h1>500 万 Kùzu 学术索引库</h1>
        <p class="small dim" style="margin: 2px 0 0">
          嵌入式列式图数据库与 BM25 / HNSW 读投影 · 点击任意论文进入统一展示页，查看完整摘要、原文链接、作者与多跳引文网络
        </p>
      </div>
      <div class="cn-workspace-meta">
        <NatureBadge :nature="scope.nature" />
        <span v-if="overview" class="tiny mono faint">
          {{ overview.generation }} · rev {{ overview.publishedRevision }}
        </span>
        <button
          type="button"
          class="cn-btn-outline small"
          :aria-expanded="showYearChart"
          @click="showYearChart = !showYearChart"
        >
          {{ showYearChart ? '收起年份图' : '年份分布图' }}
        </button>
      </div>
    </div>

    <!-- 紧凑 4 联指标带 -->
    <div v-if="overviewError" class="notice warn tiny">{{ overviewError }}</div>
    <div v-else class="grid cols-4 cn-kpi-strip">
      <div class="metric">
        <div class="metric-label">索引成果（Work）</div>
        <div class="metric-value">
          {{ overview ? overview.totalAchievements.toLocaleString() : overviewLoading ? '统计中…' : '—' }}
        </div>
        <div class="metric-sub">真实公开去重论文</div>
      </div>
      <div class="metric">
        <div class="metric-label">关联学者（Scholar）</div>
        <div class="metric-value">
          {{ overview ? overview.distinctScholars.toLocaleString() : overviewLoading ? '统计中…' : '—' }}
        </div>
        <div class="metric-sub">规范作者实体节点</div>
      </div>
      <div class="metric">
        <div class="metric-label">合格署名（Authored）</div>
        <div class="metric-value">
          {{ overview ? overview.qualifiedAuthorships.toLocaleString() : overviewLoading ? '统计中…' : '—' }}
        </div>
        <div class="metric-sub">合作图与最短路径依据</div>
      </div>
      <div class="metric">
        <div class="metric-label">站内引用（Cites）</div>
        <div class="metric-value">
          {{
            overview && overview.inSiteCitations !== undefined
              ? overview.inSiteCitations.toLocaleString()
              : overviewLoading
                ? '统计中…'
                : '—'
          }}
        </div>
        <div class="metric-sub">严格闭环有向引用边</div>
      </div>
    </div>

    <div v-if="showYearChart && yearRows.length" class="cn-panel">
      <div class="panel-head">
        <h2>500 万索引库年份分布（近 50 个活跃年份）</h2>
        <span class="tiny faint">实时聚合自 Kùzu Work 节点表（快照级只读缓存）</span>
      </div>
      <div class="panel-body">
        <YearTrend :rows="yearRows" :unknown-amount="0" />
      </div>
    </div>

    <!-- 模式切换 + 按 ID 直达统一论文页 -->
    <div class="cn-mode-bar" role="tablist" aria-label="检索模式">
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'bm25'"
        :class="['cn-pill', { active: activeTab === 'bm25' }]"
        @click="activeTab = 'bm25'; syncRouteQuery()"
      >
        BM25 全文检索
      </button>
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'semantic'"
        :class="['cn-pill', { active: activeTab === 'semantic' }]"
        @click="activeTab = 'semantic'; syncRouteQuery()"
      >
        HNSW 语义检索
        <span v-if="semanticStatus" class="cn-pill-dot" :class="semanticStatus.available ? 'ok' : 'warn'"></span>
      </button>
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'path'"
        :class="['cn-pill', { active: activeTab === 'path' }]"
        @click="activeTab = 'path'; syncRouteQuery()"
      >
        500 万最短路径
      </button>

      <form class="cn-quick-id-form" @submit.prevent="jumpToWork">
        <input
          v-model="manualWorkId"
          type="text"
          aria-label="按 ID 直达论文展示页"
          placeholder="直达论文 ID 如 OPENALEX:W2013873031"
          class="mono"
        />
        <button type="submit" class="cn-btn-tonal small">打开详情</button>
      </form>
    </div>

    <!-- TAB 1: BM25 游标检索（全宽清晰展示，无右侧边栏） -->
    <div v-show="activeTab === 'bm25'" class="cn-panel">
      <div class="panel-body">
        <form class="cn-composer" @submit.prevent="runSearch(undefined, true)">
          <input
            v-model="keyword"
            type="search"
            data-search-input="primary"
            aria-label="500万库 BM25 全文检索关键词"
            placeholder="输入英文学术关键词（按 / 聚焦），例如 neural network / quantum / graph database"
          />
          <kbd class="cn-kbd" aria-hidden="true">/</kbd>
          <button
            type="button"
            class="cn-btn-tonal small"
            :aria-expanded="filtersOpen"
            @click="filtersOpen = !filtersOpen"
          >
            筛选{{ yearFrom || yearTo || topic || organization ? ' ●' : '' }}
          </button>
          <button class="cn-btn-primary" type="submit" :disabled="searchLoading">
            {{ searchLoading ? '检索中…' : '检索' }}
          </button>
        </form>

        <div class="cn-preset-row">
          <span class="tiny faint">示例热词：</span>
          <button
            v-for="word in PRESET_KEYWORDS"
            :key="word"
            type="button"
            class="cn-chip-link"
            @click="pickPreset(word)"
          >
            {{ word }}
          </button>
        </div>

        <div v-if="filtersOpen" class="cn-filter-drawer">
          <div class="field">
            <label for="idx-y-from">起始年份</label>
            <input id="idx-y-from" v-model="yearFrom" type="number" placeholder="如 2018" />
          </div>
          <div class="field">
            <label for="idx-y-to">截止年份</label>
            <input id="idx-y-to" v-model="yearTo" type="number" placeholder="如 2026" />
          </div>
          <div class="field">
            <label for="idx-topic">主题精确筛选</label>
            <input id="idx-topic" v-model="topic" type="text" placeholder="如 Computer Science" />
          </div>
          <div class="field">
            <label for="idx-org">机构精确筛选</label>
            <input id="idx-org" v-model="organization" type="text" placeholder="机构规范名" />
          </div>
          <div class="field">
            <label for="idx-limit">每页条数</label>
            <select id="idx-limit" v-model.number="limit">
              <option :value="10">10 条</option>
              <option :value="20">20 条</option>
              <option :value="50">50 条</option>
            </select>
          </div>
        </div>

        <AsyncBlock
          :loading="searchLoading"
          :error="searchError"
          :error-code="searchErrorCode"
          :empty="!searchLoading && !searchError && (pageData?.items.length ?? 0) === 0"
          empty-text="当前条件在 500 万 Kùzu 索引中未命中成果，请更换关键词或放宽筛选。"
        >
          <template v-if="pageData">
            <div class="cn-results-toolbar">
              <span class="tiny dim mono">
                第 {{ pageNumber }} 页 · {{ pageData.items.length }} 条 · {{ pageData.ruleVersion }}
                <template v-if="searchElapsedMs !== null"> · {{ searchElapsedMs }} ms</template>
              </span>
              <div class="btn-row">
                <button class="cn-btn-outline small" type="button" :disabled="pageNumber <= 1 || searchLoading" @click="prevPage">
                  上一页
                </button>
                <button
                  class="cn-btn-primary small"
                  type="button"
                  :disabled="!pageData.nextCursor || searchLoading"
                  @click="nextPage"
                >
                  下一页（游标）
                </button>
              </div>
            </div>

            <div class="cn-result-list">
              <article v-for="item in pageData.items" :key="item.id" class="cn-result-card static-card">
                <div class="cn-result-card-main">
                  <h3 class="cn-paper-title">
                    <RouterLink :to="paperDetailLink(item.id)" class="cn-paper-title-link">
                      {{ item.title }}
                    </RouterLink>
                  </h3>
                  <div class="cn-result-card-meta">
                    <span class="mono tiny faint">{{ item.id }}</span>
                    <span v-if="item.publicationYear" class="cn-badge mono">{{ item.publicationYear }} 年</span>
                    <span class="cn-badge">{{ item.type }}</span>
                    <NatureBadge :nature="item.dataNature as 'REAL' | 'SIMULATED' | 'MIXED' | 'ALL'" />
                    <span v-if="item.fullTextUrl" class="cn-badge cn-badge--ok">开放全文</span>
                  </div>
                  <div class="result-links" style="margin-top: 8px">
                    <RouterLink :to="paperDetailLink(item.id)">查看完整详情与引文 →</RouterLink>
                    <a
                      v-if="item.fullTextUrl"
                      :href="item.fullTextUrl"
                      target="_blank"
                      rel="noopener noreferrer"
                    >
                      阅读开放全文 ↗
                    </a>
                    <a
                      v-if="deriveSourceUrl(item.id, item.sourceUrl)"
                      :href="deriveSourceUrl(item.id, item.sourceUrl)!"
                      target="_blank"
                      rel="noopener noreferrer"
                    >
                      {{ item.sourceName || 'OpenAlex' }} 原文页 ↗
                    </a>
                  </div>
                </div>
                <div class="cn-result-card-aside">
                  <span class="cn-score-pill mono" title="BM25 相关性得分">
                    BM25 {{ item.score.toFixed(2) }}
                  </span>
                </div>
              </article>
            </div>
          </template>
        </AsyncBlock>
      </div>
    </div>

    <!-- TAB 2: AD #3 HNSW 语义向量检索 -->
    <div v-show="activeTab === 'semantic'" class="cn-panel">
      <div class="panel-head">
        <h2>HNSW 向量语义检索（AD #3）</h2>
        <button type="button" class="cn-btn-tonal small" :disabled="semanticStatusLoading" @click="loadSemanticStatus">
          刷新索引状态
        </button>
      </div>
      <div class="panel-body">
        <div v-if="semanticStatusError" class="notice warn tiny">{{ semanticStatusError }}</div>
        <div
          v-else-if="semanticStatus"
          :class="['notice', 'tiny', semanticStatus.available ? 'info' : 'warn']"
        >
          <strong>{{ semanticStatus.available ? '语义检索已就绪' : '当前快照语义检索未就绪' }}：</strong>
          {{ semanticStatus.reason }}
          <div class="mono" style="margin-top: 4px">
            编码器：{{ semanticStatus.encoderEnabled ? `已启用 (${semanticStatus.encoderModel})` : '未启用' }} ·
            快照向量表：{{
              semanticStatus.snapshotModel
                ? `${semanticStatus.snapshotModel} (${semanticStatus.snapshotDimension}d, rev=${semanticStatus.snapshotRevision})`
                : '未挂载（AICS 已完成 237.8 万篇 384d 向量编码，挂载含 EmbeddingMeta 的快照后立即可搜）'
            }}
          </div>
        </div>

        <form class="cn-composer" @submit.prevent="runSemanticSearch">
          <input
            v-model="semanticQuery"
            type="search"
            aria-label="语义检索自然语言问题"
            placeholder="输入研究问题或概念短语，系统实时向量化并在 HNSW 索引中召回 Top-K 相似论文"
          />
          <select v-model.number="semanticLimit" aria-label="返回条数" style="width: auto">
            <option :value="10">Top 10</option>
            <option :value="15">Top 15</option>
            <option :value="30">Top 30</option>
          </select>
          <button class="cn-btn-primary" type="submit" :disabled="semanticLoading">
            {{ semanticLoading ? '向量召回中…' : '语义检索' }}
          </button>
        </form>

        <AsyncBlock
          :loading="semanticLoading"
          :error="semanticError"
          :error-code="semanticErrorCode"
          :empty="Boolean(semanticData && semanticData.items.length === 0)"
          empty-text="语义索引中未返回相似论文。"
        >
          <template v-if="semanticData">
            <div class="cn-results-toolbar">
              <span class="tiny dim mono">
                模型 {{ semanticData.model }} · 命中 {{ semanticData.items.length }} 篇
                <template v-if="semanticElapsedMs !== null"> · {{ semanticElapsedMs }} ms</template>
              </span>
            </div>
            <div class="cn-result-list">
              <article v-for="hit in semanticData.items" :key="hit.id" class="cn-result-card static-card">
                <div class="cn-result-card-main">
                  <h3 class="cn-paper-title">
                    <RouterLink :to="paperDetailLink(hit.id)" class="cn-paper-title-link">
                      {{ hit.title }}
                    </RouterLink>
                  </h3>
                  <div class="cn-result-card-meta">
                    <span class="mono tiny faint">{{ hit.id }}</span>
                    <NatureBadge :nature="hit.dataNature as 'REAL' | 'SIMULATED' | 'MIXED' | 'ALL'" />
                    <a
                      v-if="deriveSourceUrl(hit.id)"
                      :href="deriveSourceUrl(hit.id)!"
                      target="_blank"
                      rel="noopener noreferrer"
                      class="tiny"
                    >
                      OpenAlex 原文页 ↗
                    </a>
                  </div>
                </div>
                <div class="cn-result-card-aside">
                  <span class="cn-score-pill mono" title="余弦距离（越小越相近）">
                    d={{ hit.distance.toFixed(4) }}
                  </span>
                </div>
              </article>
            </div>
          </template>
        </AsyncBlock>
      </div>
    </div>

    <!-- TAB 3: 500 万合作最短路径 -->
    <div v-show="activeTab === 'path'" class="cn-panel">
      <div class="panel-head">
        <h2>500 万图谱合作最短路径（Kùzu 原生 ALL SHORTEST）</h2>
        <span class="tiny faint">1,079 万学者 / 2,290 万合著边 · 点击逐跳论文进入统一论文展示页</span>
      </div>
      <div class="panel-body">
        <form class="cn-path-form" @submit.prevent="runShortestPath">
          <div class="field">
            <label for="idx-path-from">起点学者 ID</label>
            <input id="idx-path-from" v-model="pathFrom" type="text" class="mono" placeholder="OA:A5074510607" />
          </div>
          <div class="field">
            <label for="idx-path-to">终点学者 ID</label>
            <input id="idx-path-to" v-model="pathTo" type="text" class="mono" placeholder="OA:A5036667256" />
          </div>
          <button class="cn-btn-primary" type="submit" :disabled="pathLoading">
            {{ pathLoading ? '计算中…' : '查找最短路径' }}
          </button>
        </form>

        <div v-if="pathError" class="notice warn tiny" style="margin-top: 10px">{{ pathError }}</div>
        <div v-if="pathResult" class="cn-path-result">
          <div class="cn-path-summary">
            <span :class="['cn-badge', pathResult.reachable ? 'cn-badge--ok' : 'cn-badge--warn']">
              {{ pathResult.reachable ? `可达 · ${pathResult.hops} 跳` : '6 跳内不可达' }}
            </span>
            <span v-if="pathElapsedMs !== null" class="tiny mono faint">耗时 {{ pathElapsedMs }} ms</span>
            <span class="tiny mono dim">{{ pathResult.path.join(' → ') }}</span>
          </div>

          <ol v-if="pathResult.hopEvidence?.length" class="cn-hop-timeline">
            <li v-for="(ev, idx) in pathResult.hopEvidence" :key="idx">
              <div class="tiny mono dim">{{ ev.from }} ↔ {{ ev.to }}</div>
              <RouterLink :to="paperDetailLink(ev.workId)" class="cn-paper-title-link small">
                {{ ev.title }}
              </RouterLink>
              <div class="tiny mono faint" style="display: flex; gap: 10px; flex-wrap: wrap; margin-top: 2px">
                <span>{{ ev.workId }}</span>
                <a
                  v-if="deriveSourceUrl(ev.workId)"
                  :href="deriveSourceUrl(ev.workId)!"
                  target="_blank"
                  rel="noopener noreferrer"
                >
                  OpenAlex 原文页 ↗
                </a>
              </div>
            </li>
          </ol>
          <p class="tiny faint" style="margin: 8px 0 0">{{ pathResult.note }}</p>
        </div>
      </div>
    </div>
  </div>
</template>
