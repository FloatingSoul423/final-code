<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { accountApi, authApi } from '@/api'
import AsyncBlock from '@/components/AsyncBlock.vue'
import { describeError, useAsync } from '@/composables/useAsync'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const route = useRoute()
const router = useRouter()
const roleNames: Record<string, string> = { USER: '用户', REVIEWER: '审核员', PLATFORM_ADMIN: '平台管理员' }
const mustChange = computed(() => session.session?.mustChangePassword === true)
const currentInput = ref<HTMLInputElement>()
const passwords = ref({ current: '', next: '', confirm: '' })
const changing = ref(false)
const passwordError = ref('')
const passwordNote = ref('')
const mismatch = computed(() => passwords.value.confirm !== '' && passwords.value.next !== passwords.value.confirm)

function returnPath() {
  const target = route.query.redirect
  if (typeof target !== 'string' || !/^\/(?!\/)/.test(target) || target.includes('\\')) return '/portal'
  const destination = router.resolve(target)
  if (['login', 'register', 'not-found', 'portal-account'].includes(String(destination.name))) return '/portal'
  return destination.fullPath
}

async function changePassword() {
  if (changing.value || mismatch.value) return
  const required = mustChange.value
  changing.value = true
  passwordError.value = ''
  passwordNote.value = ''
  try {
    const result = await authApi.changePassword({
      currentPassword: passwords.value.current,
      newPassword: passwords.value.next,
    })
    passwords.value = { current: '', next: '', confirm: '' }
    passwordNote.value = String(result.note ?? '口令已修改。')
    // 改密会更新 authVersion，只有新会话确认已清除标记后才返回原页面。
    await session.refresh()
    if (!session.authenticated) {
      await router.replace({ name: 'login', query: { redirect: required ? returnPath() : '/portal/account' } })
    } else if (required && !mustChange.value) {
      await router.replace(returnPath())
    }
  } catch (cause) {
    passwordError.value = describeError(cause).message
  } finally {
    changing.value = false
  }
}

const {
  data: emailStatus, loading: emailLoading, error: emailLoadError, run: loadEmail,
} = useAsync(accountApi.emailStatus)
const emailInput = ref('')
const emailCode = ref('')
const emailField = ref<HTMLInputElement>()
const emailAction = ref<'send' | 'verify' | 'unbind' | ''>('')
const emailError = ref('')
const emailNote = ref('')
const resendSeconds = ref(0)
let countdown: number | undefined

function clearEmailFeedback() {
  emailCode.value = ''
  emailError.value = ''
  emailNote.value = ''
}

async function updateEmail(action: 'send' | 'verify' | 'unbind') {
  if (emailAction.value || (action === 'send' && resendSeconds.value > 0)) return
  if (action !== 'unbind' && !emailField.value?.reportValidity()) return
  emailAction.value = action
  emailError.value = ''
  emailNote.value = ''
  try {
    if (action === 'send') {
      const dispatched = await accountApi.requestEmailCode(emailInput.value.trim())
      if (!emailField.value) return
      emailCode.value = ''
      emailNote.value = dispatched.note
      // 服务端按账号限制每 60 秒请求一次，换邮箱也不能跳过倒计时。
      const until = Date.now() + 60_000
      resendSeconds.value = 60
      countdown = window.setInterval(() => {
        resendSeconds.value = Math.max(0, Math.ceil((until - Date.now()) / 1000))
        if (!resendSeconds.value) window.clearInterval(countdown)
      }, 1000)
    } else {
      emailStatus.value = action === 'verify'
        ? await accountApi.verifyEmail(emailInput.value.trim(), emailCode.value.trim())
        : await accountApi.unbindEmail()
      emailInput.value = ''
      emailCode.value = ''
      emailNote.value = action === 'verify' ? '通知邮箱已绑定。' : '邮箱已解绑，审核结果仍会发送到站内通知。'
    }
  } catch (cause) {
    emailError.value = describeError(cause).message
  } finally {
    emailAction.value = ''
  }
}

onUnmounted(() => window.clearInterval(countdown))

const exporting = ref(false)
const exportError = ref('')
const exportNote = ref('')

async function downloadExport() {
  if (exporting.value) return
  exporting.value = true
  exportError.value = ''
  exportNote.value = ''
  try {
    const { data } = await accountApi.exportAccountData()
    const link = document.createElement('a')
    link.href = URL.createObjectURL(data)
    link.download = 'account-export-' + new Date().toISOString().slice(0, 10) + '.json'
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(link.href), 1000)
    exportNote.value = '已开始下载。文件包含个人信息，请妥善保管。'
  } catch (cause) {
    exportError.value = describeError(cause).message
  } finally {
    exporting.value = false
  }
}

