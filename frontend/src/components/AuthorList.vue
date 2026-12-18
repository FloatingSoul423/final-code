<script setup lang="ts">
/**
 * 多作者折叠展示组件。
 *
 * 面向 50+ 甚至 200+ 作者的大型合作论文（高能物理/生物医学）：默认只展开前 `defaultVisible` 位，
 * 避免撑爆版面与视觉扫描线；提供带 `aria-expanded` 的展开/收起按钮与截断总量说明。
 */
import { computed, ref, useId } from 'vue'
import CnIcon from './CnIcon.vue'

export interface AuthorItem {
  id: string
  label: string
  secondary?: string
  to?: string
}

const props = withDefaults(
  defineProps<{
    authors: AuthorItem[]
    totalCount?: number
    truncated?: boolean
    defaultVisible?: number
    clickable?: boolean
    emptyText?: string
  }>(),
  {
    defaultVisible: 12,
    clickable: true,
    emptyText: '来源未提供作者信息',
  },
)

const emit = defineEmits<{
  (e: 'select', author: AuthorItem): void
}>()

const expanded = ref(false)
const authorListId = `cn-authors-${useId()}`

const effectiveTotal = computed(() =>
  typeof props.totalCount === 'number' && props.totalCount >= props.authors.length
    ? props.totalCount
    : props.authors.length,
)

const hiddenCount = computed(() =>
  Math.max(0, props.authors.length - props.defaultVisible),
)

const visibleAuthors = computed(() =>
  expanded.value ? props.authors : props.authors.slice(0, props.defaultVisible),
)
</script>

<template>
  <div class="cn-author-list" data-testid="author-list">
    <div v-if="authors.length === 0" class="tiny faint">{{ emptyText }}</div>
    <template v-else>
      <div :id="authorListId" class="cn-author-chips">
        <template v-for="author in visibleAuthors" :key="author.id + ':' + author.label">
          <RouterLink
            v-if="author.to"
            :to="author.to"
            class="cn-author-chip"
            :title="author.secondary ? `${author.label} (${author.secondary})` : author.label"
          >
            <span>{{ author.label }}</span>
            <span v-if="author.secondary" class="cn-author-chip-sub mono">{{ author.secondary }}</span>
          </RouterLink>
          <button
            v-else-if="clickable"
            type="button"
            class="cn-author-chip"
            :title="`点击带入合作路径：${author.id}`"
            @click="emit('select', author)"
          >
            <span class="mono">{{ author.label }}</span>
          </button>
          <span v-else class="cn-author-chip static">
            <span>{{ author.label }}</span>
          </span>
        </template>
      </div>

      <div v-if="hiddenCount > 0 || truncated" class="cn-author-toggle-row">
        <button
          v-if="hiddenCount > 0"
          type="button"
          class="cn-btn-tonal small"
          :aria-expanded="expanded"
          :aria-controls="authorListId"
          data-testid="author-list-toggle"
          @click="expanded = !expanded"
        >
          <CnIcon :name="expanded ? 'chevron-left' : 'chevron-down'" :size="13" />
          {{
            expanded
              ? `收起作者列表（保留前 ${defaultVisible} 位）`
              : `展开其余 ${hiddenCount} 位作者（共 ${effectiveTotal} 位）`
          }}
        </button>
        <span v-if="truncated" class="tiny faint">
          已展示前 {{ authors.length }} 位（全量共 {{ effectiveTotal }} 位署名作者）
        </span>
      </div>
    </template>
  </div>
</template>
