<script setup lang="ts">
/**
 * 关键词热点（FR13）。
 *
 * 这一页刻意只做三件事：给年份窗、给数据口径、列排名。理由：
 *  1. 热点榜最容易被误读成「学术质量排名」或「趋势预测」。需求明确不做趋势预测、不做质量评价，
 *     所以页面上不画预测线、不标「上升/下降」，只给窗口内的计数与占比；
 *  2. 领域是多对多，占比之和会超过 100%。这句话必须出现在数字旁边，而不是折叠在「口径说明」里；
 *  3. 样本不足时不给「参考排名」——那种排名会被截图带走，然后在别的场合被当成结论。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { aiApi, queryApi, type AiHotspotSummarySuggestion } from '@/api'
import { useScopeStore } from '@/stores/scope'
import { describeError, useAsync } from '@/composables/useAsync'
import CnIcon from '@/components/CnIcon.vue'
import AsyncBlock from '@/components/AsyncBlock.vue'

const scope = useScopeStore()

/** 年份输入用字符串保存：空串表示「不限」，比 null 更好绑到 input 上。 */
const yearFrom = ref('')
const yearTo = ref('')
const yearError = ref('')
const appliedYears = ref<{ yearFrom: number | null; yearTo: number | null }>({
  yearFrom: null,
  yearTo: null,
})

const limit = 20

const hotspots = useAsync<Record<string, unknown>>(() =>
  queryApi.keywordHotspots({
    dataNature: scope.nature,
    ...appliedYears.value,
    limit,
  }),
)

interface HotspotItem {
  topicId: string
  canonicalName?: string | null
  canonicalNameKnown?: boolean
  achievements: number
  sourceProvided: number
  systemInferred: number
  firstYear?: number | null
  lastYear?: number | null
  shareOfSample?: number | null
}

const items = computed<HotspotItem[]>(
  () => (hotspots.data.value?.items as HotspotItem[] | undefined) ?? [],
)
const sampleSize = computed(() => Number(hotspots.data.value?.sampleSize ?? 0))
// 「有标注的领域总数」与「本页显示几行」分开显示：只显示行数时，样本 8701 篇却只有 2 行的画面
// 会被读成「热点只有两个」，而实际是这两个领域占了绝大多数论文。
const topicCount = computed(() => Number(hotspots.data.value?.topicsWithKeywords ?? 0))
const sparse = computed(() => hotspots.data.value?.sparse === true)
const note = computed(() => String(hotspots.data.value?.note ?? ''))
const windowLabel = computed(() => {
  const w = hotspots.data.value?.window as { label?: string } | undefined
  return w?.label ?? '全时段'
})
const rules = computed(() => {
  const raw = hotspots.data.value?.countingRules as Record<string, string> | undefined
  return raw ? Object.entries(raw) : []
})

function apply() {
  yearError.value = ''
  const from = yearFrom.value ? Number(yearFrom.value) : null
  const to = yearTo.value ? Number(yearTo.value) : null
  if (from !== null && to !== null && from > to) {
    yearError.value = '起始年份不能晚于结束年份。'
    return
  }
  appliedYears.value = { yearFrom: from, yearTo: to }
  refreshHotspots()
}

function reset() {
  yearFrom.value = ''
  yearTo.value = ''
  apply()
}

function share(item: HotspotItem): string {
  if (item.shareOfSample === null || item.shareOfSample === undefined) return '—'
  return `${item.shareOfSample}%`
}

function span(item: HotspotItem): string {
  if (!item.firstYear && !item.lastYear) return '年份未提供'
  if (item.firstYear === item.lastYear) return String(item.firstYear)
  return `${item.firstYear ?? '?'}–${item.lastYear ?? '?'}`
}

// AD #5: Ollama 热点摘要辅助（严格 advisoryOnly=true，基于当前真实统计计数生成）
const aiSummaryLoading = ref(false)
const aiSummaryError = ref('')
const aiSummary = ref<AiHotspotSummarySuggestion | null>(null)
let aiRequest = 0

function refreshHotspots() {
  aiRequest += 1
  aiSummary.value = null
  aiSummaryError.value = ''
  aiSummaryLoading.value = false
  void hotspots.run()
}

async function generateAiSummary() {
  if (items.value.length === 0) return
  const request = ++aiRequest
  aiSummaryLoading.value = true
  aiSummaryError.value = ''
  try {
    const result = await aiApi.hotspotSummary({
      dataNature: scope.nature,
      ...appliedYears.value,
      keywords: items.value.slice(0, 20).map((it) => ({
        keyword: it.canonicalNameKnown === false ? it.topicId : (it.canonicalName ?? it.topicId),
        count: it.achievements,
        peakYear: it.lastYear ?? null,
      })),
    })
    if (request === aiRequest) aiSummary.value = result
  } catch (cause) {
    if (request !== aiRequest) return
    aiSummary.value = null
    aiSummaryError.value = describeError(cause).message
  } finally {
    if (request === aiRequest) aiSummaryLoading.value = false
  }
}

onMounted(refreshHotspots)
watch(() => scope.nature, refreshHotspots)
</script>

