<script setup lang="ts">
import { computed, ref } from 'vue'
import CnIcon from './CnIcon.vue'
import SearchSuggest from './SearchSuggest.vue'

type SearchMode = 'achievements' | 'scholars' | 'indexed'

const props = withDefaults(
  defineProps<{
    dataNature?: string
    modes?: SearchMode[]
    placeholder?: string
    disabled?: boolean
    allowYears?: boolean
  }>(),
  {
    modes: () => ['achievements', 'indexed', 'scholars'],
    allowYears: true,
  },
)

const keyword = defineModel<string>({ required: true })
const mode = defineModel<SearchMode>('mode', { default: 'achievements' })
const yearFrom = defineModel<string>('yearFrom', { default: '' })
const yearTo = defineModel<string>('yearTo', { default: '' })
const emit = defineEmits<{
  submit: []
  pick: [payload: { kind: 'achievement' | 'scholar'; id: string }]
}>()

const choices = {
  achievements: { label: '成果检索', icon: 'search', placeholder: '输入题名、作者、摘要或 DOI' },
  indexed: { label: '全文与语义', icon: 'spark', placeholder: '输入论文主题或全文关键词' },
  scholars: { label: '找学者', icon: 'user', placeholder: '输入学者姓名' },
} satisfies Record<SearchMode, { label: string; icon: string; placeholder: string }>

const yearsOpen = ref(false)
const badYears = computed(
  () => props.allowYears && mode.value !== 'scholars' && Boolean(yearFrom.value && yearTo.value)
    && Number(yearFrom.value) > Number(yearTo.value),
)

function submit() {
  if (!props.disabled && !badYears.value) emit('submit')
}

function editYear(which: 'from' | 'to', event: Event) {
  const value = (event.target as HTMLInputElement).value
  if (which === 'from') yearFrom.value = value
  else yearTo.value = value
}
</script>

<template>
  <form class="cn-composer" role="search" aria-label="学术检索" @submit.prevent="submit">
    <div class="cn-composer-input">
      <SearchSuggest
        v-model="keyword"
        hide-button
        primary
        :suggest-kind="mode === 'indexed' ? 'none' : mode === 'scholars' ? 'scholar' : 'achievement'"
        :data-nature="dataNature"
        :aria-label="choices[mode].label + '关键词'"
        :placeholder="placeholder || choices[mode].placeholder"
        @submit="submit"
        @pick="emit('pick', $event)"
      />
      <kbd class="cn-kbd" aria-hidden="true">/</kbd>
    </div>
    <div class="cn-composer-toolbar">
      <div class="cn-composer-options" aria-label="检索条件">
        <button
          v-for="choice in modes"
          :key="choice"
          class="cn-pill"
          :class="{ active: choice === mode }"
          :aria-pressed="choice === mode"
          type="button"
          @click="mode = choice"
        >
          <CnIcon :name="choices[choice].icon" :size="15" />{{ choices[choice].label }}
        </button>
        <button
          v-if="allowYears && mode !== 'scholars'"
          class="cn-pill"
          :class="{ active: yearFrom || yearTo }"
          :aria-expanded="yearsOpen"
          type="button"
          @click="yearsOpen = !yearsOpen"
        >
          <CnIcon name="calendar" :size="15" />
          <template v-if="yearFrom || yearTo">{{ yearFrom || '不限' }}–{{ yearTo || '不限' }}</template>
          <template v-else>年份</template>
        </button>
        <slot name="controls" />
      </div>
      <button class="cn-composer-submit" type="submit" :disabled="disabled || badYears" aria-label="检索">
        <CnIcon name="arrow-up" :size="19" />
      </button>
    </div>
    <div v-if="allowYears && mode !== 'scholars' && yearsOpen" class="cn-composer-years">
      <label>起始年份 <input :value="yearFrom" type="number" inputmode="numeric" @input="editYear('from', $event)" /></label>
      <label>截止年份 <input :value="yearTo" type="number" inputmode="numeric" @input="editYear('to', $event)" /></label>
    </div>
    <p v-if="badYears" class="cn-composer-error" role="status">起始年份应早于或等于截止年份。</p>
  </form>
</template>
