<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { accountApi } from '@/api'
import { describeError, useAsync } from '@/composables/useAsync'
import AsyncBlock from '@/components/AsyncBlock.vue'
import NatureBadge from '@/components/NatureBadge.vue'

const stateLabels: Record<string, string> = {
  AUTO: '自动关联',
  SELF_CONFIRMED: '本人已确认',
  PENDING_VERIFY: '待核验',
  DISPUTED: '争议中',
  EXCLUDED: '已排除',
}
const stateStyles: Record<string, string> = {
  AUTO: 'cn-badge--accent',
  SELF_CONFIRMED: 'cn-badge--ok',
  PENDING_VERIFY: 'cn-badge--warn',
  DISPUTED: 'cn-badge--danger',
}

const route = useRoute()
const selected = ref('')
const filter = ref('')
const portals = useAsync(accountApi.myPortals, [])
const portalOptions = computed(() => (portals.data.value ?? []).map(row => String(row.scholarId)))
const rows = useAsync(() => accountApi.contributions(selected.value), [])
const contributions = computed(() => (rows.data.value ?? []).map(row => ({
  id: String(row.contributionId),
  state: String(row.relationState),
  // 资格由服务端判定，尤其不能让本人恢复已排除的关系。
  actions: Array.isArray(row.availableActions) ? row.availableActions.map(String) : [],
  title: String(row.title || row.achievementId),
  achievementId: String(row.achievementId),
  typeLabel: String(row.achievementTypeLabel || row.achievementType || '成果'),
  year: row.publicationYear,
  role: row.role,
  authorOrder: row.authorOrder,
  nature: String(row.dataNature ?? ''),
  note: row.stateNote,
})))
const visible = computed(() => contributions.value.filter(row => !filter.value || filter.value === row.state))
const busy = ref('')
const disputeTarget = ref('')
const reason = ref('')
const feedbackId = ref('')
const error = ref('')
const note = ref('')
const exporting = ref(false)
const exportError = ref('')
const locked = computed(() => !!busy.value || exporting.value || portals.loading.value || rows.loading.value)

function editDispute(id = '') {
  disputeTarget.value = id
  reason.value = error.value = note.value = feedbackId.value = ''
}

async function changePortal() {
  filter.value = exportError.value = ''
  editDispute()
  if (selected.value) await rows.run()
}

async function loadPortals() {
  if (locked.value) return
  const requested = selected.value || String(route.query.scholarId ?? '')
  await portals.run()
  selected.value = portalOptions.value.includes(requested) ? requested : portalOptions.value[0] ?? ''
  await changePortal()
}
onMounted(loadPortals)

async function act(action: 'CONFIRM' | 'DISPUTE' | 'WITHDRAW_DISPUTE', id: string) {
  const row = contributions.value.find(row => row.id === id)
  if (locked.value || !row?.actions.includes(action)) return
  feedbackId.value = id
  error.value = note.value = ''
  const text = reason.value.trim()
  if (action === 'DISPUTE' && (disputeTarget.value !== id || text.length < 4)) {
    error.value = '请至少填写 4 个字，说明署名或归属有误的原因。'
    return
  }
  busy.value = id
  try {
    let result
    if (action === 'CONFIRM') result = await accountApi.confirmContribution(id)
    else if (action === 'DISPUTE') result = await accountApi.disputeContribution(id, text)
    else result = await accountApi.withdrawDispute(id)
    disputeTarget.value = reason.value = ''
    note.value = String(result.note ?? '操作已提交。')
    // 提交后重新读取可用操作及状态。若变更后不再匹配筛选条件，仍保留本次反馈。
    await rows.run({ silent: true })
  } catch (cause) {
    const { message, code } = describeError(cause)
    error.value = code ? message + '（' + code + '）' : message
  } finally {
    busy.value = ''
  }
}