<template>
  <div>
    <header class="cn-public-head">
      <h1>关键词热点</h1>
      <p>按论文发表年份查看活跃领域，探索来源标注与系统推断的分布。</p>
    </header>

    <div class="panel">
      <div class="panel-head">
        <h2>统计年份</h2>
      </div>
      <div class="panel-body">
        <form class="cn-hotspot-filters" @submit.prevent="apply">
          <div class="field">
            <label for="hs-from">起始年份（含）</label>
            <input id="hs-from" v-model="yearFrom" type="number" placeholder="不限" />
          </div>
          <div class="field">
            <label for="hs-to">结束年份（含）</label>
            <input id="hs-to" v-model="yearTo" type="number" placeholder="不限" />
          </div>
          <button class="cn-btn-primary" type="submit" :disabled="hotspots.loading.value">统计热点</button>
          <button class="cn-btn-outline" type="button" :disabled="hotspots.loading.value" @click="reset">清空</button>
        </form>
        <div v-if="yearError" class="notice warn cn-hotspot-note">{{ yearError }}</div>
        <p class="tiny dim cn-hotspot-note">
          当前窗口：{{ windowLabel }} · 数据口径 {{ scope.nature }} ·
          样本 {{ sampleSize.toLocaleString() }} 篇公开论文 ·
          有领域标注的领域 {{ topicCount.toLocaleString() }} 个（本页显示 {{ items.length }} 个）
        </p>
      </div>
    </div>

    <div v-if="sparse && !hotspots.loading.value" class="notice warn">
      {{ note }}
    </div>
    <div v-else-if="note" class="notice info">{{ note }}</div>

    <AsyncBlock
      :loading="hotspots.loading.value"
      :error="hotspots.error.value"
      :error-code="hotspots.errorCode.value"
      :empty="!hotspots.loading.value && items.length === 0"
      empty-text="当前窗口内没有可排序的领域。这可能表示窗口内没有带领域标注的公开论文，而不是没有论文。"
    >
      <div class="panel">
        <div class="panel-head">
          <h2>活跃领域排行</h2>
          <div class="btn-row">
            <button
              type="button"
              class="cn-btn-tonal small"
              :disabled="aiSummaryLoading || items.length === 0"
              @click="generateAiSummary"
            >
              <CnIcon name="spark" :size="15" />
              {{ aiSummaryLoading ? '生成摘要中…' : '生成 AI 趋势摘要' }}
            </button>
          </div>
        </div>
        <div v-if="aiSummaryError" class="panel-body cn-hotspot-ai">
          <div class="notice warn tiny">{{ aiSummaryError }}</div>
        </div>
        <div v-if="aiSummary" class="panel-body cn-hotspot-ai">
          <div class="cn-ai-advisory">
            <div class="cn-ai-advisory-head">
              <span class="cn-badge cn-badge--warn">AI 摘要 · 仅供参考</span>
              <span class="tiny mono dim">{{ aiSummary.provider }} · {{ aiSummary.model }}</span>
            </div>
            <p class="small cn-hotspot-note">{{ aiSummary.summary }}</p>
            <ul v-if="aiSummary.highlights.length" class="small cn-hotspot-highlights">
              <li v-for="(hl, idx) in aiSummary.highlights" :key="idx">{{ hl }}</li>
            </ul>
            <div v-if="aiSummary.citedKeywords.length" class="tiny dim">
              引用领域词：{{ aiSummary.citedKeywords.join('、') }}
            </div>
            <div class="tiny dim cn-hotspot-note">{{ aiSummary.disclaimer }}</div>
          </div>
        </div>
        <div class="panel-body">
          <div class="scroll-x">
            <table class="cn-data-table">
              <thead>
                <tr>
                  <th class="num">#</th>
                  <th>领域</th>
                  <th class="num">论文数</th>
                  <th class="num">占样本</th>
                  <th class="num">来源标注</th>
                  <th class="num">系统推断</th>
                  <th>年份跨度</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(item, index) in items" :key="item.topicId">
                  <td class="num">{{ index + 1 }}</td>
                  <td>
                    <RouterLink :to="`/topics/${item.topicId}`">
                      {{ item.canonicalNameKnown === false ? '（名称未提供）' : item.canonicalName }}
                    </RouterLink>
                    <div class="tiny faint mono">{{ item.topicId }}</div>
                  </td>
                  <td class="num">{{ item.achievements.toLocaleString() }}</td>
                  <td class="num">{{ share(item) }}</td>
                  <td class="num">{{ item.sourceProvided.toLocaleString() }}</td>
                  <td class="num">{{ item.systemInferred.toLocaleString() }}</td>
                  <td class="tiny">{{ span(item) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p class="tiny dim cn-hotspot-note">
            占比以窗口内全部公开论文为分母。论文可属于多个领域，因此占比合计可能超过 100%。
          </p>
        </div>
      </div>

      <div class="panel">
        <div class="panel-head"><h2>口径说明</h2></div>
        <div class="panel-body">
          <dl class="dl">
            <template v-for="[key, value] in rules" :key="key">
              <dt class="mono tiny">{{ key }}</dt>
              <dd class="small">{{ value }}</dd>
            </template>
          </dl>
          <p class="tiny dim cn-hotspot-note">
            规则版本 {{ String(hotspots.data.value?.ruleVersion ?? '') }} ·
            数据版本 {{ String(hotspots.data.value?.publishedRevision ?? '') }} ·
            生成于 {{ String(hotspots.data.value?.generatedAt ?? '') }}
          </p>
        </div>
      </div>
    </AsyncBlock>
  </div>
</template>

<style scoped>
.cn-hotspot-filters {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 12px;
}

.cn-hotspot-filters .field {
  flex: 0 1 150px;
  margin-bottom: 0;
}

.cn-hotspot-note {
  margin: 10px 0 0;
}

.cn-hotspot-ai {
  padding-bottom: 0;
}

.cn-hotspot-highlights {
  margin: 8px 0;
  padding-left: 18px;
}
</style>