const {
  data: closure, loading: closureLoading, error: closureLoadError, run: loadClosure,
} = useAsync(accountApi.closureStatus)
const closureDialog = ref<HTMLDialogElement>()
const closureReason = ref('')
const closureConfirm = ref('')
const closureBusy = ref(false)
const closureError = ref('')
const closureNote = ref('')

function openConfirmation() {
  if (!closure.value || closure.value.open || !closureReason.value.trim() || closureBusy.value) return
  closureConfirm.value = ''
  closureError.value = ''
  closureNote.value = ''
  closureDialog.value?.showModal()
}

async function requestClosure() {
  if (closureBusy.value || closureConfirm.value.trim() !== '注销' || !closureDialog.value?.open) return
  closureBusy.value = true
  closureError.value = ''
  try {
    const result = await accountApi.requestClosure(closureReason.value.trim())
    closure.value = { open: true, id: result.id, effectiveAt: result.effectiveAt }
    closureReason.value = ''
    closureDialog.value?.close()
    closureNote.value = '已登记注销申请。'
  } catch (cause) {
    closureError.value = describeError(cause).message
  } finally {
    closureBusy.value = false
  }
}

async function cancelClosure() {
  if (!closure.value?.id || closureBusy.value) return
  closureBusy.value = true
  closureError.value = ''
  closureNote.value = ''
  try {
    await accountApi.cancelClosure(closure.value.id)
    closure.value = { open: false }
    closureNote.value = '注销申请已撤销，账号保持可用。'
  } catch (cause) {
    closureError.value = describeError(cause).message
  } finally {
    closureBusy.value = false
  }
}

function dateLabel(iso?: string | null) {
  return iso ? new Date(iso).toLocaleString('zh-CN') : '时间未知'
}

onMounted(() => {
  if (mustChange.value) {
    currentInput.value?.focus()
  } else {
    loadEmail()
    loadClosure()
  }
})
</script>

