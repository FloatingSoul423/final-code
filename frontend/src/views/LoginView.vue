<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useSessionStore } from '@/stores/session'
import { describeError } from '@/composables/useAsync'

const session = useSessionStore()
const route = useRoute()
const router = useRouter()
const username = ref('')
const password = ref('')
const submitting = ref(false)
const attempted = ref(false)
const error = ref('')
const errorCode = ref('')
const redirect = computed(() => {
  const path = route.query.redirect
  if (typeof path !== 'string' || !/^\/(?![\/\\])/.test(path)) return '/'
  const target = router.resolve(path)
  return ['login', 'register', 'not-found'].includes(String(target.name)) ? '/' : target.fullPath
})

async function submit() {
  if (submitting.value) return
  attempted.value = true
  error.value = ''
  if (!username.value.trim() || !password.value) {
    document.getElementById(username.value.trim() ? 'login-password' : 'login-username')?.focus()
    return
  }
  submitting.value = true
  try {
    await session.login(username.value.trim(), password.value)
    await router.replace(session.session?.mustChangePassword
      ? { name: 'portal-account', query: { redirect: redirect.value } }
      : redirect.value)
  } catch (cause) {
    const detail = describeError(cause)
    error.value = detail.message
    errorCode.value = detail.code
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <section class="auth" aria-labelledby="login-title">
    <h1 id="login-title">登录</h1>
    <p>登录后可管理学者档案、成果和收藏。</p>
    <form novalidate @submit.prevent="submit" @input="error = ''">
      <div>
        <label for="login-username">用户名</label>
        <input id="login-username" v-model="username" type="text" autocomplete="username"
          required maxlength="64" :aria-invalid="attempted && !username.trim()" aria-describedby="login-name-error" />
        <small v-if="attempted && !username.trim()" id="login-name-error" role="alert">请输入用户名。</small>
      </div>
      <div>
        <label for="login-password">密码</label>
        <input id="login-password" v-model="password" type="password" autocomplete="current-password"
          required maxlength="128" :aria-invalid="attempted && !password" aria-describedby="login-password-error" />
        <small v-if="attempted && !password" id="login-password-error" role="alert">请输入密码。</small>
      </div>
      <div v-if="error" class="notice danger" role="alert">
        {{ error }} <span v-if="errorCode" class="tiny mono">{{ errorCode }}</span>
      </div>
      <button class="btn primary" type="submit" :disabled="submitting">{{ submitting ? '正在登录…' : '登录' }}</button>
    </form>
    <footer>还没有账号？<RouterLink :to="{ name: 'register', query: { redirect: route.query.redirect } }">注册账号</RouterLink></footer>
  </section>
</template>

<style scoped>
.auth {
  max-width: 420px;
  margin: clamp(24px, 7vh, 72px) auto;
  padding: clamp(20px, 4vw, 32px);
  background: var(--cn-surface);
  border: 1px solid var(--cn-hairline);
  border-radius: 16px;
  overflow-wrap: anywhere;
}
.auth h1 { font-size: 26px; margin: 0 0 8px; }
.auth p, footer, small { color: var(--cn-ink-muted); font-size: 14px; }
.auth p { margin: 0 0 24px; }
form { display: grid; gap: 16px; }
label { display: block; margin-bottom: 6px; font-size: 14px; font-weight: 500; }
.auth input { height: 44px; padding: 8px 12px; font-size: 16px; border: 1px solid var(--cn-hairline); border-radius: 8px; }
.auth input:focus { border-color: var(--cn-accent); box-shadow: 0 0 0 3px var(--cn-accent-tint); }
.auth [aria-invalid=true] { border-color: var(--cn-negative); }
small { display: block; margin-top: 6px; font-size: 13px; }
small[role=alert], small.invalid { color: var(--cn-negative); }
.auth .btn { width: 100%; justify-content: center; height: 44px; font-size: 15px; border-radius: 8px; margin-top: 4px; }
footer { margin-top: 20px; text-align: center; }
footer a { color: var(--cn-accent); font-weight: 600; }
</style>
