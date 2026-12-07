<script setup lang="ts">
/**
 * 成果详情页（公开）。
 *
 * 关键展示约定：**缺失的字段不显示为 0 或空字符串，而是明说「来源未提供」**。
 * 「引用 0」与「来源没说引用」在网上是完全不同的两句话，前者是结论，后者是未知。
 * 同理年份缺失单独写「年份未知」，不补一个默认年份。
 *
 * 字段名以 core 的 PublicCatalogQueryService 实际返回为准（`contributors` 而不是
 * `contributions`，姓名在 `displayName` 而不是 `scholarName`）。这类不一致不会抛错，
 * 只会让页面把「有 3 条合格参与关系」显示成「暂无合格参与关系记录」——把有说成没有，
 * 比报错更难发现，因此这里逐字对齐并在下面每次用到时都写了来源字段。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import {
  publicApi,
  queryApi,
  type KuzuCitationGraph,
  type KuzuWorkDetail,
  type RelatedAchievementsView,
} from '@/api'
import type { CitationNetworkView, PublicAchievementDetail } from '@/api/types'
import { describeError, useAsync } from '@/composables/useAsync'
import { downloadHref, warningTone } from '@/composables/citationView'
import { useCitation } from '@/composables/useCitation'
import { useScopeStore } from '@/stores/scope'
import AsyncBlock from '@/components/AsyncBlock.vue'
import AuthorList, { type AuthorItem } from '@/components/AuthorList.vue'
import CnIcon from '@/components/CnIcon.vue'
import CitationCopyModal from '@/components/CitationCopyModal.vue'
import CitationNetworkPanel from '@/components/CitationNetworkPanel.vue'
import NatureBadge from '@/components/NatureBadge.vue'

const route = useRoute()
const router = useRouter()
const scope = useScopeStore()
const id = computed(() => String(route.params.id ?? ''))

const isIndexedRoute = computed(
  () =>
    route.query.source === 'indexed' ||
    /^(OPENALEX|DBLP|ARXIV|S2):/i.test(id.value),
)

// ---------------------------------------------------------------------------
// 统一展示页：500 万 Kùzu 索引论文模式（全宽独立展示页，无侧边栏）
// ---------------------------------------------------------------------------
const indexedMode = ref(false)
const indexedLoading = ref(false)
const indexedError = ref('')
const indexedErrorCode = ref('')
const indexedWork = ref<KuzuWorkDetail | null>(null)
const indexedCitations = ref<KuzuCitationGraph | null>(null)
const indexedElapsedMs = ref<number | null>(null)
const citDirection = ref<'BOTH' | 'OUTGOING' | 'INCOMING'>('BOTH')
const citHops = ref(2)
const citTopK = ref(10)
const citeModalOpen = ref(false)
const idCopied = ref(false)

function deriveSourceLink(workId: string, name?: string | null, url?: string | null) {
  if (url) return { name: name || '来源原文', url }
  const sep = workId.indexOf(':')
  if (sep <= 0) return null
  const prefix = workId.slice(0, sep).toUpperCase()
  const suffix = workId.slice(sep + 1).trim()
  if (!suffix) return null
  if (prefix === 'OPENALEX') return { name: 'OpenAlex', url: `https://openalex.org/${suffix}` }
  if (prefix === 'DOI') return { name: 'DOI', url: `https://doi.org/${suffix}` }
  if (prefix === 'ARXIV') return { name: 'arXiv', url: `https://arxiv.org/abs/${suffix}` }
  if (prefix === 'DBLP') return { name: 'DBLP', url: `https://dblp.org/rec/${suffix}` }
  return null
}

function scholarFallbackUrl(title: string): string {
  return `https://scholar.google.com/scholar?q=${encodeURIComponent(`"${title}"`)}`
}

async function loadIndexedPaper() {
  indexedMode.value = true
  indexedLoading.value = true
  indexedError.value = ''
  indexedErrorCode.value = ''
  const t0 = performance.now()
  try {
    const [workRes, citRes] = await Promise.allSettled([
      queryApi.indexedWork(id.value, scope.nature),
      queryApi.indexedCitations(id.value, {
        direction: citDirection.value,
        hops: citHops.value,
        topK: citTopK.value,
        dataNature: scope.nature,
      }),
    ])
    if (workRes.status === 'fulfilled') {
      indexedWork.value = workRes.value
    } else {
      indexedWork.value = null
      const desc = describeError(workRes.reason)
      indexedError.value = desc.message
      indexedErrorCode.value = desc.code
    }
    indexedCitations.value = citRes.status === 'fulfilled' ? citRes.value : null
    indexedElapsedMs.value = Math.round(performance.now() - t0)
  } finally {
    indexedLoading.value = false
  }
}

async function reloadIndexedCitations() {
  if (!indexedWork.value) return
  try {
    indexedCitations.value = await queryApi.indexedCitations(indexedWork.value.id, {
      direction: citDirection.value,
      hops: citHops.value,
      topK: citTopK.value,
      dataNature: scope.nature,
    })
  } catch {
    indexedCitations.value = null
  }
}

const indexedSource = computed(() =>
  indexedWork.value
    ? deriveSourceLink(indexedWork.value.id, indexedWork.value.sourceName, indexedWork.value.sourceUrl)
    : null,
)

const indexedAuthorItems = computed<AuthorItem[]>(() =>
  (indexedWork.value?.authors ?? []).map((aid) => ({
    id: aid,
    label: aid,
    to: `/indexed?tab=path&from=${encodeURIComponent(aid)}`,
  })),
)

const indexedRootCitNode = computed(
  () => indexedCitations.value?.nodes.find((n) => n.id === indexedCitations.value?.rootId) ?? null,
)

const indexedNeighborCitNodes = computed(() =>
  (indexedCitations.value?.nodes ?? []).filter((n) => n.id !== indexedCitations.value?.rootId),
)

const indexedYear = computed(
  () => indexedWork.value?.publicationYear ?? indexedRootCitNode.value?.publicationYear ?? null,
)

const indexedCitedCount = computed(
  () => indexedWork.value?.inSiteCitedCount ?? indexedRootCitNode.value?.inSiteCitedCount ?? null,
)

async function copyPaperId(value: string) {
  try {
    await navigator.clipboard.writeText(value)
    idCopied.value = true
    window.setTimeout(() => {
      idCopied.value = false
    }, 1800)
  } catch {
    idCopied.value = false
  }
}

function goBack() {
  if (window.history.length > 1) {
    router.back()
  } else {
    router.push(indexedMode.value ? '/indexed' : '/search')
  }
}

const detail = useAsync<PublicAchievementDetail & Record<string, unknown>>(() =>
  publicApi.achievement(id.value),
)
const fullTextHref = computed(() => {
  const item = detail.data.value
  return item?.fullTextAvailable ? publicApi.fullTextHref(item.id) : null
})

/**
 * 相关成果：与详情并行取，失败只影响这一块。
 *
 * 不放进详情响应里：推荐要联结四张表，比详情查询重一个量级；详情首屏不该为了一块
 * 「你可能也感兴趣」多等一两百毫秒。
 */