<template>
  <div class="account">
    <header>
      <h1>账号设置</h1>
      <div class="identity">
        <strong>{{ session.session?.displayName }}</strong>
        <span>{{ session.session?.username }}</span>
        <span v-for="role in session.session?.roles" :key="role" class="role">{{ roleNames[role] || role }}</span>
      </div>
    </header>

    <section class="setting" aria-labelledby="password-title">
      <div class="intro">
        <h2 id="password-title">{{ mustChange ? '设置新口令' : '修改口令' }}</h2>
        <p v-if="mustChange" class="attention" role="alert">
          你正在使用管理员重置的临时口令。请先修改口令，再继续访问。
        </p>
        <p>修改后，其他设备需要重新登录。</p>
        <p v-if="!mustChange">忘记口令时，请联系管理员重置。通知邮箱仅用于接收审核回执。</p>
      </div>
      <form class="stack" @submit.prevent="changePassword" @input="passwordError = ''; passwordNote = ''">
        <div>
          <label for="pwd-current">{{ mustChange ? '当前口令（临时口令）' : '当前口令' }}</label>
          <input id="pwd-current" ref="currentInput" v-model="passwords.current" type="password"
            autocomplete="current-password" required :disabled="changing" />
        </div>
        <div>
          <label for="pwd-new">新口令</label>
          <input id="pwd-new" v-model="passwords.next" type="password" autocomplete="new-password"
            required minlength="10" maxlength="128" aria-describedby="pwd-hint" :disabled="changing" />
          <small id="pwd-hint">10 至 128 位，须同时包含字母和数字。</small>
        </div>
        <div>
          <label for="pwd-confirm">再次输入新口令</label>
          <input id="pwd-confirm" v-model="passwords.confirm" type="password" autocomplete="new-password"
            required maxlength="128" :aria-invalid="mismatch" :aria-describedby="mismatch ? 'pwd-mismatch' : undefined"
            :disabled="changing" />
          <small v-if="mismatch" id="pwd-mismatch" role="alert">两次输入的新口令不一致。</small>
        </div>
        <p v-if="passwordError" role="alert">{{ passwordError }}</p>
        <p v-if="passwordNote" role="status">{{ passwordNote }}</p>
        <button id="pwd-submit" class="btn primary" type="submit"
          :disabled="changing || mismatch || !passwords.current || !passwords.next || !passwords.confirm">
          {{ changing ? '正在修改…' : mustChange ? '修改口令并继续' : '修改口令' }}
        </button>
      </form>
    </section>

    <template v-if="!mustChange">
      <section class="setting" aria-labelledby="email-title">
        <div class="intro">
          <h2 id="email-title">通知邮箱绑定</h2>
          <p>验证邮箱后，可通过邮件接收门户认领审核结果。站内通知始终保留。</p>
          <p v-if="emailStatus && !emailStatus.smtpEnabled" class="attention">
            当前环境未开启邮件外发，验证码和审核回执只会进入队列。
          </p>
        </div>
        <AsyncBlock :loading="emailLoading" :error="emailLoadError" @retry="loadEmail()">
          <div v-if="emailStatus?.verified" class="stack">
            <div>
              <span class="badge ok">已验证</span>
              <strong class="address">{{ emailStatus.email }}</strong>
              <small>验证于 {{ dateLabel(emailStatus.verifiedAt) }}</small>
            </div>
            <button type="button" class="btn" :disabled="!!emailAction" @click="updateEmail('unbind')">
              {{ emailAction === 'unbind' ? '正在解绑…' : '解绑邮箱' }}
            </button>
          </div>
          <form v-else class="stack" @submit.prevent="updateEmail('verify')">
            <div>
              <label for="bind-email">通知邮箱</label>
              <input id="bind-email" ref="emailField" v-model="emailInput" type="email" autocomplete="email"
                required maxlength="254" placeholder="name@example.edu.cn" :disabled="!!emailAction"
                @input="clearEmailFeedback" />
            </div>
            <div>
              <label for="bind-email-code">6 位验证码</label>
              <div class="actions">
                <input id="bind-email-code" v-model="emailCode" type="text" inputmode="numeric"
                  autocomplete="one-time-code" maxlength="6" pattern="[0-9]{6}" required @input="emailError = ''"
                  placeholder="输入 6 位数字" :disabled="!!emailAction" />
                <button id="bind-email-request" type="button" class="btn" :disabled="!!emailAction || !emailInput.trim() || resendSeconds > 0"
                  @click="updateEmail('send')">
                  {{ emailAction === 'send' ? '正在请求…' : resendSeconds ? resendSeconds + ' 秒后可重发' : '获取 6 位验证码' }}
                </button>
              </div>
            </div>
            <button id="bind-email-submit" class="btn primary" type="submit"
              :disabled="!!emailAction || !emailInput.trim() || !/^[0-9]{6}$/.test(emailCode)">
              {{ emailAction === 'verify' ? '正在验证…' : '验证并绑定邮箱' }}
            </button>
          </form>
          <p v-if="emailError" role="alert">{{ emailError }}</p>
          <p v-if="emailNote" role="status">{{ emailNote }}</p>
        </AsyncBlock>
      </section>

      <section class="setting" aria-labelledby="export-title">
        <div class="intro">
          <h2 id="export-title">导出我的数据</h2>
          <p>下载 JSON 文件，查看账号、门户授权、参与关系、提交和通知记录。</p>
        </div>
        <div class="stack">
          <p>最多包含 500 条通知，提交、认领和变更记录各 100 条。文件不含密码、会话或认领证明原件。</p>
          <button type="button" class="btn" :disabled="exporting" @click="downloadExport">
            {{ exporting ? '正在生成…' : '下载数据文件' }}
          </button>
          <p v-if="exportError" role="alert">{{ exportError }}</p>
          <p v-if="exportNote" role="status">{{ exportNote }}</p>
        </div>
      </section>

      <section class="setting" aria-labelledby="closure-title">
        <div class="intro">
          <h2 id="closure-title">注销账号</h2>
          <p>提交申请后有 7 天冷静期，期间可以撤销。注销生效后，账号将停用，所有登录会话都会失效。</p>
          <p>已产生的成果、认领、提交与审计记录仍会保留。</p>
        </div>
        <AsyncBlock :loading="closureLoading" :error="closureLoadError" @retry="loadClosure()">
          <div v-if="closure?.open" class="stack">
            <p><strong>注销申请待处理</strong><br />冷静期结束时间为 {{ dateLabel(closure.effectiveAt) }}。</p>
            <button class="btn" type="button" :disabled="closureBusy" @click="cancelClosure">
              {{ closureBusy ? '正在撤销…' : '撤销注销申请' }}
            </button>
            <p v-if="closureError" role="alert">{{ closureError }}</p>
          </div>
          <form v-else class="stack" @submit.prevent="openConfirmation">
            <div>
              <label for="closure-reason">注销理由（必填）</label>
              <textarea id="closure-reason" v-model="closureReason" maxlength="500" required rows="3" />
              <small>仅用于处理申请，请勿填写口令或验证码。</small>
            </div>
            <button id="closure-open" class="btn danger" type="submit" aria-haspopup="dialog"
              :disabled="closureBusy || !closureReason.trim()">申请注销账号</button>
          </form>
          <p v-if="closureNote" role="status">{{ closureNote }}</p>
        </AsyncBlock>
      </section>

      <dialog id="closure-dialog" ref="closureDialog" aria-labelledby="confirmation-title"
        aria-describedby="confirmation-warning" @cancel="closureBusy && $event.preventDefault()">
        <form class="stack" @submit.prevent="requestClosure">
          <h2 id="confirmation-title">确认申请注销账号？</h2>
          <p id="confirmation-warning">
            你正在申请注销 <strong>{{ session.session?.username }}</strong>。7 天冷静期结束后，账号可能被永久停用，已有业务记录将保留。
          </p>
          <div>
            <label for="closure-confirm">输入「注销」确认</label>
            <input id="closure-confirm" v-model="closureConfirm" type="text" maxlength="4" required
              autocomplete="off" autofocus :disabled="closureBusy" />
          </div>
          <p v-if="closureError" role="alert">{{ closureError }}</p>
          <div class="actions">
            <button id="closure-dismiss" class="btn" type="button" :disabled="closureBusy" @click="closureDialog?.close()">取消</button>
            <button id="closure-submit" class="btn danger" type="submit" :disabled="closureBusy || closureConfirm.trim() !== '注销'">
              {{ closureBusy ? '提交中…' : '提交注销申请' }}
            </button>
          </div>
        </form>
      </dialog>
    </template>
  </div>
