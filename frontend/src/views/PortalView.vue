<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { accountApi, publicApi, queryApi } from '@/api'
import { serviceUrl } from '@/api/http'
import type { ClaimRequest, ScholarPage } from '@/api/types'
import AsyncBlock from '@/components/AsyncBlock.vue'
import NatureBadge from '@/components/NatureBadge.vue'
import Pager from '@/components/Pager.vue'
import { describeError, useAsync } from '@/composables/useAsync'
import { useScopeStore } from '@/stores/scope'

const fields = [
  { value: 'RESEARCH_SUMMARY', label: '研究简介' },
  { value: 'ORGANIZATION_NAME', label: '所属机构' },
  { value: 'DISPLAY_ORDER', label: '成果排序' },
  { value: 'TOPIC_SET', label: '研究领域' },
]
const statusLabels: Record<string, string> = {
  PENDING_REVIEW: '待审核', NEED_MORE_EVIDENCE: '待补证', APPROVED: '已通过',
  REJECTED: '已驳回', DISPUTED: '有争议',
}
function statusClass(status: unknown) {
  if (status === 'APPROVED') return 'cn-badge--ok'
  if (status === 'REJECTED' || status === 'DISPUTED') return 'cn-badge--danger'
  return 'cn-badge--warn'
}

const dateFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
function formatDate(raw: unknown) {
  const date = new Date(String(raw ?? ''))
  return Number.isNaN(date.getTime()) ? '时间未知' : dateFormat.format(date)
}

const route = useRoute()
const scope = useScopeStore()
const portals = useAsync(accountApi.myPortals, [])
const claims = useAsync(accountApi.myClaims, [])
const changes = useAsync(accountApi.myChanges, [])
const ownedIds = computed(() => (portals.data.value ?? []).map(row => String(row.scholarId)))
const refreshing = computed(() => portals.loading.value || claims.loading.value || changes.loading.value)
const busy = ref('')
const locked = computed(() => !!busy.value || refreshing.value)

const keyword = ref('')
const results = ref<ScholarPage | null>(null)
const searching = ref(false)
const searchError = ref('')
const scholarId = ref('')
const scholar = ref<Record<string, unknown> | null>(null)
const lookingUp = ref(false)
const lookupError = ref('')
const statement = ref('')
const claimMessage = ref('')
const claimError = ref('')
const expanded = ref('')
const resubmitStatement = ref('')
const evidence = ref<File | null>(null)
const fileVersion = ref(0)
const detailError = ref('')
const detailMessage = ref('')
const change = ref({ scholarId: '', fieldName: fields[0].value, proposedValue: '' })
const changeMessage = ref('')
const changeError = ref('')

// 搜索结果与选中的档案分开管理。同名者切换或慢请求返回时，不能把上一位的姓名、说明带到新申请。
let searchSequence = 0
let lookupSequence = 0
function resetSearch() {
  searchSequence++
  searching.value = false
  results.value = null
  searchError.value = ''
}
watch([keyword, () => scope.nature], resetSearch)

async function search(page = 1) {
  const q = keyword.value.trim()
  if (!q) {
    searchError.value = '请输入学者姓名。'
    return
  }
  const sequence = ++searchSequence
  searchError.value = ''
  searching.value = true
  results.value = null
  try {
    const data = await queryApi.searchScholars({ q, dataNature: scope.nature, page, size: 5 })
    if (sequence !== searchSequence) return
    results.value = data
    scope.observe(data)
  } catch (cause) {
    if (sequence === searchSequence) searchError.value = describeError(cause).message
  } finally {
    if (sequence === searchSequence) searching.value = false
  }
}

function selectScholar(id: string) {
  resetSearch()
  scholarId.value = id
  if (id) void lookupScholar()
}
watch(scholarId, () => {
  statement.value = ''
  scholar.value = null
  lookupError.value = claimError.value = claimMessage.value = ''
  lookupSequence++
  lookingUp.value = false
}, { flush: 'sync' })
watch(() => route.query.scholarId, id => selectScholar(typeof id === 'string' ? id.trim() : ''), { immediate: true })