const related = useAsync<RelatedAchievementsView>(() => publicApi.relatedAchievements(id.value, 8))

/**
 * 引用网络单独一次请求。
 *
 * 不塞进详情接口：详情首屏不该为一张关系图多背几百条引用条目；而且引用网络带一整套口径说明，
 * 混进详情视图会让「哪些字段是事实、哪些是覆盖率提示」分不清。
 *
 * 这一块的失败不影响页面其它内容：引用网络读不到时只是这一块不显示，不发错误横幅。
 */
const network = useAsync<CitationNetworkView>(() => publicApi.citationNetwork(id.value))

interface PaperView {
  doi?: string | null
  venue?: string | null
  publishedDate?: string | null
  preprintStatus?: string | null
  citationCount?: number | null
  citationSource?: string | null
  abstractText?: string | null
  citationNote?: string
}

/** 参与关系。字段名对齐 PublicCatalogQueryService.contributorViews。 */
interface ContributorView {
  scholarId: string
  displayName?: string | null
  organizationName?: string | null
  role?: string | null
  authorOrder?: number | null
  relationState?: string | null
  qualified?: boolean
  relationNote?: string | null
}

/**
 * 学术诚信声明。
 *
 * 与参与关系同理：字段缺失不能当成「没有声明」。服务端把「无声明」表达成一个明确的
 * status=NONE + label，而不是省略字段，所以这里只要读，不需要猜。
 */
interface IntegrityNoticeView {
  id: string
  type: string
  typeLabel: string
  description?: string
  status: string
  active: boolean
  declaredBy: string
  reason: string
  sourceUrl?: string | null
  announcedOn?: string | null
  recordedAt?: string | null
  revokedAt?: string | null
  revokeReason?: string | null
}

interface IntegritySummaryView {
  status: string
  label: string
  description: string
  activeTypes: string[]
  activeCount: number
  historyCount: number
  noticed: boolean
}

const integrity = computed<IntegritySummaryView | null>(() => {
  const raw = detail.data.value?.integrity
  if (!raw || typeof raw !== 'object') return null
  return raw as unknown as IntegritySummaryView
})

const integrityNotices = computed<IntegrityNoticeView[]>(
  () => (detail.data.value?.integrityNotices as IntegrityNoticeView[] | undefined) ?? [],
)

/**
 * 提示条的样式由状态决定，而不是由「有没有声明」决定。
 * 撤稿是事实性的否定结论，用危险色；关注与更正是提醒；只有历史声明时用中性提示。
 */
const integrityTone = computed(() => {
  const view = integrity.value
  if (!view) return 'info'
  if (view.activeCount === 0) return 'info'
  return view.status === 'RETRACTION' ? 'danger' : 'warn'
})

const paper = computed<PaperView | null>(() => {
  const raw = detail.data.value?.paper
  if (!raw || typeof raw !== 'object') return null
  return raw as unknown as PaperView
})

/**
 * 专利 / 项目 / 获奖的专属字段。
 *
 * 三类成果的扩展表由后端按类型装配（PublicCatalogQueryService.detailViewOf），页面此前只渲染了
 * paper 一块——于是打开任何一条专利、项目或获奖详情，除了标题与年份之外什么都没有。四类成果是
 * FR16 的硬性验收点，字段看不见等于没有实现。
 *
 * 字段名逐个对齐后端：专利 applicationNo/publicationNo/ipcCodes/applicantNames/filingDate/
 * publicationDate；项目 projectNo/leaderName/fundingAgency/projectCategory；获奖 awardName/
 * awardYear/awardLevel/grantingBody。
 */
interface PatentView {
  applicationNo?: string | null
  publicationNo?: string | null
  ipcCodes?: string[] | null
  applicantNames?: string[] | null
  filingDate?: string | null
  publicationDate?: string | null
}

interface ProjectView {
  projectNo?: string | null
  leaderName?: string | null
  fundingAgency?: string | null
  projectCategory?: string | null
  fundingNote?: string | null
}

interface AwardView {
  awardName?: string | null
  awardYear?: number | null
  awardLevel?: string | null
  grantingBody?: string | null
}

function blockOf<T>(key: string): T | null {
  const raw = detail.data.value?.[key]
  if (!raw || typeof raw !== 'object') return null
  return raw as T
}

const patent = computed(() => blockOf<PatentView>('patent'))
const project = computed(() => blockOf<ProjectView>('project'))
const award = computed(() => blockOf<AwardView>('award'))

/**
 * 来源清单（FR02）。
 *
 * externalUrl 可能为空——来源没给原站地址时不拼一个看起来能点的链接，直接写「来源未提供可跳转地址」。
 * 外链一律 target=_blank + rel=noopener：这是跳原站，不是站内导航，且不能把本页交给对方窗口。
 */
interface SourceRefView {
  sourceCode?: string | null
  displayName?: string | null
  sourceRecordId?: string | null
  externalUrl?: string | null
  licenseScope?: string | null
  dataNature?: string | null
  sourceUpdatedAt?: string | null
  receivedAt?: string | null
}

const sources = computed<SourceRefView[]>(
  () => (detail.data.value?.sources as SourceRefView[] | undefined) ?? [],
)

/** 时间只显示到分钟：来源侧时间用于「新旧判断」，秒级精度对读者没有意义且更易被误读为精确时刻。 */
function shortTime(value: string | null | undefined): string {
  if (!value) return '来源未提供'
  return value.replace('T', ' ').slice(0, 16)
}

function listOrUnknown(values: string[] | null | undefined): string {
  return values && values.length ? values.join('、') : '来源未提供'
}

/**
 * 标题下方那行「出处」。
 *
 * 四类成果的「出处」不是同一个概念：论文看载体、专利看申请人、项目看资助机构、获奖看颁奖机构。
 * 统一写「来源未提供发表载体」会让一条获奖记录看起来像是缺了论文字段。
 */
const subtitleText = computed(() => {
  const type = String(detail.data.value?.type ?? '')
  if (type === 'PATENT') return patent.value?.applicantNames?.join('、') || '申请人未提供'
  if (type === 'PROJECT') return project.value?.fundingAgency || '资助机构未提供'
  if (type === 'AWARD') return award.value?.grantingBody || '颁奖机构未提供'
  return paper.value?.venue || '来源未提供发表载体'
})

const redirectedFrom = computed(() => detail.data.value?.redirectedFrom as string | undefined)

/**
 * 是否存在系统推断出来的领域。
 *
 * 口径说明只在真的出现推断标注时才显示：一条成果的领域全部来自来源时贴上这段解释，
 * 等于暗示这份数据可能被猜过，反而削弱了来源本身的权威性。
 */
const hasInferredTopic = computed(() =>
  (detail.data.value?.topics ?? []).some((topic) => topic.assignmentKind === 'INFERRED'),
)

