<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { accountApi, type SubmissionImportResult, type SubmitAchievementBody } from '@/api'
import AsyncBlock from '@/components/AsyncBlock.vue'
import { describeError, useAsync } from '@/composables/useAsync'

const kinds = { PAPER: '论文', PATENT: '专利', PROJECT: '科研项目', AWARD: '获奖' }
type Kind = keyof typeof kinds
type Field = {
  key: string
  label: string
  id?: string
  limit?: number
  input?: 'date' | 'year'
  hint?: string
}
const fields: Record<Kind, Field[]> = {
  PAPER: [
    { key: 'venue', label: '发表载体', limit: 300, hint: '期刊或会议名称' },
    { key: 'publicationYear', id: 'sub-year', label: '发表年份', input: 'year' },
    { key: 'doi', label: 'DOI', limit: 200 },
    { key: 'authorsRaw', id: 'sub-authors', label: '作者署名', limit: 1000, hint: '按原文顺序填写' },
  ],
  PATENT: [
    { key: 'applicationNo', label: '申请号' },
    { key: 'publicationNo', label: '公开号' },
    { key: 'applicantNames', label: '申请人', hint: '多位申请人用顿号分隔' },
    { key: 'ipcCodes', label: '国际专利分类号（IPC）' },
    { key: 'filingDate', label: '申请日期', input: 'date' },
    { key: 'publicationDate', label: '公开日期', input: 'date' },
  ],
  PROJECT: [
    { key: 'projectNo', label: '项目编号' },
    { key: 'leaderName', label: '项目负责人' },
    { key: 'fundingAgency', label: '资助机构' },
    { key: 'projectCategory', label: '项目类别' },
    { key: 'startDate', label: '开始日期', input: 'date' },
    { key: 'endDate', label: '结束日期', input: 'date' },
  ],
  AWARD: [
    { key: 'awardName', label: '奖项名称' },
    { key: 'awardYear', label: '获奖年份', input: 'year' },
    { key: 'awardLevel', label: '奖励等级' },
    { key: 'grantingBody', label: '授奖机构' },
  ],
}

// 按类型隔离未提交内容。只保留在当前页面，避免在共享设备上留下未公开材料。
const kind = ref<Kind>('PAPER')
const drafts = reactive<Record<Kind, Record<string, string>>>({
  PAPER: { title: '' }, PATENT: { title: '' }, PROJECT: { title: '' }, AWARD: { title: '' },
})
const form = computed(() => drafts[kind.value])
const hasDraft = computed(() => Object.values(form.value).some(value => value.trim()))
const scholarId = ref('')
const error = ref('')
const note = ref('')
const busy = ref('')
const historyError = ref('')
const { data: portals, error: portalError, loading: portalLoading, run: loadPortals } = useAsync(accountApi.myPortals)
const selectedPortal = computed(() => portals.value?.find(row => row.scholarId === scholarId.value))
const { data: items, error: listError, loading, run: loadItems } = useAsync(
  async () => (await accountApi.mySubmissions(50)).items,
)

watch(kind, () => {
  error.value = ''
  note.value = ''
})

function downloadDraft() {
  if (!hasDraft.value) return
  const draft = { type: kind.value, ...form.value }
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([JSON.stringify(draft, null, 2)], { type: 'application/json' }))
  link.download = '成果草稿-' + kinds[kind.value] + '-' + new Date().toISOString().slice(0, 10) + '.json'
  link.click()
  window.setTimeout(() => URL.revokeObjectURL(link.href), 1000)
  note.value = '草稿已开始下载，尚未提交审核。请妥善保管文件。'
}