async function exportCsv() {
  if (!selected.value || locked.value) return
  exporting.value = true
  exportError.value = ''
  try {
    const envelope = await accountApi.exportContributionsCsv(selected.value)
    const link = document.createElement('a')
    link.href = URL.createObjectURL(envelope.data)
    link.download = 'my-contributions-' + selected.value + '-' + new Date().toISOString().slice(0, 10) + '.csv'
    document.body.appendChild(link)
    link.click()
    link.remove()
    URL.revokeObjectURL(link.href)
  } catch (cause) {
    exportError.value = describeError(cause).message
  } finally {
    exporting.value = false
  }
}
</script>

<template>
  <div class="workspace">
    <header class="spread">
      <div>
        <h1>我的成果</h1>
        <p>核对本人署名。发现错误归属时，可提出异议并申请排除该关系。</p>
      </div>
      <button class="cn-btn-outline" :disabled="locked" @click="loadPortals">刷新</button>
    </header>

    <section class="cn-panel">
      <h2>选择门户</h2>
      <AsyncBlock :loading="portals.loading.value" :error="portals.error.value" :error-code="portals.errorCode.value"
        :empty="!portalOptions.length" empty-text="当前账号还没有生效的学者门户。认领审核通过后即可在这里核对署名。" @retry="loadPortals">
        <div class="spread">
          <div class="portal-picker">
            <label for="portal-pick">已授权学者</label>
            <select id="portal-pick" v-model="selected" :disabled="locked" @change="changePortal">
              <option v-for="id in portalOptions" :key="id" :value="id">{{ id }}</option>
            </select>
          </div>
          <div class="actions">
            <RouterLink v-if="selected" class="cn-btn-outline" :to="{ name: 'scholar', params: { id: selected } }">查看档案</RouterLink>
            <button class="cn-btn-primary" :disabled="locked" @click="exportCsv">
              <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor"
                stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M12 3v12m-5-5 5 5 5-5M4 16v4h16v-4" />
              </svg>
              {{ exporting ? '导出中…' : '导出 CSV' }}
            </button>
          </div>
        </div>
        <p>导出包含该门户下全部参与关系，不受页面筛选限制。待核验、争议和已排除的记录不计入确定合作。</p>
        <p v-if="exportError" class="error" role="alert">{{ exportError }}</p>
      </AsyncBlock>
      <div v-if="!portals.loading.value && !portals.error.value && !portalOptions.length" class="empty-action">
        <RouterLink class="cn-btn-primary" to="/portal">前往认领学者档案</RouterLink>
      </div>
    </section>

    <section v-if="selected && !portals.loading.value" id="contribution-list" class="cn-panel" :data-portal-id="selected">
      <div class="spread">
        <h2>参与关系</h2>
        <div class="actions" v-if="contributions.length">
          <label for="relation-filter">关系状态</label>
          <select id="relation-filter" v-model="filter" :disabled="locked" @change="editDispute()">
            <option value="">全部（{{ contributions.length }}）</option>
            <option v-for="(label, state) in stateLabels" :key="state" :value="state">{{ label }}</option>
          </select>
        </div>
      </div>
      <p>确认或提出异议会更新关系状态，原始署名始终保留。页面最多展示 50 条。</p>
      <p v-if="note && !visible.some(row => row.id === feedbackId)" class="success" role="status">{{ note }}</p>
      <AsyncBlock :loading="rows.loading.value" :error="rows.error.value" :error-code="rows.errorCode.value"
        :empty="!visible.length" :empty-text="filter ? '当前列表中没有符合该状态的记录。' : '该学者名下暂时没有参与关系。'" @retry="rows.run()">
        <article v-for="row in visible" :key="row.id" :data-contribution-id="row.id" :data-actions="row.actions.join(',')">
          <div class="spread">
            <h3>
              <RouterLink :to="{ name: 'achievement', params: { id: row.achievementId } }">{{ row.title }}</RouterLink>
            </h3>
            <span class="cn-badge" :class="stateStyles[row.state]">{{ stateLabels[row.state] || row.state }}</span>
          </div>
          <div class="metadata">
            <NatureBadge v-if="row.nature" :nature="row.nature" />
            <span>{{ row.typeLabel }}</span>
            <span>{{ row.year || '年份未知' }}</span>
            <span v-if="row.role">{{ row.role }}</span>
            <span v-if="row.authorOrder">署名顺序 {{ row.authorOrder }}</span>
          </div>
          <p v-if="row.note">{{ row.note }}</p>
          <div v-if="row.actions.length" class="actions controls">
            <button v-if="row.actions.includes('CONFIRM')" class="cn-btn-primary" data-action="CONFIRM"
              :disabled="locked" @click="act('CONFIRM', row.id)">确认是我的成果</button>
            <button v-if="row.actions.includes('DISPUTE')" class="cn-btn-outline" data-action="DISPUTE"
              :aria-expanded="disputeTarget === row.id" :disabled="locked"
              @click="editDispute(disputeTarget === row.id ? '' : row.id)">
              {{ disputeTarget === row.id ? '取消异议' : '提出异议' }}
            </button>
            <button v-if="row.actions.includes('WITHDRAW_DISPUTE')" class="cn-btn-outline" data-action="WITHDRAW_DISPUTE"
              :disabled="locked" @click="act('WITHDRAW_DISPUTE', row.id)">撤回异议</button>
          </div>
          <form v-if="disputeTarget === row.id && row.actions.includes('DISPUTE')" @submit.prevent="act('DISPUTE', row.id)">
            <label :for="'reason-' + row.id">异议依据</label>
            <p :id="'instructions-' + row.id">请说明署名、机构或成果归属的问题，至少 4 个字。审核人员将核对来源并裁决是否排除。</p>
            <textarea :id="'reason-' + row.id" v-model="reason" :disabled="locked" :aria-describedby="'instructions-' + row.id"
              :aria-invalid="feedbackId === row.id && !!error" rows="3" placeholder="例如，论文署名与我同名，但机构和研究方向不符。" />
            <button class="cn-btn-primary" :disabled="locked" type="submit">{{ busy === row.id ? '提交中…' : '提交异议' }}</button>
          </form>
          <p v-if="feedbackId === row.id && error" class="error" role="alert">{{ error }}</p>
          <p v-if="feedbackId === row.id && note" class="success" role="status">{{ note }}</p>
        </article>
      </AsyncBlock>
    </section>
  </div>