async function lookupScholar() {
  const id = scholarId.value.trim()
  if (!id) return
  const sequence = ++lookupSequence
  lookingUp.value = true
  lookupError.value = ''
  try {
    const data = await publicApi.scholar(encodeURIComponent(id))
    if (sequence === lookupSequence) scholar.value = data
  } catch (cause) {
    if (sequence === lookupSequence) lookupError.value = describeError(cause).message
  } finally {
    if (sequence === lookupSequence) lookingUp.value = false
  }
}

function expand(row?: ClaimRequest) {
  expanded.value = row?.id ?? ''
  resubmitStatement.value = row?.statement ?? ''
  // 证明只能随当前选中的申请提交。切换申请时连同文件和提示一起清空。
  evidence.value = null
  detailError.value = detailMessage.value = ''
}

async function loadPortals() {
  await portals.run()
  if (!ownedIds.value.includes(change.value.scholarId)) {
    change.value.scholarId = ownedIds.value[0] ?? ''
    change.value.proposedValue = ''
  }
}

async function loadAll() {
  if (locked.value) return
  expand()
  await Promise.all([loadPortals(), claims.run(), changes.run()])
}
onMounted(loadAll)

function errorText(cause: unknown) {
  const { message, code } = describeError(cause)
  return code ? message + '（' + code + '）' : message
}

async function submitClaim() {
  if (locked.value || lookingUp.value) return
  claimMessage.value = claimError.value = ''
  const id = scholarId.value.trim()
  const text = statement.value.trim()
  if (!id || !text) {
    claimError.value = '请选择学者档案并填写申请说明。'
    return
  }
  busy.value = 'claim'
  try {
    const result = await accountApi.submitClaim({ scholarId: id, statement: text })
    const existing = claims.data.value?.some(row => row.id === result.id) || result.statement !== text
    claimMessage.value = existing ? '已有申请正在处理，请在认领进度中补充材料。' : '认领申请已提交，可在认领进度中上传证明。'
    if (!existing) statement.value = ''
    await claims.run({ silent: true })
    expand(claims.data.value?.find(row => row.id === result.id))
  } catch (cause) {
    claimError.value = errorText(cause)
  } finally {
    busy.value = ''
  }
}

function clearFile() {
  evidence.value = null
  fileVersion.value++
}

function chooseEvidence(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  detailError.value = detailMessage.value = ''
  evidence.value = null
  if (!file) return
  // 与 core 的 ClaimEvidence.MAX_SIZE_BYTES 和 EvidenceStorage 一致，服务端还会验证文件头。
  if (!file.size) detailError.value = '文件内容为空，请重新选择。'
  else if (file.size > 10 * 1024 * 1024) detailError.value = '单文件不能超过 10 MiB，请拆分后再上传。'
  else if (!['application/pdf', 'image/png', 'image/jpeg'].includes(file.type)) {
    detailError.value = '请上传 PDF、PNG 或 JPEG 文件。'
  }
  if (detailError.value) input.value = ''
  else evidence.value = file
}

function formatSize(bytes: number) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KiB'
  return (bytes / 1024 / 1024).toFixed(1) + ' MiB'
}

async function updateClaim(row: ClaimRequest, action: 'upload' | 'resubmit') {
  if (locked.value || expanded.value !== row.id) return
  detailError.value = detailMessage.value = ''
  busy.value = action
  try {
    if (action === 'upload') {
      if (!row.canAttachEvidence || !evidence.value) return
      await accountApi.uploadEvidence(row.id, evidence.value)
      clearFile()
      detailMessage.value = row.canResubmit ? '证明已上传，请补充说明并重新提交。' : '证明已上传。'
    } else {
      if (!row.canResubmit) return
      if (evidence.value) {
        detailError.value = '还有文件未上传，请先上传或清除所选文件。'
        return
      }
      if (!resubmitStatement.value.trim()) {
        detailError.value = '请填写补证说明。'
        return
      }
      await accountApi.resubmitClaim(row.id, resubmitStatement.value.trim())
      detailMessage.value = '已重新提交，等待审核。'
    }
    await claims.run({ silent: true })
  } catch (cause) {
    detailError.value = errorText(cause)
  } finally {
    busy.value = ''
  }
}

function resetChange() {
  change.value.proposedValue = ''
  changeError.value = changeMessage.value = ''
}

