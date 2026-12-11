<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{
  page: number
  size: number
  total: number
  maxOffset?: number
  disabled?: boolean
}>()
const emit = defineEmits<{ (e: 'change', page: number): void }>()

// maxOffset 是允许请求的最大起始偏移量，0 表示只可查看第一页。
const atLimit = computed(() => props.maxOffset != null && props.page * props.size > props.maxOffset)
const hasNext = computed(() => props.size > 0 && props.page * props.size < props.total && !atLimit.value)

function go(direction: -1 | 1) {
  if (props.disabled || (direction < 0 ? props.page <= 1 : !hasNext.value)) return
  emit('change', props.page + direction)
}
</script>

<template>
  <nav class="pager" aria-label="分页">
    <button class="btn small" type="button" :disabled="page <= 1 || disabled" @click="go(-1)">
      <svg viewBox="0 0 20 20" aria-hidden="true"><path d="m12 5-5 5 5 5" /></svg>
      上一页
    </button>
    <span class="page-info" aria-live="polite">第 {{ page }} 页 · 每页 {{ size }} 条 · 共 {{ total }} 条</span>
    <button class="btn small" type="button" :disabled="disabled || !hasNext" @click="go(1)">
      下一页
      <svg viewBox="0 0 20 20" aria-hidden="true"><path d="m8 5 5 5-5 5" /></svg>
    </button>
    <small v-if="atLimit && page * size < total">已到翻页上限，请缩小检索范围。</small>
  </nav>
</template>

<style scoped>
.pager { padding: 16px 8px; gap: 12px; background: transparent; border-top: 1px solid var(--cn-hairline-soft); }
.pager .btn { height: 36px; border: 1px solid var(--cn-hairline); border-radius: 8px; padding: 0 12px; gap: 4px; }
.pager svg { width: 16px; height: 16px; fill: none; stroke: currentColor; stroke-width: 1.5; stroke-linecap: round; stroke-linejoin: round; }
.pager .page-info, small { color: var(--cn-ink-muted); font-size: 13px; font-variant-numeric: tabular-nums; }
.pager small { flex-basis: 100%; text-align: center; }
@media (max-width: 540px) {
  .pager .page-info { order: -1; flex-basis: 100%; text-align: center; }
  .pager .btn { height: 42px; }
}
</style>