</template>

<style scoped>
.workspace { display: grid; grid-template-columns: minmax(0, 1fr); gap: 20px; overflow-wrap: anywhere; }
.workspace h1, .workspace h3 { margin: 0; font: 600 26px/1.35 'Newsreader', Georgia, 'Noto Serif SC', 'Microsoft YaHei UI', sans-serif; }
.workspace h2 { font-size: 18px; margin: 0; }
.workspace h3 { flex: 1 1 65%; font-size: 18px; line-height: 1.5; }
.workspace h3 a { color: var(--cn-ink); }
.workspace h3 a:hover { color: var(--cn-accent); }
.workspace p, .metadata { color: var(--cn-ink-muted); margin: 7px 0 0; font-size: 13px; }
.workspace .cn-panel { padding: clamp(16px, 2.5vw, 24px); margin: 0; min-width: 0; }
.spread, .actions, .metadata, .portal-picker { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.spread { justify-content: space-between; gap: 14px; }
.spread > * { min-width: 0; }
.portal-picker { flex: 1 1 260px; }
.workspace label { font-size: 13px; font-weight: 600; }
.workspace select { width: auto; min-width: 0; height: 36px; border-radius: 8px; }
.portal-picker select { flex: 1 1 180px; max-width: 420px; }
.workspace form textarea, .workspace select:not(:focus) { border-color: var(--cn-hairline); }
.workspace article { border-top: 1px solid var(--cn-hairline-soft); padding-top: 20px; margin-top: 20px; }
.workspace form { padding: 16px; border-radius: 10px; background: var(--cn-surface-subtle); }
.workspace form textarea { display: block; border-radius: 8px; margin: 12px 0; padding: 10px 12px; }
.workspace h2 + div, .workspace form, .controls, .empty-action { margin-top: 14px; }
.empty-action { text-align: center; }
.workspace .error { color: var(--cn-negative); }
.workspace .success { color: var(--cn-positive); }
@media (max-width: 550px) {
  .workspace h3 { flex-basis: 100%; }
  .portal-picker select { max-width: 100%; }
}
</style>