async function submitChange() {
  if (locked.value) return
  changeError.value = changeMessage.value = ''
  const proposedValue = change.value.proposedValue.trim()
  if (!ownedIds.value.includes(change.value.scholarId) || !proposedValue) {
    changeError.value = '请选择已授权的门户并填写申请值。'
    return
  }
  busy.value = 'change'
  try {
    const result = await accountApi.submitChange({ ...change.value, proposedValue })
    if (result.proposedValue !== proposedValue) {
      changeError.value = '该字段已有待审申请，本次填写的内容未替换原申请。'
    } else {
      changeMessage.value = result.status === 'APPROVED' ? '修订已生效。' : '修订申请已提交，请等待审核。'
      change.value.proposedValue = ''
    }
    await changes.run({ silent: true })
  } catch (cause) {
    changeError.value = errorText(cause)
  } finally {
    busy.value = ''
  }
}
</script>

<template>
  <div class="portal">
    <header class="spread">
      <div>
        <h1>我的门户</h1>
        <p>认领学者档案，管理公开资料与成果署名。</p>
      </div>
      <button class="cn-btn-outline" :disabled="locked" @click="loadAll">
        <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="M20 5v6h-6M4 19v-6h6M4 9a8.5 8.5 0 0 1 15-3l1 5M4 13l1 5a8.5 8.5 0 0 0 15-3" />
        </svg>
        刷新
      </button>
    </header>

    <section v-if="portals.loading.value || portals.error.value || ownedIds.length" class="cn-panel">
      <h2>已授权的门户</h2>
      <AsyncBlock :loading="portals.loading.value" :error="portals.error.value" :error-code="portals.errorCode.value" @retry="loadPortals">
        <article v-for="row in portals.data.value" :key="String(row.authorityId)" class="spread entry">
          <div>
            <RouterLink :to="{ name: 'scholar', params: { id: String(row.scholarId) } }" class="mono">{{ row.scholarId }}</RouterLink>
            <p>{{ formatDate(row.grantedAt) }} 获得授权 · 认领编号 {{ row.claimRequestId || '未提供' }}</p>
          </div>
          <div class="actions">
            <RouterLink class="cn-btn-outline" :to="{ name: 'scholar', params: { id: String(row.scholarId) }, hash: '#profile-editor' }">维护档案</RouterLink>
            <RouterLink class="cn-btn-outline" :to="{ name: 'portal-contributions', query: { scholarId: String(row.scholarId) } }">核对署名</RouterLink>
          </div>
        </article>
      </AsyncBlock>
    </section>

    <div class="claim-layout">
      <section class="cn-panel" aria-labelledby="claim-title">
        <h2 id="claim-title">认领学者档案</h2>
        <p>请核对姓名、机构和公开成果，避免选错同名学者。</p>
        <form id="claim-search-form" @submit.prevent="search()">
          <label for="claim-search"><span class="step">1</span>查找本人档案</label>
          <div class="search-bar">
            <input id="claim-search" v-model="keyword" type="search" placeholder="输入学者姓名" :disabled="!!busy" />
            <button type="submit" class="cn-btn-primary" :disabled="!!busy || searching">
              <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" aria-hidden="true">
                <circle cx="10.5" cy="10.5" r="6.5" /><path d="m16 16 4 4" />
              </svg>
              {{ searching ? '检索中…' : '检索' }}
            </button>
          </div>
        </form>
        <div v-if="searching || searchError || results" id="claim-results">
          <AsyncBlock :loading="searching" :error="searchError" :empty="!results?.items.length"
            empty-text="没有找到匹配的学者，请核对姓名或使用档案标识。" @retry="search()">
            <article v-for="hit in results?.items" :key="hit.scholarId" class="spread entry" :data-scholar-id="hit.scholarId">
              <div>
                <RouterLink :to="{ name: 'scholar', params: { id: hit.scholarId } }">{{ hit.scholarName }}</RouterLink>
                <p>公开成果 {{ hit.qualifiedAchievementCount }} 条<template v-if="hit.firstYear"> · 最早发表于 {{ hit.firstYear }} 年</template></p>
              </div>
              <button class="cn-btn-outline" :disabled="!!busy" @click="selectScholar(hit.scholarId)">选择档案</button>
            </article>
            <Pager v-if="results && results.total > results.size" :page="results.page" :size="results.size"
              :total="results.total" :disabled="!!busy" @change="search" />
          </AsyncBlock>
        </div>

        <form id="claim-form" @submit.prevent="submitClaim">
          <details :open="!!scholarId" class="manual">
            <summary>{{ scholarId ? '已选档案标识' : '已有学者标识？手动填写' }}</summary>
            <div class="search-bar">
              <input id="claim-scholar" v-model="scholarId" type="text" aria-label="学者标识" placeholder="填写学者标识" :disabled="!!busy" />
              <button type="button" class="cn-btn-outline" :disabled="!!busy || lookingUp || !scholarId.trim()" @click="lookupScholar">核对档案</button>
            </div>
          </details>
          <p v-if="lookingUp" role="status">正在核对档案…</p>
          <p v-else-if="lookupError" class="error" role="alert">档案读取失败，请核对标识后再提交。{{ lookupError }}</p>
          <div v-else-if="scholar" class="selected">
            <div class="actions">
              <RouterLink :to="{ name: 'scholar', params: { id: String(scholar.id) } }"><strong>{{ scholar.displayName }}</strong></RouterLink>
              <NatureBadge v-if="scholar.dataNature" :nature="String(scholar.dataNature)" />
            </div>
            <p>{{ scholar.organizationName || '档案未提供机构' }}</p>
            <p v-if="scholar.claimNote">{{ scholar.claimNote }}</p>
            <button v-if="scholar.redirectedFrom" type="button" class="cn-btn-outline" :disabled="!!busy"
              @click="selectScholar(String(scholar.id))">档案已合并，改用新档案</button>
          </div>
          <label for="claim-statement"><span class="step">2</span>申请说明</label>
          <textarea id="claim-statement" v-model="statement" rows="4" maxlength="2000" :disabled="!!busy"
            placeholder="填写可核验的任职机构、个人主页或研究经历。请勿在此填写证件号码。" />
          <div class="spread">
            <small>{{ statement.length }} / 2000</small>
            <button type="submit" class="cn-btn-primary" :disabled="locked || lookingUp || !!scholar?.redirectedFrom">
              {{ busy === 'claim' ? '提交中…' : '提交认领' }}
            </button>
          </div>
          <p v-if="claimError" class="error" role="alert">{{ claimError }}</p>
          <p v-if="claimMessage" class="success" role="status">{{ claimMessage }}</p>
        </form>
      </section>

      <section class="cn-panel" aria-labelledby="progress-title">
        <h2 id="progress-title">认领进度</h2>
        <p>提交后，在对应申请中上传证明并查看审核意见。</p>
        <AsyncBlock :loading="claims.loading.value" :error="claims.error.value" :error-code="claims.errorCode.value"
          :empty="!claims.data.value?.length" empty-text="还没有认领申请。请先查找并核对本人档案。" @retry="claims.run()">
          <article v-for="row in claims.data.value" :key="row.id" class="entry" :data-claim-id="row.id">
            <div class="spread">
              <RouterLink class="mono" :to="{ name: 'scholar', params: { id: row.scholarId } }">{{ row.scholarId }}</RouterLink>
              <span class="cn-badge" :class="statusClass(row.status)">{{ statusLabels[row.status] || row.status }}</span>
            </div>
            <ol class="timeline">
              <li>提交申请 <time :datetime="row.submittedAt">{{ formatDate(row.submittedAt) }}</time></li>
              <li v-if="row.evidence?.length">已上传 {{ row.evidence.length }} 份证明</li>
              <li>
                {{ statusLabels[row.status] || row.status }}
                <time v-if="row.decidedAt" :datetime="row.decidedAt">{{ formatDate(row.decidedAt) }}</time>
                <p v-if="row.decisionReason">审核意见 · {{ row.decisionReason }}</p>
              </li>
            </ol>
            <button class="cn-btn-outline" :aria-expanded="expanded === row.id" :aria-controls="'claim-detail-' + row.id"
              :disabled="locked" @click="expand(expanded === row.id ? undefined : row)">
              {{ expanded === row.id ? '收起' : row.canAttachEvidence ? '材料与补证' : '查看申请与材料' }}
            </button>
            <div v-if="expanded === row.id" :id="'claim-detail-' + row.id" class="details">
              <p>申请编号 · {{ row.id }}</p>
              <p v-if="row.statement" class="content">申请说明 · {{ row.statement }}</p>
              <h3>证明材料</h3>
              <p>材料仅供申请人和授权审核者查看。请遮盖与认领无关的个人信息。</p>
              <ul v-if="row.evidence?.length" class="evidence-list">
                <li v-for="(item, index) in row.evidence" :key="item.id">
                  <a :href="serviceUrl('core', item.downloadUrl)" :title="'SHA-256 · ' + item.contentHash">下载证明 {{ index + 1 }}</a>
                  <small>{{ item.contentType }} · {{ formatSize(item.sizeBytes) }} · {{ formatDate(item.createdAt) }}</small>
                </li>
              </ul>
              <p v-else>尚未上传证明。</p>
              <form v-if="row.canAttachEvidence" @submit.prevent="updateClaim(row, 'upload')">
                <label :for="'evidence-' + row.id">上传证明</label>
                <p :id="'formats-' + row.id">支持 PDF、PNG、JPEG，单文件上限为 10 MiB。20 MB 的材料请拆分后逐份上传。</p>
                <input :id="'evidence-' + row.id" :key="fileVersion" type="file" accept="application/pdf,image/png,image/jpeg"
                  :aria-describedby="'formats-' + row.id" :disabled="locked" @change="chooseEvidence" />
                <div class="actions">
                  <button type="submit" class="cn-btn-outline" :disabled="locked || !evidence">{{ busy === 'upload' ? '正在上传…' : '上传到这份申请' }}</button>
                  <button v-if="evidence" class="cn-btn-outline" type="button" :disabled="locked" @click="clearFile">清除所选文件</button>
                </div>
              </form>
              <form v-if="row.canResubmit" @submit.prevent="updateClaim(row, 'resubmit')">
                <label :for="'resubmit-' + row.id">补证说明</label>
                <textarea :id="'resubmit-' + row.id" v-model="resubmitStatement" rows="3" maxlength="2000" :disabled="locked"
                  placeholder="说明补充的材料如何回应审核意见。" />
                <button type="submit" class="cn-btn-primary" :disabled="locked">{{ busy === 'resubmit' ? '正在提交…' : '重新提交这份申请' }}</button>
              </form>
              <p v-if="detailError" class="error" role="alert">{{ detailError }}</p>
              <p v-if="detailMessage" class="success" role="status">{{ detailMessage }}</p>
            </div>
          </article>
        </AsyncBlock>
      </section>
    </div>

    <section v-if="ownedIds.length || changes.data.value?.length || changes.error.value || changes.loading.value" class="cn-panel">
      <h2>档案修订申请</h2>
      <p>机构变更需审核，其他字段提交后直接生效。平台保留来源原值和每次修订记录。</p>
      <form v-if="ownedIds.length" class="change-form" @submit.prevent="submitChange">
        <div>
          <label for="change-scholar">已授权门户</label>
          <select id="change-scholar" v-model="change.scholarId" :disabled="locked" @change="resetChange">
            <option v-for="id in ownedIds" :key="id" :value="id">{{ id }}</option>
          </select>
          <label for="change-field">修订字段</label>
          <select id="change-field" v-model="change.fieldName" :disabled="locked" @change="resetChange">
            <option v-for="field in fields" :key="field.value" :value="field.value">{{ field.label }}</option>
          </select>
        </div>
        <div>
          <label for="change-value">申请值</label>
          <textarea id="change-value" v-model="change.proposedValue" rows="4" maxlength="2000" :disabled="locked" />
          <div class="spread">
            <small>{{ change.proposedValue.length }} / 2000</small>
            <button class="cn-btn-primary" type="submit" :disabled="locked">{{ busy === 'change' ? '提交中…' : '提交修订申请' }}</button>
          </div>
          <p v-if="changeError" class="error" role="alert">{{ changeError }}</p>
          <p v-if="changeMessage" class="success" role="status">{{ changeMessage }}</p>
        </div>
      </form>
      <AsyncBlock :loading="changes.loading.value" :error="changes.error.value" :error-code="changes.errorCode.value"
        :empty="!changes.data.value?.length" empty-text="还没有提交过修订申请。" @retry="changes.run()">
        <article v-for="row in changes.data.value" :key="String(row.id)" class="entry">
          <div class="spread">
            <strong>{{ fields.find(field => field.value === row.fieldName)?.label || row.fieldName }}</strong>
            <span class="cn-badge" :class="statusClass(row.status)">{{ statusLabels[String(row.status)] || row.status }}</span>
          </div>
          <p>{{ row.scholarId }} · {{ formatDate(row.submittedAt) }}</p>
          <div class="comparison">
            <div><small>申请时原值</small><div class="content">{{ row.currentValue || '未记录' }}</div></div>
            <div><small>申请值</small><div class="content">{{ row.proposedValue }}</div></div>
          </div>
          <p v-if="row.decisionReason">{{ row.decisionReason }}</p>
        </article>
      </AsyncBlock>
    </section>
  </div>