const qualifiedAuthorItems = computed<AuthorItem[]>(() =>
  qualifiedContributors.value.map((row) => ({
    id: row.scholarId,
    label: row.displayName || `（身份未确认 ${row.scholarId}）`,
    secondary: row.organizationName ?? undefined,
    to: `/scholars/${row.scholarId}`,
  })),
)

const contributorsExpanded = ref(false)
const visibleContributors = computed(() =>
  contributorsExpanded.value ? contributors.value : contributors.value.slice(0, 15),
)

/** 关系状态是不是「可作为确定合作展示」。判据与后端 qualifiedForGraph 一致。 */
function isQualified(row: ContributorView): boolean {
  return row.qualified === true || row.relationState === 'AUTO' || row.relationState === 'SELF_CONFIRMED'
}

const contributors = computed<ContributorView[]>(() =>
  [...((detail.data.value?.contributors as ContributorView[] | undefined) ?? [])].sort(
    (a, b) => (a.authorOrder ?? 0) - (b.authorOrder ?? 0),
  ),
)

const qualifiedContributors = computed(() => contributors.value.filter(isQualified))

/**
 * 待核验 / 有争议 / 已排除的参与关系。
 *
 * 它们**不进作者行**：署名行是对「谁是作者」的断言，把一条证据不足的关系排进去，
 * 就等于把它说成了确定合作（业务红线）。但也不隐藏——藏起来会让读者以为这个人
 * 与该项成果无关，而事实是「有关系、但尚未确认」。因此单独计数并注明。
 */
const unqualifiedContributors = computed(() => contributors.value.filter((row) => !isQualified(row)))

/** 角色的中文说明。只给代号，读者读不出 AUTHOR 与其它角色的区别。 */
const ROLE_LABELS: Record<string, string> = {
  AUTHOR: '作者',
  CO_AUTHOR: '合作者',
  CORRESPONDING: '通讯作者',
  FIRST_AUTHOR: '第一作者',
  ADVISOR: '导师',
  INVENTOR: '发明人',
  LEADER: '负责人',
  PARTICIPANT: '参与人',
}

function roleLabel(role: string | null | undefined): string {
  if (!role) return '角色未标注'
  return ROLE_LABELS[role] ? `${ROLE_LABELS[role]}` : role
}

const RELATION_LABELS: Record<string, string> = {
  AUTO: '自动建立',
  SELF_CONFIRMED: '本人确认',
  PENDING_VERIFY: '待核验',
  DISPUTED: '存在争议',
  EXCLUDED: '已排除',
}

function relationLabel(state: string | null | undefined): string {
  if (!state) return '关系状态未知'
  return RELATION_LABELS[state] ?? state
}

const typeLabel = computed(() => {
  const label = detail.data.value?.typeLabel
  return typeof label === 'string' && label ? label : String(detail.data.value?.type ?? '')
})

/* ------------------------------- 引用导出 ------------------------------- */

/**
 * 引用文本与告警都来自服务端。
 *
 * 这里曾经有一份前端渲染实现，被判为「够用」很久。真正的问题在它看不到的事实上：被治理排除的
 * 参与关系、缺失的刊名、当前生效的撤稿声明——前端手里的字段表达不了这些，于是它给所有成果都
 * 印出一段「看起来一样完整」的引用。服务端能看见这些，所以由它决定文本与告警。
 */
const citation = useCitation(id)

/* ------------------------------- 公众纠错 ------------------------------- */

/**
 * 数据纠错入口。
 *
 * 三条设计约束，都与「不能让一条匿名请求改写数据」这条红线有关：
 *
 *  1. 提交只登记待办，不改任何字段——所以文案里必须说清「核实后由治理人员处理」，不能暗示
 *     提交即修复；
 *  2. 字段下拉由服务端给（`/public/correction-fields`），标签只在服务端定义一处；
 *  3. 说明有下限与上限，前端先挡一次是为了让用户当场看到「太短了」，而不是提交后收 400。
 */
const correctionFields = ref<{ code: string; label: string }[]>([])
const correctionForm = ref({ field: 'TITLE', message: '', contact: '' })
const correctionBusy = ref(false)
const correctionError = ref('')
const correctionDone = ref<{ reportCount: number; merged: boolean; fieldLabel: string } | null>(null)

/** 说明长度下限，与服务端 PublicCorrectionService.MESSAGE_MIN 一致。 */
const CORRECTION_MIN = 10
const CORRECTION_MAX = 1000

const correctionTooShort = computed(
  () => correctionForm.value.message.trim().length > 0 && correctionForm.value.message.trim().length < CORRECTION_MIN,
)

async function loadCorrectionFields() {
  try {
    const fields = await publicApi.correctionFields()
    if (fields.length) {
      correctionFields.value = fields
      if (!fields.some((row) => row.code === correctionForm.value.field)) {
        correctionForm.value.field = fields[0]!.code
      }
    }
  } catch (cause) {
    // 字段清单取不到时不能把入口关掉：那份清单只决定下拉的粒度，纠错本身仍然可提交。
    // 但也不能假装拿到了完整清单，因此退回一个明确的「其它」，让用户照样能描述问题。
    correctionFields.value = [{ code: 'OTHER', label: '其它' }]
    correctionForm.value.field = 'OTHER'
    correctionError.value = `字段清单读取失败（${describeError(cause).message}），已退回「其它」；问题描述仍可正常提交。`
  }
}

async function submitCorrection() {
  if (correctionBusy.value) return
  const message = correctionForm.value.message.trim()
  if (message.length < CORRECTION_MIN) {
    correctionError.value = `请把问题说清楚，至少 ${CORRECTION_MIN} 个字。`
    return
  }
  correctionBusy.value = true
  correctionError.value = ''
  try {
    const result = await publicApi.reportCorrection(id.value, {
      field: correctionForm.value.field,
      message,
      contact: correctionForm.value.contact.trim() || undefined,
    })
    correctionDone.value = {
      reportCount: result.reportCount,
      merged: result.merged,
      fieldLabel: result.fieldLabel,
    }
    correctionForm.value.message = ''
    correctionForm.value.contact = ''
  } catch (cause) {
    correctionError.value = describeError(cause).message
  } finally {
    correctionBusy.value = false
  }
}

const primaryExternalSource = computed(
  () => sources.value.find((s) => s.externalUrl && s.externalUrl.startsWith('http')) ?? null,
)

const doiUrl = computed(() => {
  const raw = paper.value?.doi?.trim()
  if (!raw) return null
  return raw.startsWith('http') ? raw : `https://doi.org/${raw}`
})

async function loadPage() {
  if (isIndexedRoute.value) {
    await loadIndexedPaper()
    return
  }
  indexedMode.value = false
  await detail.run()
  // 若 Core PG 返回 404，尝试作为 500 万 Kùzu 索引论文兜底加载
  if (!detail.data.value && detail.errorCode.value === 'NOT_FOUND') {
    await loadIndexedPaper()
    return
  }
  void network.run()
  void related.run()
  void citation.load()
  void loadCorrectionFields()
}

onMounted(() => {
  void loadPage()
})

watch(
  () => scope.nature,
  () => {
    if (indexedMode.value) void loadIndexedPaper()
  },
)
</script>

