<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute } from 'vue-router'
import { authApi } from '@/api'
import { describeError } from '@/composables/useAsync'

const route = useRoute()
const username = ref('')
const displayName = ref('')
const password = ref('')
const passwordAgain = ref('')
const attempted = ref(false)
const submitting = ref(false)
const done = ref(false)
const error = ref('')
const errorCode = ref('')
const login = computed(() => ({ name: 'login', query: { redirect: route.query.redirect } }))
const invalid = computed(() => ({
  username: username.value.trim().length < 3 ? '请输入 3 至 64 个字符的用户名。' : '',
  display: displayName.value.trim() ? '' : '请输入显示名。',
  password: password.value.length >= 10 && /\p{L}/u.test(password.value) && /\p{Nd}/u.test(password.value)
    ? '' : '密码至少 10 位，需包含字母和数字。',
  password2: !passwordAgain.value ? '请再次输入密码。'
    : passwordAgain.value !== password.value ? '两次输入的密码不一致。' : '',
}))

async function submit() {
  if (submitting.value) return
  attempted.value = true
  error.value = ''
  const firstError = Object.entries(invalid.value).find(([, message]) => message)
  if (firstError) {
    document.getElementById('reg-' + firstError[0])?.focus()
    return
  }
  submitting.value = true
  try {
    await authApi.register({
      username: username.value.trim(), displayName: displayName.value.trim(), password: password.value,
    })
    password.value = passwordAgain.value = ''
    done.value = true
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
  <section class="auth" aria-labelledby="register-title">
    <h1 id="register-title">{{ done ? '注册成功' : '注册账号' }}</h1>
    <template v-if="done">
      <p class="notice info" role="status">请使用新账号登录。登录后可在账号设置中验证邮箱。</p>
      <RouterLink class="btn primary" :to="login">去登录</RouterLink>
    </template>
    <template v-else>
      <p>使用用户名登录，显示名用于站内展示。</p>
      <form novalidate @submit.prevent="submit" @input="error = ''">
        <div>
          <label for="reg-username">用户名</label>
          <input id="reg-username" v-model="username" type="text" autocomplete="username" required
            maxlength="64" placeholder="3 至 64 个字符" :aria-invalid="attempted && !!invalid.username" aria-describedby="username-error" />
          <small v-if="attempted && invalid.username" id="username-error" role="alert">{{ invalid.username }}</small>
        </div>
        <div>
          <label for="reg-display">显示名</label>
          <input id="reg-display" v-model="displayName" type="text" autocomplete="nickname" required
            maxlength="64" :aria-invalid="attempted && !!invalid.display" aria-describedby="display-error" />
          <small v-if="attempted && invalid.display" id="display-error" role="alert">{{ invalid.display }}</small>
        </div>
        <div>
          <label for="reg-password">密码</label>
          <input id="reg-password" v-model="password" type="password" autocomplete="new-password" required
            maxlength="128" :aria-invalid="attempted && !!invalid.password" aria-describedby="password-hint" />
          <small id="password-hint" :class="{ invalid: attempted && invalid.password }">10 至 128 位，需包含字母和数字。</small>
        </div>
        <div>
          <label for="reg-password2">确认密码</label>
          <input id="reg-password2" v-model="passwordAgain" type="password" autocomplete="new-password" required
            maxlength="128" :aria-invalid="(attempted || !!passwordAgain) && !!invalid.password2" aria-describedby="repeat-error" />
          <small v-if="(attempted || passwordAgain) && invalid.password2" id="repeat-error" role="alert">{{ invalid.password2 }}</small>
        </div>
        <div v-if="error" class="notice danger" role="alert">
          {{ error }} <span v-if="errorCode" class="tiny mono">{{ errorCode }}</span>
        </div>
        <button class="btn primary" type="submit" :disabled="submitting">{{ submitting ? '正在提交…' : '注册' }}</button>
      </form>
      <footer>已有账号？<RouterLink :to="login">去登录</RouterLink></footer>
    </template>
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