</template>

<style scoped>
.portal { display: grid; gap: 20px; grid-template-columns: minmax(0, 1fr); overflow-wrap: anywhere; }
.portal h1 { margin: 0; font: 600 26px/1.35 'Newsreader', Georgia, 'Noto Serif SC', 'Microsoft YaHei UI', sans-serif; }
.portal h2 { font-size: 18px; margin: 0 0 6px; }
.portal h3 { margin: 16px 0 4px; }
.portal p, .portal small, .timeline { margin: 4px 0 0; font-size: 13px; color: var(--cn-ink-muted); }
.portal .cn-panel { padding: clamp(16px, 2.5vw, 24px); margin: 0; min-width: 0; }
.claim-layout, .change-form, .comparison { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 20px; align-items: start; }
.change-form { grid-template-columns: minmax(0, 2fr) minmax(0, 3fr); gap: 24px; }
.comparison { margin-top: 12px; }
.actions, .spread, .search-bar { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.spread { justify-content: space-between; }
.spread > *, .change-form > * { min-width: 0; }
.search-bar { flex-wrap: nowrap; }
.portal label { display: flex; align-items: center; gap: 8px; margin: 18px 0 8px; font-size: 14px; font-weight: 600; }
.step { display: inline-grid; place-items: center; width: 23px; height: 23px; border-radius: 50%; background: var(--cn-accent-tint); color: var(--cn-accent); font-size: 12px; }
.portal :is(input, select, textarea) { border-radius: 8px; min-width: 0; width: 100%; font-size: 14px; }
.portal :is(input:not([type=file]), select) { height: 38px; }
.portal :is(input:not([type=file]), select, textarea):not(:focus) { border-color: var(--cn-hairline); }
.portal textarea { display: block; padding: 10px 12px; margin-bottom: 10px; }
.portal input[type=file] { display: block; margin-block: 12px; font-size: 13px; }
.portal input::file-selector-button { cursor: pointer; border: 1px solid var(--cn-hairline); border-radius: 6px; padding: 6px 10px; background: var(--cn-surface); color: var(--cn-ink); }
.manual { margin: 12px 0; }
.manual summary { width: fit-content; color: var(--cn-accent); cursor: pointer; font-size: 13px; }
.manual .search-bar { margin-top: 8px; }
.entry { margin-top: 16px; border-top: 1px solid var(--cn-hairline-soft); padding-top: 16px; }
.selected, .details { background: var(--cn-surface-subtle); padding: 14px; border-radius: 10px; margin-top: 12px; }
.content { white-space: pre-wrap; }
.timeline { list-style: none; padding: 0; margin: 16px 6px; }
.timeline li { position: relative; padding: 0 0 12px 18px; border-left: 1px solid var(--cn-hairline); }
.timeline li:last-child { padding-bottom: 0; border-color: transparent; color: var(--cn-ink); }
.timeline li::before { content: ''; position: absolute; top: 5px; left: -5px; width: 7px; height: 7px; border-radius: 50%; border: 1px solid var(--cn-accent); background: var(--cn-surface); }
.timeline li:last-child::before { background: var(--cn-accent); }
.timeline time { display: inline-block; font-size: 12px; margin-left: 6px; font-variant-numeric: tabular-nums; }
.evidence-list { list-style: none; padding: 0; margin: 10px 0; }
.evidence-list small { display: block; margin: 0 0 8px; }
.portal .error, .portal .success { margin-top: 12px; color: var(--cn-negative); }
.portal .success { color: var(--cn-positive); }
@media (max-width: 1000px) {
  .claim-layout, .change-form, .comparison { grid-template-columns: minmax(0, 1fr); gap: 16px; }
  .change-form { gap: 0; }
}
</style>