// 相同的请求重试复用幂等键。修改任一项后需换键，否则服务端可能返回旧稿。
let pending: { content: string; key: string } | undefined
const maxYear = new Date().getFullYear() + 1
async function submit() {
  // SubmissionService 目前只接受 PAPER，其他类型不能降级为论文入库。
  if (kind.value !== 'PAPER' || !form.value.title.trim() || busy.value || loading.value) return
  error.value = ''
  note.value = ''
  const draft = form.value
  const year = draft.publicationYear?.trim()
  if (year && (!/^\d{4}$/.test(year) || Number(year) < 1500 || Number(year) > maxYear)) {
    error.value = '发表年份应在 1500 至 ' + maxYear + ' 年之间，年份未知可留空。'
    return
  }
  const body: SubmitAchievementBody = {
    type: 'PAPER',
    title: draft.title.trim(),
    doi: draft.doi?.trim() || undefined,
    venue: draft.venue?.trim() || undefined,
    publicationYear: year ? Number(year) : null,
    authorsRaw: draft.authorsRaw?.trim() || undefined,
    abstractText: draft.abstractText?.trim() || undefined,
    scholarId: scholarId.value || undefined,
  }
  const content = JSON.stringify(body)
  if (pending?.content !== content) {
    pending = { content, key: 'sub-' + crypto.getRandomValues(new Uint32Array(4)).join('-') }
  }
  busy.value = 'submit'
  try {
    const created = await accountApi.submitAchievement(body, pending.key)
    pending = undefined
    drafts.PAPER = { title: '' }
    note.value = created.duplicateOf
      ? '已提交，待审核。系统发现疑似重复记录，审核时会一并核对。'
      : '已提交，待审核。审核通过后才会进入公开目录。'
    if (listError.value) await loadItems()
    else items.value = [created, ...(items.value ?? []).filter(row => row.id !== created.id)].slice(0, 50)
  } catch (cause) {
    error.value = describeError(cause).message
  } finally {
    busy.value = ''
  }
}

async function withdraw(id: string) {
  if (busy.value || loading.value) return
  busy.value = id
  historyError.value = ''
  try {
    const updated = await accountApi.withdrawSubmission(id)
    items.value = (items.value ?? []).map(row => row.id === id ? updated : row)
    note.value = ''
  } catch (cause) {
    historyError.value = describeError(cause).message
  } finally {
    busy.value = ''
  }
}

const statusClass: Record<string, string> = {
  SUBMITTED: 'neutral', NEED_MORE_INFO: 'warn', APPROVED: 'ok', REJECTED: 'danger', WITHDRAWN: 'neutral',
}
const dateFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
function dateLabel(value?: string) {
  return value && !Number.isNaN(Date.parse(value)) ? dateFormat.format(new Date(value)) : '时间未知'
}

const MAX_IMPORT_BYTES = 2 * 1024 * 1024
const importText = ref('')
const importFormat = ref<'AUTO' | 'BIBTEX' | 'RIS'>('AUTO')
const importResult = ref<SubmissionImportResult | null>(null)
const importError = ref('')
const previewCount = computed(() => importResult.value?.items.filter(row => row.status === 'PREVIEW').length ?? 0)
const importLabels: Record<string, string> = {
  PREVIEW: '待导入', CREATED: '已提交', DUPLICATE_SUSPECTED: '已提交（疑似重复）', SKIPPED: '已跳过', FAILED: '失败',
}

function resetImport() {
  importError.value = ''
  importResult.value = null
}

// 预览只对当时的内容、格式及关联门户有效。
watch([importText, importFormat, scholarId], resetImport, { flush: 'sync' })

async function readFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file || busy.value) return
  resetImport()
  importText.value = ''
  if (file.size > MAX_IMPORT_BYTES) {
    importError.value = '文件超过 2 MiB，请拆分后再导入。'
    input.value = ''
    return
  }
  busy.value = 'read'
  try {
    importText.value = await file.text()
  } catch {
    importError.value = '文件读取失败，请重试或直接粘贴内容。'
    input.value = ''
  } finally {
    busy.value = ''
  }
}