<template>
  <div>
    <!-- 顶部统一返回面包屑 -->
    <div class="cn-breadcrumb">
      <button type="button" class="cn-btn-tonal small" @click="goBack"><CnIcon name="chevron-left" :size="15" />返回上一页</button>
      <span class="faint">/</span>
      <RouterLink :to="indexedMode ? '/indexed' : '/search'" class="small">
        {{ indexedMode ? '论文索引' : '成果检索' }}
      </RouterLink>
      <span class="faint">/</span>
      <span class="tiny mono dim">{{ id }}</span>
    </div>

    <!-- 分支 A：500 万 Kùzu 论文统一全宽展示页 -->
    <template v-if="indexedMode">
      <AsyncBlock
        :loading="indexedLoading"
        :error="indexedError"
        :error-code="indexedErrorCode"
        :empty="!indexedLoading && !indexedError && !indexedWork"
        empty-text="当前索引中没有找到这篇论文，请核对成果 ID 或数据口径。"
      >
        <template v-if="indexedWork">
          <h1 class="cn-detail-title" data-testid="unified-paper-title">
            {{ indexedWork.title }}
          </h1>

          <div v-if="indexedAuthorItems.length" style="margin-bottom: 10px">
            <AuthorList
              :authors="indexedAuthorItems"
              :total-count="indexedWork.authorCount"
              :truncated="indexedWork.authorsTruncated"
              :default-visible="12"
            />
          </div>
          <div v-else class="small faint" style="margin-bottom: 10px">
            来源未提供规范作者列表。
          </div>

          <div class="result-meta cn-paper-meta">
            <NatureBadge :nature="indexedWork.dataNature as 'REAL' | 'SIMULATED' | 'MIXED' | 'ALL'" />
            <span class="cn-badge">{{ indexedWork.type }}</span>
            <span v-if="indexedYear" class="cn-badge mono">{{ indexedYear }} 年</span>
            <span v-if="indexedCitedCount !== null" class="cn-badge cn-badge--accent mono">
              站内被引 {{ indexedCitedCount }}
            </span>
            <span
              v-if="indexedWork.inSiteReferenceCount !== null && indexedWork.inSiteReferenceCount !== undefined"
              class="cn-badge mono"
            >
              站内参考 {{ indexedWork.inSiteReferenceCount }}
            </span>
            <span class="tiny faint mono">
              标识 {{ indexedWork.id }} · 修订 r{{ indexedWork.publishedRevision }}
              <template v-if="indexedElapsedMs !== null"> · {{ indexedElapsedMs }} ms</template>
            </span>
          </div>

          <!-- 原文与引用直达操作条 -->
          <div class="cn-paper-action-bar" data-testid="paper-links-bar">
            <a
              v-if="indexedWork.fullTextUrl"
              class="cn-btn-primary"
              :href="indexedWork.fullTextUrl"
              target="_blank"
              rel="noopener noreferrer"
            >
              阅读开放全文 <CnIcon name="external" :size="14" />
            </a>
            <a
              v-if="indexedSource"
              :class="indexedWork.fullTextUrl ? 'cn-btn-outline' : 'cn-btn-primary'"
              :href="indexedSource.url"
              target="_blank"
              rel="noopener noreferrer"
              data-testid="source-paper-link"
            >
              访问 {{ indexedSource.name }} 原文页 <CnIcon name="external" :size="14" />
            </a>
            <a
              class="cn-btn-tonal"
              :href="scholarFallbackUrl(indexedWork.title)"
              target="_blank"
              rel="noopener noreferrer"
            >
              Google Scholar 查找原文 <CnIcon name="external" :size="14" />
            </a>
            <button
              type="button"
              class="cn-btn-outline"
              data-testid="open-citation-modal-btn"
              @click="citeModalOpen = true"
            >
              <CnIcon name="quote" :size="15" /> 导出引用
            </button>
            <button type="button" class="cn-btn-tonal" @click="copyPaperId(indexedWork.id)">
              <CnIcon v-if="idCopied" name="check" :size="14" />{{ idCopied ? "已复制 ID" : "复制 ID" }}
            </button>
          </div>

          <!-- 摘要全宽面板 -->
          <div class="cn-panel">
            <div class="panel-head">
              <h2>摘要</h2>
              <span class="tiny faint">论文索引元数据</span>
            </div>
            <div class="panel-body">
              <p v-if="indexedWork.abstractText" class="cn-abstract-text" data-testid="paper-abstract">
                {{ indexedWork.abstractText }}
              </p>
              <p v-else class="small faint" style="margin: 0">
                该记录在开放元数据集中未提供摘要正文；可点击上方
                <a
                  v-if="indexedSource"
                  :href="indexedSource.url"
                  target="_blank"
                  rel="noopener noreferrer"
                >
                  {{ indexedSource.name }} 原文页 <CnIcon name="external" :size="14" />
                </a>
                查看出版商摘要与全文下载入口。
              </p>
            </div>
          </div>

          <!-- 成果来源与主题机构双栏信息 -->
          <div class="grid cols-2">
            <div class="cn-panel">
              <div class="panel-head"><h2>原文链接与元数据</h2></div>
              <div class="panel-body">
                <dl class="dl">
                  <dt>成果标识</dt>
                  <dd class="mono">{{ indexedWork.id }}</dd>
                  <dt>开放全文</dt>
                  <dd>
                    <a
                      v-if="indexedWork.fullTextUrl"
                      :href="indexedWork.fullTextUrl"
                      target="_blank"
                      rel="noopener noreferrer"
                      class="mono"
                    >
                      {{ indexedWork.fullTextUrl }} <CnIcon name="external" :size="14" />
                    </a>
                    <span v-else class="faint">
                      来源未提供带开放许可的直链 PDF（请通过权威来源页查看出版商原文）
                    </span>
                  </dd>
                  <dt>权威来源页</dt>
                  <dd>
                    <a
                      v-if="indexedSource"
                      :href="indexedSource.url"
                      target="_blank"
                      rel="noopener noreferrer"
                      class="mono"
                    >
                      {{ indexedSource.url }} <CnIcon name="external" :size="14" />
                    </a>
                    <span v-else class="faint">未提供外部来源链接</span>
                  </dd>
                  <dt>发表年份</dt>
                  <dd>{{ indexedYear ? `${indexedYear} 年` : '来源未提供' }}</dd>
                  <dt>站内引用</dt>
                  <dd class="mono">
                    被引 {{ indexedCitedCount ?? 0 }} · 参考 {{ indexedWork.inSiteReferenceCount ?? 0 }}
                  </dd>
                  <dt>署名学者</dt>
                  <dd>
                    {{ indexedWork.authorCount ?? indexedAuthorItems.length }} 位（点击上方学者 ID 可直接查询 500 万最短合作路径）
                  </dd>
                </dl>
              </div>
            </div>

            <div class="cn-panel">
              <div class="panel-head">
                <h2>主题与关联机构</h2>
                <span class="tiny faint">点击标签返回 500 万库按该条件筛选</span>
              </div>
              <div class="panel-body">
                <div style="margin-bottom: 12px">
                  <div class="tiny dim" style="font-weight: 600; margin-bottom: 6px">研究主题</div>
                  <div v-if="indexedWork.topics?.length" class="cn-tag-group">
                    <RouterLink
                      v-for="t in indexedWork.topics"
                      :key="'t:' + t"
                      class="cn-pill"
                      :to="{ path: '/indexed', query: { q: t, topic: t } }"
                    >
                      {{ t }}
                    </RouterLink>
                  </div>
                  <div v-else class="tiny faint">来源未提供主题标签</div>
                </div>

                <div>
                  <div class="tiny dim" style="font-weight: 600; margin-bottom: 6px">关联机构</div>
                  <div v-if="indexedWork.organizations?.length" class="cn-tag-group">
                    <RouterLink
                      v-for="org in indexedWork.organizations"
                      :key="'o:' + org"
                      class="cn-pill subtle"
                      :to="{ path: '/indexed', query: { q: indexedWork.title.split(' ').slice(0, 3).join(' '), organization: org } }"
                    >
                      {{ org }}
                    </RouterLink>
                  </div>
                  <div v-else class="tiny faint">来源未提供机构信息</div>
                </div>
              </div>
            </div>
          </div>

          <!-- 全宽交互式多跳引文网络 -->
          <div class="cn-panel">
            <div class="panel-head">
              <h2>多跳引文网络（Top-K）</h2>
              <div class="cn-cit-controls">
                <select v-model="citDirection" aria-label="引用方向" @change="reloadIndexedCitations">
                  <option value="BOTH">双向引用（BOTH）</option>
                  <option value="INCOMING">施引论文（INCOMING）</option>
                  <option value="OUTGOING">参考文献（OUTGOING）</option>
                </select>
                <select v-model.number="citHops" aria-label="跳数" @change="reloadIndexedCitations">
                  <option :value="1">1 跳</option>
                  <option :value="2">2 跳</option>
                  <option :value="3">3 跳</option>
                </select>
                <select v-model.number="citTopK" aria-label="每跳上限" @change="reloadIndexedCitations">
                  <option :value="5">每跳 Top 5</option>
                  <option :value="10">每跳 Top 10</option>
                  <option :value="20">每跳 Top 20</option>
                </select>
              </div>
            </div>
            <div class="panel-body">
              <template v-if="indexedCitations">
                <div class="tiny dim" style="margin-bottom: 10px">
                  展开 <strong>{{ indexedCitations.nodes.length }}</strong> 篇论文、
                  <strong>{{ indexedCitations.edges.length }}</strong> 条站内有向引用边
                  <span v-if="indexedCitations.truncated">（按每跳 Top-{{ indexedCitations.topK }} 截断防止超级节点爆炸）</span>
                </div>

                <div v-if="indexedNeighborCitNodes.length === 0" class="empty">
                  该论文在当前 500 万闭环子集内暂无站内多跳引文邻居。可查看高引示例
                  <RouterLink :to="{ name: 'achievement', params: { id: 'OPENALEX:W2013873031' }, query: { source: 'indexed' } }">
                    OPENALEX:W2013873031
                  </RouterLink>
                  。
                </div>

                <div v-else class="scroll-x">
                  <table class="data">
                    <thead>
                      <tr>
                        <th>跳数</th>
                        <th>关联论文标题</th>
                        <th class="num">年份</th>
                        <th class="num">站内被引</th>
                        <th>原文链接</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr v-for="node in indexedNeighborCitNodes" :key="node.id">
                        <td class="mono nowrap">Hop {{ node.hop }}</td>
                        <td>
                          <RouterLink
                            :to="{ name: 'achievement', params: { id: node.id }, query: { source: 'indexed' } }"
                            class="cn-paper-title-link small"
                          >
                            {{ node.title }}
                          </RouterLink>
                          <div class="tiny mono faint">{{ node.id }}</div>
                        </td>
                        <td class="num mono">{{ node.publicationYear ?? '—' }}</td>
                        <td class="num mono">{{ node.inSiteCitedCount }}</td>
                        <td class="nowrap">
                          <a
                            v-if="deriveSourceLink(node.id)"
                            :href="deriveSourceLink(node.id)!.url"
                            target="_blank"
                            rel="noopener noreferrer"
                            class="tiny"
                          >
                            {{ deriveSourceLink(node.id)!.name }} <CnIcon name="external" :size="14" />
                          </a>
                          <span v-else class="tiny faint">—</span>
                        </td>
                      </tr>
                    </tbody>
                  </table>
                </div>
              </template>
              <div v-else class="tiny faint">引文网络暂未返回，可调整参数重试。</div>
            </div>
          </div>

          <CitationCopyModal
            :open="citeModalOpen"
            :paper="{
              id: indexedWork.id,
              title: indexedWork.title,
              authors: indexedWork.authors,
              publicationYear: indexedYear,
              fullTextUrl: indexedWork.fullTextUrl || indexedSource?.url || null,
            }"
            @close="citeModalOpen = false"
          />
        </template>
      </AsyncBlock>
    </template>

    <!-- 分支 B：Core PG 四类权威成果统一展示页 -->
    <AsyncBlock
      v-else
      :loading="detail.loading.value"
      :error="detail.error.value"
      :error-code="detail.errorCode.value"
      :empty="detail.data.value === null && !detail.loading.value && !detail.error.value"
      empty-text="该成果不存在，或当前不具备公开资格。"
    >
      <template v-if="detail.data.value">
        <div v-if="redirectedFrom" class="notice info">
          该成果已被合并到另一个实体（原标识 <span class="mono">{{ redirectedFrom }}</span>），
          本页展示的是合并后的权威记录。旧链接不会指向错误对象，但两者不是两条记录。
        </div>

        <!-- 诚信声明放在标题之上：读者在读题名之前就应该知道这条成果是否仍然成立。
             放在页面底部等于让「已撤稿」变成需要滚动才发现的附注。 -->
        <div
          v-if="integrity && (integrity.activeCount > 0 || integrity.historyCount > 0)"
          class="notice cn-integrity-card"
          :class="integrityTone"
        >
          <div class="cn-integrity-heading">
            <CnIcon name="alert" />
            <strong>{{ integrity.label }}</strong>
            <span class="tiny">{{ integrity.description }}</span>
          </div>
          <div
            v-for="notice in integrityNotices.filter((n) => n.active)"
            :key="notice.id"
            style="margin-top: 8px"
          >
            <div class="small">
              {{ notice.typeLabel }} · {{ notice.declaredBy }}
              <template v-if="notice.announcedOn"> · 声明日期 {{ notice.announcedOn }}</template>
            </div>
            <div class="small" style="margin-top: 2px">{{ notice.reason }}</div>
            <div v-if="notice.sourceUrl" class="tiny" style="margin-top: 2px">
              <a :href="notice.sourceUrl" target="_blank" rel="noopener noreferrer">查看原始声明</a>
            </div>
          </div>
          <details
            v-if="integrityNotices.some((n) => !n.active)"
            style="margin-top: 8px"
          >
            <summary class="tiny">已撤销的历史声明（{{ integrityNotices.filter((n) => !n.active).length }} 条）</summary>
            <div
              v-for="notice in integrityNotices.filter((n) => !n.active)"
              :key="notice.id"
              class="tiny"
              style="margin-top: 4px"
            >
              {{ notice.typeLabel }} · {{ notice.declaredBy }} ·
              {{ notice.revokedAt }} 撤销：{{ notice.revokeReason }}
            </div>
          </details>
        </div>

        <h1 class="cn-detail-title">
          {{ detail.data.value.title }}
        </h1>

        <div v-if="qualifiedAuthorItems.length" style="margin-bottom: 8px">
          <AuthorList :authors="qualifiedAuthorItems" :default-visible="12" />
        </div>
        <div v-else class="small faint" style="margin-top: 2px">
          署名信息待核验：本成果尚无关系合格的参与记录，因此不列出作者。
        </div>
        <div v-if="unqualifiedContributors.length" class="tiny" style="margin-top: 3px">
          另有 {{ unqualifiedContributors.length }} 条参与关系处于待核验、争议或已排除状态，
          <strong>未计入上面的署名行</strong>（见下方「参与关系」）。
        </div>

        <div class="result-source cn-paper-meta">
          {{ subtitleText }}
          ·
          <template v-if="detail.data.value.publicationYear">
            {{ detail.data.value.publicationYear }} 年
          </template>
          <template v-else>年份未知（来源未提供）</template>
        </div>

        <div class="result-meta cn-paper-meta">
          <NatureBadge :nature="detail.data.value.dataNature" />
          <span class="badge neutral">{{ typeLabel }}</span>
          <span class="badge ok">{{ detail.data.value.effectiveStatus }}</span>
          <span class="badge ok">{{ detail.data.value.visibility }}</span>
          <span class="tiny faint mono">标识 {{ detail.data.value.id }} · 版本 v{{ detail.data.value.version }}</span>
        </div>

        <!-- 统一原文直达操作条 -->
        <div class="cn-paper-action-bar">
          <a
            v-if="fullTextHref"
            class="cn-btn-primary"
            :href="fullTextHref"
            target="_blank"
            rel="noopener noreferrer"
          >
            阅读开放全文 <CnIcon name="external" :size="14" />
          </a>
          <a
            v-if="doiUrl"
            :class="fullTextHref ? 'cn-btn-outline' : 'cn-btn-primary'"
            :href="doiUrl"
            target="_blank"
            rel="noopener noreferrer"
          >
            DOI 原文 <CnIcon name="external" :size="14" />
          </a>
          <a
            v-if="primaryExternalSource?.externalUrl"
            :class="fullTextHref || doiUrl ? 'cn-btn-outline' : 'cn-btn-primary'"
            :href="primaryExternalSource.externalUrl"
            target="_blank"
            rel="noopener noreferrer"
          >
            访问 {{ primaryExternalSource.displayName || primaryExternalSource.sourceCode }} 原文页 <CnIcon name="external" :size="14" />
          </a>
          <a
            class="cn-btn-tonal"
            :href="scholarFallbackUrl(detail.data.value.title)"
            target="_blank"
            rel="noopener noreferrer"
          >
            Google Scholar 查找原文 <CnIcon name="external" :size="14" />
          </a>
          <button type="button" class="cn-btn-outline" @click="citeModalOpen = true">
            <CnIcon name="quote" :size="15" />导出引用
          </button>
        </div>

        <div class="grid cols-2">
          <div class="panel">
            <div class="panel-head"><h2>成果信息</h2></div>
            <div class="panel-body">
              <dl class="dl">
                <dt>标识</dt>
                <dd class="mono">{{ detail.data.value.id }}</dd>
                <template v-if="paper">
                  <template v-if="fullTextHref">
                    <dt>开放全文</dt>
                    <dd><a :href="fullTextHref" target="_blank" rel="noopener noreferrer">前往来源站点</a></dd>
                  </template>
                  <dt>DOI</dt>
                  <dd>
                    <span v-if="paper.doi" class="mono">{{ paper.doi }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>发表载体</dt>
                  <dd>
                    <span v-if="paper.venue">{{ paper.venue }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>发表日期</dt>
                  <dd>
                    <span v-if="paper.publishedDate" class="mono">{{ paper.publishedDate }}</span>
                    <span v-else class="faint">
                      来源未提供完整日期（只有年份时不补 1 月 1 日）
                    </span>
                  </dd>
                  <dt>引用量</dt>
                  <dd>
                    <template v-if="paper.citationCount !== null && paper.citationCount !== undefined">
                      {{ paper.citationCount }}
                      <span class="badge neutral">{{ paper.citationSource ?? '来源未标注' }}</span>
                      <div class="tiny faint">{{ paper.citationNote }}</div>
                    </template>
                    <span v-else class="faint">来源未提供引用量</span>
                  </dd>
                </template>

                <!-- 专利：申请号与公开号分开列。二者不是同一件事，合并成「专利号」会让读者
                     把「已申请」误读成「已授权公开」。 -->
                <template v-if="patent">
                  <dt>申请号</dt>
                  <dd>
                    <span v-if="patent.applicationNo" class="mono">{{ patent.applicationNo }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>公开号</dt>
                  <dd>
                    <span v-if="patent.publicationNo" class="mono">{{ patent.publicationNo }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>申请人</dt>
                  <dd>{{ listOrUnknown(patent.applicantNames) }}</dd>
                  <dt>申请日</dt>
                  <dd>
                    <span v-if="patent.filingDate" class="mono">{{ patent.filingDate }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>公开日</dt>
                  <dd>
                    <span v-if="patent.publicationDate" class="mono">{{ patent.publicationDate }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>IPC 分类</dt>
                  <dd>{{ listOrUnknown(patent.ipcCodes) }}</dd>
                </template>

                <!-- 项目：不显示经费金额（BR-IMP-11 数据最小化，后端也不返回该字段）。 -->
                <template v-if="project">
                  <dt>项目编号</dt>
                  <dd>
                    <span v-if="project.projectNo" class="mono">{{ project.projectNo }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>负责人</dt>
                  <dd>
                    <span v-if="project.leaderName">{{ project.leaderName }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>资助机构</dt>
                  <dd>
                    <span v-if="project.fundingAgency">{{ project.fundingAgency }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>项目类别</dt>
                  <dd>
                    <span v-if="project.projectCategory">{{ project.projectCategory }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>经费</dt>
                  <dd class="faint">{{ project.fundingNote ?? '本平台不展示经费金额' }}</dd>
                </template>

                <template v-if="award">
                  <dt>奖项名称</dt>
                  <dd>
                    <span v-if="award.awardName">{{ award.awardName }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>获奖年度</dt>
                  <dd>
                    <span v-if="award.awardYear">{{ award.awardYear }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>奖项级别</dt>
                  <dd>
                    <span v-if="award.awardLevel">{{ award.awardLevel }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                  <dt>颁奖机构</dt>
                  <dd>
                    <span v-if="award.grantingBody">{{ award.grantingBody }}</span>
                    <span v-else class="faint">来源未提供</span>
                  </dd>
                </template>
              </dl>
            </div>
          </div>

          <div class="panel">
            <div class="panel-head">
              <h2>参与关系</h2>
              <span class="tiny faint">
                共 {{ contributors.length }} 条，其中合格 {{ qualifiedContributors.length }} 条
              </span>
            </div>
            <div class="panel-body">
              <div v-if="contributors.length === 0" class="empty">
                该成果暂无参与关系记录。这不表示没有作者，只表示来源或平台尚未建立可展示的关系。
              </div>
              <div v-else class="scroll-x">
                <table class="data">
                  <thead>
                    <tr>
                      <th class="num">序</th>
                      <th>学者</th>
                      <th style="white-space: nowrap">角色</th>
                      <th style="white-space: nowrap">关系状态</th>
                      <th>成果发生时机构</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="row in visibleContributors" :key="row.scholarId + String(row.authorOrder)">
                      <td class="num">{{ row.authorOrder ?? '—' }}</td>
                      <td>
                        <RouterLink :to="`/scholars/${row.scholarId}`">
                          {{ row.displayName || `（身份未确认）` }}
                        </RouterLink>
                        <div v-if="!row.displayName" class="tiny faint mono">{{ row.scholarId }}</div>
                      </td>
                      <td class="small" :title="row.role ?? ''">{{ roleLabel(row.role) }}</td>
                      <td>
                        <span class="badge" :class="isQualified(row) ? 'ok' : 'warn'">
                          {{ relationLabel(row.relationState) }}
                        </span>
                        <div class="tiny faint" style="margin-top: 2px">{{ row.relationNote }}</div>
                      </td>
                      <td class="small">
                        <template v-if="row.organizationName">{{ row.organizationName }}</template>
                        <span v-else class="faint">未知（不折算为学者现职机构）</span>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <div v-if="contributors.length > 15" style="margin-top: 10px">
                <button
                  type="button"
                  class="cn-btn-tonal small"
                  :aria-expanded="contributorsExpanded"
                  @click="contributorsExpanded = !contributorsExpanded"
                >
                  {{
                    contributorsExpanded
                      ? '收起参与关系表（仅看前 15 条）'
                      : `展开全部 ${contributors.length} 条参与关系（+${contributors.length - 15}）`
                  }}
                </button>
              </div>
              <p v-if="unqualifiedContributors.length" class="tiny dim" style="margin: 10px 0 0">
                上表中<span class="badge warn">待核验 / 存在争议 / 已排除</span>的行仅作留存展示，
                不代表确定合作关系，也不参与合作网络建边与成果计数。
              </p>
            </div>
          </div>
        </div>

        <div v-if="paper" class="panel">
          <div class="panel-head">
            <h2>摘要</h2>
            <span class="tiny faint">来源原文，未经改写</span>
          </div>
          <div class="panel-body">
            <p v-if="paper?.abstractText" style="margin: 0; white-space: pre-wrap">
              {{ paper.abstractText }}
            </p>
            <div v-else class="empty">来源未提供摘要。</div>
          </div>
        </div>

        <!-- 来源清单（FR02）：一条成果可以有多处来源，这里逐条给出可核对的信息与外链。
             外链只跳原站，不承诺全文；没有外链时明说，不拼一个大概能点的地址。 -->
        <div class="panel">
          <div class="panel-head">
            <h2>来源</h2>
            <span class="tiny faint">
              共 {{ detail.data.value.sourceCount ?? sources.length }} 处可公开来源
              · 外链只跳原站，不代表本平台已核验全文
            </span>
          </div>
          <div class="panel-body">
            <div v-if="sources.length === 0" class="empty">
              本条记录暂无仍具展示许可的来源引用。这不等于数据来源不明，只表示当前没有可对外披露的来源条目。
            </div>
            <table v-else class="data">
              <thead>
                <tr>
                  <th>来源</th>
                  <th>来源侧记录号</th>
                  <th>许可范围</th>
                  <th>数据性质</th>
                  <th>来源更新时间</th>
                  <th>原站</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="source in sources" :key="String(source.sourceCode) + String(source.sourceRecordId)">
                  <td>
                    {{ source.displayName ?? source.sourceCode ?? '来源未标注' }}
                    <div class="tiny faint mono">{{ source.sourceCode }}</div>
                  </td>
                  <td class="mono tiny">{{ source.sourceRecordId ?? '—' }}</td>
                  <td class="tiny">{{ source.licenseScope ?? '未提供许可说明' }}</td>
                  <td class="tiny">{{ source.dataNature ?? '未知' }}</td>
                  <td class="tiny">{{ shortTime(source.sourceUpdatedAt) }}</td>
                  <td class="tiny">
                    <a
                      v-if="source.externalUrl"
                      :href="source.externalUrl"
                      target="_blank"
                      rel="noopener noreferrer"
                    >
                      打开原站
                    </a>
                    <span v-else class="faint">来源未提供可跳转地址</span>
                  </td>
                </tr>
              </tbody>
            </table>
            <p class="tiny faint" style="margin: 10px 0 0">
              外链失效不影响本条元数据可读：平台保存的是来源记录，不是原站页面。
              同一成果的多处来源不重复计数，也不把来源条数当作成果条数。
            </p>
          </div>
        </div>

        <div v-if="(detail.data.value.topics ?? []).length" class="panel">
          <div class="panel-head"><h2>领域标注</h2></div>
          <div class="panel-body">
            <div class="btn-row">
              <RouterLink
                v-for="topic in detail.data.value.topics"
                :key="topic.topicId"
                :to="`/topics/${topic.topicId}`"
                class="badge"
                :class="topic.assignmentKind === 'INFERRED' ? 'warn' : 'neutral'"
              >
                {{ topic.canonicalName
                }}<template v-if="topic.assignmentKind === 'INFERRED'">
                  · 系统推断{{ topic.confidence != null ? ` ${(topic.confidence * 100).toFixed(1)}%` : '' }}
                </template>
              </RouterLink>
            </div>
            <p v-if="hasInferredTopic" class="faint tiny" style="margin: 10px 0 0">
              带「系统推断」的领域是平台按受控词表从题名、期刊与摘要判定的，来源未提供学科分类。
              它用于分类检索与领域统计，不代表来源声明，也不参与任何以来源为准的判定。
            </p>
          </div>
        </div>

        <CitationNetworkPanel v-if="network.data.value" :network="network.data.value" />

        <!-- 相关成果：每条都带「为什么相关」，不给理由的推荐列表读者无法判断可信度。 -->
        <div class="panel">
          <div class="panel-head">
            <h2>相关成果</h2>
            <span class="tiny faint">基于平台已收录的作者、引用与主题关系</span>
          </div>
          <div class="panel-body">
            <p v-if="related.loading.value" class="tiny faint">正在计算…</p>
            <p v-else-if="related.error.value" class="tiny faint">
              相关成果暂时无法计算。这不影响本页其它内容。
            </p>
            <template v-else-if="related.data.value">
              <div
                v-if="related.data.value.items.length === 0"
                class="small faint"
                style="margin: 0"
              >
                {{ related.data.value.emptyReason || '暂无相关成果。' }}
              </div>
              <ul v-else style="list-style: none; margin: 0; padding: 0">
                <li
                  v-for="item in related.data.value.items"
                  :key="item.achievementId"
                  style="border-top: 1px solid var(--rule); padding: 10px 0"
                >
                  <RouterLink
                    :to="`/achievements/${encodeURIComponent(item.achievementId)}`"
                    class="small"
                    style="font-weight: 600"
                  >
                    {{ item.title }}
                  </RouterLink>
                  <div class="tiny faint" style="margin-top: 3px">
                    <template v-if="item.publicationYear">{{ item.publicationYear }}</template>
                    <template v-if="item.venue"> · {{ item.venue }}</template>
                    <template v-if="typeof item.citationCount === 'number'">
                      · 被引 {{ item.citationCount }}
                    </template>
                  </div>
                  <div class="tiny" style="margin-top: 3px; color: var(--text-dim)">
                    {{ item.reasons.join('；') }}
                  </div>
                </li>
              </ul>
              <p
                v-if="related.data.value.note"
                class="tiny faint"
                style="margin: 10px 0 0; max-width: 720px"
              >
                {{ related.data.value.note }}
              </p>
            </template>
          </div>
        </div>


        <CitationCopyModal :open="citeModalOpen" @close="citeModalOpen = false">
          <p v-if="citation.loading.value" class="tiny faint">正在生成引用文本…</p>
          <p v-else-if="citation.error.value" class="tiny warn-text">
            引用文本暂时无法生成（{{ citation.error.value }}）。这不影响本页其它内容。
          </p>
          <template v-else-if="citation.active.value">
            <div class="btn-row" role="tablist" aria-label="引用格式">
              <button
                v-for="format in citation.bundle.value?.formats ?? []"
                :key="format.code"
                class="btn"
                :class="{ primary: format.code === citation.selectedCode.value }"
                role="tab"
                :aria-selected="format.code === citation.selectedCode.value"
                @click="citation.selectedCode.value = format.code"
              >
                {{ format.label }}
              </button>
              <span style="flex: 1"></span>
              <button class="btn no-print" @click="citation.copy()">复制</button>
              <a
                class="btn no-print"
                :href="downloadHref(citation.active.value.downloadUrl)"
                :download="citation.active.value.fileName"
              >
                下载 {{ citation.active.value.fileName }}
              </a>
            </div>

            <p class="tiny dim" style="margin: 10px 0 0">{{ citation.usageHint.value }}</p>

            <pre class="pre" style="margin-top: 10px" aria-live="polite">{{ citation.active.value.text }}</pre>

            <p v-if="citation.copied.value" class="tiny" style="margin: 6px 0 0">
              {{ citation.copied.value }}
            </p>

            <!-- 告警必须与文本同屏：读者复制走的是一段可能缺项的文字，缺项说明留在另一个
                 折叠区里等于没有说明。 -->
            <ul v-if="citation.warnings.value.length" class="warn-list">
              <li
                v-for="warning in citation.warnings.value"
                :key="warning.code"
                :class="`warn-item ${warningTone(warning.code)}`"
              >
                {{ warning.message }}
              </li>
            </ul>

            <p class="tiny faint" style="margin: 10px 0 0">
              引用键 {{ citation.bundle.value?.citeKey }}，由 {{ citation.bundle.value?.provenance }}
              于 {{ citation.bundle.value?.exportedOn }} 依已登记元数据生成。
            </p>
            <p class="tiny faint" style="margin: 6px 0 0">{{ citation.bundle.value?.note }}</p>
          </template>
          <p v-else class="tiny faint">本条记录暂未生成可用的引用格式。</p>
        </CitationCopyModal>

        <!-- 公众纠错（FR02 / FR16 的闭环）。入口对匿名访客开放：发现写错的往往是站外读者，
             要求先注册才能说「这条错了」等于把反馈渠道关掉。 -->
        <div class="panel">
          <div class="panel-head">
            <h2>数据有问题？</h2>
            <span class="tiny faint">无需登录 · 报告只登记待办，不会自动改动记录</span>
          </div>
          <div class="panel-body">
            <div v-if="correctionDone" class="notice info">
              已受理：{{ correctionDone.fieldLabel }}
              <template v-if="correctionDone.merged">
                ——同一问题已有未处理的报告，本次已并入（累计 {{ correctionDone.reportCount }} 次）。
              </template>
              <template v-else>——已登记为治理待办。</template>
              平台核实后会走既有的修订流程，<strong>不会因为这次提交自动修改上述任何字段</strong>。
            </div>

            <div class="grid cols-2">
              <div class="field">
                <label for="correction-field">哪里有问题</label>
                <select id="correction-field" v-model="correctionForm.field">
                  <option v-for="row in correctionFields" :key="row.code" :value="row.code">
                    {{ row.label }}
                  </option>
                </select>
              </div>
              <div class="field">
                <label for="correction-contact">联系方式（可选）</label>
                <input
                  id="correction-contact"
                  v-model="correctionForm.contact"
                  maxlength="120"
                  placeholder="留空也可以，但无法向你反馈核实结果"
                />
              </div>
            </div>

            <div class="field">
              <label for="correction-message">具体问题</label>
              <textarea
                id="correction-message"
                v-model="correctionForm.message"
                rows="3"
                :maxlength="CORRECTION_MAX"
                placeholder="例如：题目漏了副标题；DOI 与另一篇文献重复；作者单位标错"
              ></textarea>
              <div class="tiny faint">
                {{ correctionForm.message.trim().length }} / {{ CORRECTION_MAX }} 字（至少
                {{ CORRECTION_MIN }} 字）
              </div>
            </div>

            <p v-if="correctionTooShort" class="tiny dim" style="margin: 0 0 8px">
              说明太短，无法定位到具体错在哪；补齐后再提交。
            </p>
            <p v-if="correctionError" class="notice warn" style="margin: 0 0 8px">
              {{ correctionError }}
            </p>

            <div class="btn-row">
              <button
                class="btn primary"
                :disabled="correctionBusy || correctionTooShort"
                @click="submitCorrection"
              >
                {{ correctionBusy ? '提交中…' : '提交纠错' }}
              </button>
              <span class="tiny faint">
                请勿提交与这条记录无关的内容；同一问题重复提交会并入同一条待办。
              </span>
            </div>
          </div>
        </div>
      </template>
    </AsyncBlock>
  </div>
</template>

<style scoped>
.cn-paper-meta {
  margin-bottom: 14px;
}

.cn-integrity-card {
  margin-bottom: 20px;
  padding: 16px;
  border: 1px solid var(--cn-card-border);
  border-radius: 12px;
}

.cn-integrity-heading {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
</style>
