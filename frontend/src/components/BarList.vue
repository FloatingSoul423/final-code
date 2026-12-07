<script setup lang="ts">
/**
 * 横向条形榜。
 *
 * 用于「按机构 / 领域 / 期刊」的排名。刻意不用饼图：这些项是多对多或可分多类的计数，
 * 饼图会被读成「占比合计 100%」，而实际上它们各自独立、合计可超过总量（领域尤其如此）。
 * 条形图不暗示合计关系。
 */
import { computed } from 'vue'
import { RouterLink } from 'vue-router'
import CnIcon from './CnIcon.vue'

const props = defineProps<{
  items: { label: string; value: number; hint?: string; to?: string }[]
  emptyText?: string
  max?: number
}>()

const ceiling = computed(() => {
  if (props.max) return props.max
  return Math.max(1, ...props.items.map((item) => item.value))
})
</script>

<template>
  <div v-if="items.length === 0" class="empty cn-chart-empty">
    <CnIcon name="activity" :size="21" />
    <span>{{ emptyText || '暂无可统计项。' }}</span>
  </div>
  <ul v-else class="cn-ranking">
    <li v-for="item in items" :key="item.to ?? item.label">
      <div class="cn-ranking-row">
        <RouterLink v-if="item.to" :to="item.to">{{ item.label }}</RouterLink>
        <span v-else>{{ item.label }}</span>
        <span class="cn-ranking-value">{{ item.value.toLocaleString() }}</span>
      </div>
      <div class="cn-ranking-track" aria-hidden="true">
        <span :style="{ width: (Math.min(item.value, ceiling) / ceiling) * 100 + '%' }"></span>
      </div>
      <div v-if="item.hint" class="tiny dim">{{ item.hint }}</div>
    </li>
  </ul>
</template>

<style scoped>
.cn-chart-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
}

.cn-ranking {
  display: grid;
  gap: 13px;
  list-style: none;
  padding: 0;
  margin: 0;
}

.cn-ranking-row {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  font-size: 13px;
  overflow-wrap: anywhere;
}

.cn-ranking-value {
  flex: none;
  font-variant-numeric: tabular-nums;
}

.cn-ranking-track {
  width: 100%;
  height: 5px;
  margin: 5px 0 3px;
  border-radius: 5px;
  background: var(--cn-hairline-soft);
}

.cn-ranking-track span {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: var(--cn-accent);
  opacity: 0.76;
}
</style>