async function importBatch(dryRun: boolean) {
  if (busy.value || !importText.value.trim() || loading.value) return
  if (!dryRun && (!importResult.value?.dryRun || !previewCount.value)) return
  if (new Blob([importText.value]).size > MAX_IMPORT_BYTES) {
    importError.value = '内容超过 2 MiB，请拆分后再导入。'
    return
  }
  busy.value = dryRun ? 'preview' : 'apply'
  resetImport()
  try {
    importResult.value = await accountApi.importSubmissions({
      format: importFormat.value,
      content: importText.value,
      scholarId: scholarId.value || undefined,
      dryRun,
    })
  } catch (cause) {
    importError.value = describeError(cause).message
    // 批量导入逐条提交，网络失败时可能已有部分成功，不应直接重放。
    if (!dryRun) importError.value += ' 请先核对下方提交记录，再导入缺少的条目。'
  } finally {
    if (!dryRun) await loadItems()
    busy.value = ''
  }
}

onMounted(() => {
  loadItems()
  loadPortals()
})
</script>

<template>
  <div class="submissions">
    <header>
      <h1>提交成果</h1>
      <p>审核通过后，成果才会公开、出现在检索结果中，并按你的选择关联学者门户。</p>
    </header>

    <section class="card" aria-labelledby="create-title">
      <div class="heading">
        <h2 id="create-title">新建提交</h2>
        <div class="types" role="group" aria-label="成果类型">
          <button v-for="(label, value) in kinds" :id="'sub-type-' + value" :key="value" type="button"
            :aria-pressed="kind === value" :disabled="!!busy" @click="kind = value">{{ label }}</button>
        </div>
      </div>
      <p v-if="kind !== 'PAPER'" class="info" role="status">
        {{ kinds[kind] }}暂由治理人员录入。请填写并下载草稿，核对后交给治理人员。草稿不会上传或进入审核队列。
      </p>
      <form id="submission-form" @submit.prevent="submit" @input="error = ''; note = ''">
        <fieldset :disabled="!!busy" class="fields">
          <legend class="sr-only">{{ kinds[kind] }}信息</legend>
          <div class="wide">
            <label for="sub-title">
              {{ kind === 'PAPER' ? '题名（必填）' : kind === 'AWARD' ? '获奖成果名称' : kinds[kind] + '名称' }}
              <span class="count">{{ form.title.length }} / 500</span>
            </label>
            <input id="sub-title" v-model="form.title" type="text" maxlength="500" :required="kind === 'PAPER'" />
          </div>
          <div v-for="field in fields[kind]" :key="field.key">
            <label :for="field.id || 'sub-' + field.key">{{ field.label }}</label>
            <input :id="field.id || 'sub-' + field.key" v-model="form[field.key]"
              :type="field.input === 'date' ? 'date' : 'text'" :inputmode="field.input === 'year' ? 'numeric' : undefined"
              :maxlength="field.input === 'year' ? 4 : field.limit"
              :placeholder="field.input === 'year' ? '四位年份，未知可留空' : field.hint" />
          </div>
          <template v-if="kind === 'PAPER'">
            <div class="wide">
              <label for="sub-abstract">摘要</label>
              <textarea id="sub-abstract" v-model="form.abstractText" rows="4" maxlength="5000" />
            </div>
            <div class="wide portal-choice">
              <div>
                <label for="sub-scholar">关联我的门户（可选）</label>
                <select id="sub-scholar" v-model="scholarId" :disabled="portalLoading || !!portalError" aria-describedby="portal-hint">
                  <option value="">{{ portalLoading ? '正在读取门户…' : '不关联门户' }}</option>
                  <option v-for="portal in portals" :key="String(portal.scholarId)" :value="String(portal.scholarId)">
                    {{ portal.displayName || portal.scholarId }}
                  </option>
                </select>
              </div>
              <p id="portal-hint">此选择同时适用于批量导入。关联后，审核通过即确认本人参与。未关联时仅建立成果记录。</p>
              <div v-if="portalError" class="wide actions">
                <span role="alert">门户读取失败，仍可单独提交论文。{{ portalError }}</span>
                <button class="btn" type="button" @click="loadPortals()">重试</button>
              </div>
            </div>
          </template>
        </fieldset>
        <p v-if="error" role="alert">{{ error }}</p>
        <p v-if="note" id="sub-note" role="status">{{ note }}</p>
        <div class="actions">
          <button v-if="kind === 'PAPER'" id="sub-submit" class="btn primary" type="submit"
            :disabled="!form.title.trim() || !!busy || loading">
            {{ busy === 'submit' ? '提交中…' : '提交待审' }}
          </button>
          <button id="sub-draft-download" class="btn" :class="{ primary: kind !== 'PAPER' }"
            type="button" :disabled="!hasDraft || !!busy" @click="downloadDraft">
            <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor"
              stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M12 3v12m-4-4 4 4 4-4M4 16v4h16v-4" />
            </svg>
            下载草稿
          </button>
          <small>切换类型会保留本页输入，离开前请下载草稿。</small>
        </div>
      </form>
    </section>

    <section v-if="kind === 'PAPER'" class="card" aria-labelledby="import-title">
      <div class="heading">
        <h2 id="import-title">从文件批量导入</h2>
        <span class="meta">BibTeX / RIS · 最多 200 条 · 2 MiB</span>
      </div>
      <p>先由服务端解析预览，确认后逐条提交审核。请确认上方选择的门户适用于整批论文。</p>
      <fieldset :disabled="!!busy" class="fields import-fields">
        <legend class="sr-only">导入文件与内容</legend>
        <div class="source">
          <div>
            <label for="import-file">选择文件</label>
            <input id="import-file" type="file" accept=".bib,.ris,.txt,text/plain" @change="readFile" />
          </div>
          <div>
            <label for="import-format">格式</label>
            <select id="import-format" v-model="importFormat">
              <option value="AUTO">自动识别</option>
              <option value="BIBTEX">BibTeX</option>
              <option value="RIS">RIS</option>
            </select>
          </div>
        </div>
        <div>
          <label for="import-text">文件内容（也可直接粘贴）</label>
          <textarea id="import-text" v-model="importText" rows="5"
            placeholder="@article{key, title = {...}, year = {2024}}" spellcheck="false" />
        </div>
      </fieldset>
      <div class="actions">
        <button id="import-preview" class="btn" type="button" :disabled="!!busy || loading || !importText.trim()" @click="importBatch(true)">
          {{ busy === 'preview' ? '解析中…' : '解析预览' }}
        </button>
        <button v-if="importResult?.dryRun && previewCount" id="import-confirm" class="btn primary"
          type="button" :disabled="!!busy || loading" @click="importBatch(false)">
          确认导入 {{ previewCount }} 条
        </button>
        <span v-if="busy === 'apply'" role="status">正在导入，请稍候…</span>
        <small v-else>{{ scholarId ? '关联门户：' + (selectedPortal?.displayName || scholarId) : '本批次不关联门户' }}</small>
      </div>
      <p v-if="importError" role="alert">{{ importError }}</p>
      <div v-if="importResult" class="report">
        <h3 v-if="importResult.dryRun" role="status">预览 · 识别到 {{ importResult.parsed }} 条（{{ importResult.format }}）</h3>
        <h3 v-else role="status">导入结果 · 提交 {{ importResult.created }} 条 / 跳过 {{ importResult.skipped }} 条 / 失败 {{ importResult.failed }} 条</h3>
        <p>{{ importResult.note }}</p>
        <ol v-if="importResult.items.length" class="preview">
          <li v-for="row in importResult.items" :key="row.index">
            <div>
              <strong>{{ row.index }}. {{ row.title || '未提供题名' }}</strong>
              <small v-if="row.citationKey" class="mono">{{ row.citationKey }}</small>
              <p v-if="row.error" class="failure">{{ row.error }}</p>
              <p v-if="row.duplicateNote">{{ row.duplicateNote }}</p>
              <p v-for="(warning, index) in row.warnings" :key="index">{{ warning }}</p>
            </div>
            <span class="badge" :class="{ ok: row.status === 'CREATED', danger: row.status === 'FAILED', warn: row.status === 'DUPLICATE_SUSPECTED' }">
              {{ importLabels[row.status] || row.status }}
            </span>
          </li>
        </ol>
        <p v-for="(skip, index) in importResult.skippedNotes" :key="index">未纳入 · {{ skip }}</p>
      </div>
    </section>

    <section id="submission-history" class="card" aria-labelledby="history-title">
      <div class="heading">
        <h2 id="history-title">我的提交</h2>
        <div class="actions">
          <small>最近 50 条，按提交时间倒序</small>
          <button class="btn" type="button" :disabled="!!busy || loading" @click="historyError = ''; loadItems()">刷新</button>
        </div>
      </div>
      <p v-if="historyError" role="alert">{{ historyError }}</p>
      <AsyncBlock :loading="loading" :error="listError" :empty="!items?.length" empty-text="还没有提交记录。提交后可在这里跟踪审核进度。" @retry="loadItems()">
        <table class="data" aria-label="成果提交记录">
          <thead>
            <tr><th>成果及提交时间</th><th>审核状态</th><th>查重提示</th><th>操作</th></tr>
          </thead>
          <tbody>
            <tr v-for="row in items" :key="row.id" :data-submission-id="row.id" :data-status="row.status">
              <td>
                <strong>{{ row.title }}</strong>
                <small>{{ row.typeLabel || row.type }} · <time :datetime="row.submittedAt">{{ dateLabel(row.submittedAt) }}</time></small>
                <small class="mono">{{ row.id }}</small>
              </td>
              <td>
                <span class="badge" :class="statusClass[row.status] || 'neutral'">{{ row.statusLabel || row.status }}</span>
                <p v-if="row.decisionReason">{{ row.decisionReason }}</p>
                <small v-if="row.decidedAt">处理于 {{ dateLabel(row.decidedAt) }}</small>
              </td>
              <td>
                <template v-if="row.duplicateOf">
                  <span class="badge warn">{{ row.duplicateKind === 'DOI' ? 'DOI 相同' : '题名相似' }}</span>
                  <p>{{ row.duplicateTitle || row.duplicateOf }}</p>
                  <small>{{ row.duplicateNote }}</small>
                </template>
                <small v-else>暂无查重提示</small>
              </td>
              <td>
                <RouterLink v-if="row.achievementId" :to="'/achievements/' + row.achievementId">查看已建档的成果</RouterLink>
                <button v-else-if="row.open" class="btn" type="button" :disabled="!!busy"
                  :aria-label="'撤回 ' + row.title" @click="withdraw(row.id)">
                  {{ busy === row.id ? '撤回中…' : '撤回' }}
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </AsyncBlock>
    </section>
  </div>
