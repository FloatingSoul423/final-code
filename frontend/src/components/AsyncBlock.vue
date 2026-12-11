<script setup lang="ts">
// 传入 @retry 时仅刷新当前数据，旧页面保留手动整页重载入口。
defineProps<{
  loading: boolean
  error: string
  errorCode?: string
  empty?: boolean
  emptyText?: string
  onRetry?: () => void
}>()

function reloadPage() {
  window.location.reload()
}
</script>

<template>
  <div aria-live="polite" :aria-busy="loading">
    <div v-if="loading" class="loading skeleton" role="status">
      <span>正在读取…</span>
      <div v-for="i in 3" :key="i" aria-hidden="true"><i></i><i></i></div>
    </div>
    <div v-else-if="error" class="state notice danger">
      <svg viewBox="0 0 24 24" aria-hidden="true">
        <circle cx="12" cy="12" r="9" /><path d="M12 7v6m0 4h.01" />
      </svg>
      <strong>读取失败</strong>
      <span>{{ error }}</span>
      <code v-if="errorCode">错误码 {{ errorCode }}</code>
      <button class="btn" type="button" @click="onRetry ? onRetry() : reloadPage()">
        {{ onRetry ? '重试' : '重新加载页面' }}
      </button>
    </div>
    <div v-else-if="empty" class="state empty">
      <svg viewBox="0 0 24 24" aria-hidden="true">
        <path d="M3 13 6 5h12l3 8v6H3zM3 13h5l2 3h4l2-3h5" />
      </svg>
      <span>{{ emptyText || '没有符合条件的记录。' }}</span>
      <slot name="empty-action" />
    </div>
    <slot v-else />
  </div>
</template>

<style scoped>
.state, .skeleton { display: grid; gap: 10px; padding: 24px 16px; }
.state { justify-items: center; text-align: center; overflow-wrap: anywhere; font-size: 14px; }
.state svg { width: 32px; height: 32px; stroke: currentColor; stroke-width: 1.5; stroke-linecap: round; stroke-linejoin: round; fill: none; }
.state.empty { color: var(--cn-ink-muted); }
.empty svg { color: var(--cn-ink-subtle); }
.state.danger { margin: 12px; border: 1px solid var(--cn-hairline-soft); border-radius: 12px; }
.state code { font-size: 12px; }
.state button { border-radius: 8px; height: 36px; }
.skeleton { gap: 18px; }
.skeleton span { position: absolute; width: 1px; height: 1px; clip-path: inset(50%); overflow: hidden; }
.skeleton i { display: block; height: 12px; width: 55%; border-radius: 6px; background: var(--cn-surface-tonal); }
.skeleton i + i { width: 85%; margin-top: 8px; height: 9px; background: var(--cn-surface-subtle); }
.skeleton div:last-child i { width: 40%; }
@media (prefers-reduced-motion: no-preference) {
  .skeleton div { animation: pulse 1.4s ease-in-out infinite alternate; }
  @keyframes pulse { from { opacity: .5; } to { opacity: 1; } }
}
</style>