</template>

<style scoped>
.account {
  max-width: 960px;
  margin: 0 auto;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 20px;
  overflow-wrap: anywhere;
  color: var(--cn-ink);
}
.account h1 {
  margin-bottom: 8px;
  font: 600 26px/1.35 'Newsreader', Georgia, 'Noto Serif SC', 'Microsoft YaHei UI', sans-serif;
}
.account h2 { margin: 0; font-size: 18px; }
.identity, .actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; }
.identity, .account p, .account small { color: var(--cn-ink-muted); }
.identity strong, .account p strong { color: var(--cn-ink); }
.role {
  background: var(--cn-surface-subtle);
  font-size: 12px;
  padding: 2px 9px;
  border-radius: 999px;
}
.setting, dialog {
  background: var(--cn-surface);
  border: 1px solid var(--cn-hairline);
  padding: 24px;
  border-radius: 12px;
}
.setting {
  display: grid;
  grid-template-columns: minmax(0, 2fr) minmax(0, 3fr);
  align-items: start;
  gap: 24px 40px;
}
.setting > *, .stack > *, .account header { min-width: 0; }
.account p { margin: 0; font-size: 14px; line-height: 1.65; }
.intro p, .account p[role] { margin-top: 8px; }
.stack { display: grid; gap: 16px; }
.stack p[role] { margin: 0; }
.stack > button { justify-self: start; }
.account label { display: block; font-size: 14px; font-weight: 500; margin-bottom: 6px; }
.account small { display: block; margin-top: 6px; font-size: 13px; }
.account input, .account textarea {
  width: 100%;
  min-width: 0;
  padding: 8px 12px;
  border: 1px solid var(--cn-hairline);
  border-radius: 8px;
  color: var(--cn-ink);
  font: inherit;
}
.account input { height: 42px; }
.account :is(input, textarea):focus {
  border-color: var(--cn-accent);
  box-shadow: 0 0 0 3px var(--cn-accent-tint);
}
.account [aria-invalid="true"] { border-color: var(--cn-negative); }
.account [role="alert"] { color: var(--cn-negative); }
.account [role="status"] { color: var(--cn-positive); }
.account .attention { color: var(--cn-warn); }
.account .btn { border-radius: 8px; height: 40px; font-size: 14px; }
.address { margin-left: 8px; }
#bind-email-code { flex: 1 1 130px; }
dialog {
  width: min(440px, calc(100vw - 32px));
  color: var(--cn-ink);
  border-radius: 16px;
  margin: auto;
}
dialog::backdrop { background: rgb(11 40 51 / 38%); }
dialog .actions { justify-content: flex-end; }
@media (max-width: 800px) {
  .setting { grid-template-columns: minmax(0, 1fr); gap: 16px; padding: 20px; }
  .account { gap: 16px; }
}
@media (max-width: 480px) {
  .account input, .account textarea { font-size: 16px; }
  .account .btn { min-height: 44px; }
  .setting, dialog { padding: 16px; }
}
</style>