</template>

<style scoped>
.submissions {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 20px;
  max-width: 1000px;
  margin: 0 auto;
  overflow-wrap: anywhere;
  color: var(--cn-ink);
}
.submissions h1 {
  margin-bottom: 8px;
  font: 600 26px/1.35 'Newsreader', Georgia, 'Noto Serif SC', 'Microsoft YaHei UI', sans-serif;
}
.submissions h2, .submissions h3 { margin: 0; }
.submissions h2 { font-size: 18px; }
.submissions p, .submissions small, .meta, .count { color: var(--cn-ink-muted); margin: 0; }
.submissions p { line-height: 1.65; }
.submissions small, .meta, .count { font-size: 13px; font-weight: 400; }
.submissions small { display: block; }
.submissions [role="alert"], .submissions .failure { color: var(--cn-negative); }
.submissions [role="status"] { color: var(--cn-accent); }
.info {
  padding: 12px 16px;
  border-radius: 8px;
  background: var(--cn-accent-tint);
}
.card {
  padding: 24px;
  border-radius: 12px;
  border: 1px solid var(--cn-hairline);
  background: var(--cn-surface);
}
.card, .card form, .source, .report { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; }
.heading, .actions, .preview li { display: flex; flex-wrap: wrap; align-items: center; gap: 10px 12px; }
.heading, .preview li { justify-content: space-between; }
.types {
  display: flex;
  padding: 4px;
  gap: 4px;
  border-radius: 12px;
  background: var(--cn-surface-subtle);
}
.types button {
  flex: 1 0 auto;
  border: 0;
  background: transparent;
  color: var(--cn-ink-muted);
  font: inherit;
  font-size: 14px;
  border-radius: 8px;
  padding: 6px 16px;
  cursor: pointer;
}
.types button:hover { color: var(--cn-accent); }
.types button[aria-pressed="true"] { color: var(--cn-accent); background: var(--cn-surface); font-weight: 600; }
.submissions :disabled { cursor: not-allowed; }
.submissions .btn { border-radius: 8px; height: 40px; font-size: 14px; }
.fields, .portal-choice {
  display: grid;
  gap: 16px 24px;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  padding: 0;
  margin: 0;
  border: 0;
  min-width: 0;
}
.fields > *, .portal-choice > * { min-width: 0; }
.wide { grid-column: 1 / -1; }
.portal-choice { align-items: center; }
.portal-choice p, .report p { font-size: 13px; }
.submissions label { display: flex; justify-content: space-between; margin-bottom: 6px; font-weight: 500; }
.submissions input, .submissions select, .submissions textarea {
  display: block;
  width: 100%;
  min-width: 0;
  min-height: 42px;
  font: inherit;
  color: var(--cn-ink);
  background: var(--cn-surface);
  border: 1px solid var(--cn-hairline);
  border-radius: 8px;
  padding: 8px 12px;
}
.submissions input[type="file"] { font-size: 13px; padding: 7px; }
.submissions input::file-selector-button {
  border: 0;
  padding: 4px 10px;
  margin-right: 8px;
  background: var(--cn-surface-subtle);
  color: var(--cn-ink);
  border-radius: 6px;
  cursor: pointer;
}
.submissions :is(input, select, textarea):focus {
  border-color: var(--cn-accent);
  box-shadow: 0 0 0 3px var(--cn-accent-tint);
}
.import-fields { grid-template-columns: minmax(0, 2fr) minmax(0, 3fr); }
.source { align-content: start; }
.report { gap: 8px; }
.preview { margin: 0; padding: 0; max-height: 440px; overflow-y: auto; }
.preview li { list-style: none; border-top: 1px solid var(--cn-hairline-soft); padding: 12px 0; }
.preview li > div { flex: 1 1 240px; min-width: 0; }
.submissions table { table-layout: fixed; }
.submissions th, .submissions td { background: transparent; padding: 14px 8px; border-color: var(--cn-hairline-soft); }
.submissions th { font-size: 12px; color: var(--cn-ink-muted); position: static; }
.submissions th:first-child { width: 36%; }
.submissions th:last-child { width: 15%; }
.submissions td small { margin-top: 4px; font-size: 12px; }
.submissions td .btn { height: 34px; font-size: 13px; }
.submissions td strong { font-size: 15px; }
.submissions tr:last-child td { border: 0; }
.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip-path: inset(50%);
}
@media (max-width: 800px) {
  .card { padding: 20px; }
  .fields, .portal-choice { grid-template-columns: minmax(0, 1fr); }
  .portal-choice { gap: 8px; }
  .submissions thead { position: absolute; clip-path: inset(50%); }
  .submissions :is(table, tbody, tr, td) { display: block; width: 100%; }
  .submissions tr { padding: 12px 0; border-top: 1px solid var(--cn-hairline-soft); }
  .submissions td { border: 0; padding: 4px 0; }
  .submissions td:empty { display: none; }
}
@media (max-width: 520px) {
  .card { padding: 16px; }
  .types { width: 100%; }
  .types button { font-size: 13px; padding: 8px 2px; }
  .submissions input, .submissions select, .submissions textarea { font-size: 16px; }
  .submissions .btn { min-height: 44px; }
}
</style>
