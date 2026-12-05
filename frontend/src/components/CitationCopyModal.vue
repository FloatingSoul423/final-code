<script setup lang="ts">
/**
 * 论文引用格式切换与一键复制弹窗（BibTeX / RIS / GB/T 7714 / APA）。
 *
 * 严格支持键盘焦点管理：打开时聚焦复制/格式切换区，`Esc` 或点击遮罩关闭弹窗。
 */
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'

export interface CitationSourcePaper {
  id: string
  title: string
  authors?: string[]
  publicationYear?: number | null
  venue?: string | null
  doi?: string | null
  fullTextUrl?: string | null
}

type FormatKey = 'bibtex' | 'ris' | 'gb_t_7714' | 'apa'

const props = defineProps<{
  open: boolean
  paper: CitationSourcePaper | null
}>()

const emit = defineEmits<{
  (e: 'close'): void
}>()

const FORMATS: { key: FormatKey; label: string }[] = [
  { key: 'bibtex', label: 'BibTeX' },
  { key: 'ris', label: 'RIS' },
  { key: 'gb_t_7714', label: 'GB/T 7714' },
  { key: 'apa', label: 'APA' },
]

const activeFormat = ref<FormatKey>('bibtex')
const copied = ref(false)
const closeBtn = ref<HTMLButtonElement | null>(null)

function sanitizeKey(id: string): string {
  return id.replace(/[^a-zA-Z0-9_-]/g, '_').slice(0, 48) || 'cognitanexus_ref'
}

const citationText = computed(() => {
  const p = props.paper
  if (!p) return ''
  const year = p.publicationYear ? String(p.publicationYear) : 'n.d.'
  const authors = p.authors && p.authors.length > 0 ? p.authors.slice(0, 10) : ['Unknown Author']
  const authorSummary =
    p.authors && p.authors.length > 10
      ? `${authors.slice(0, 3).join(', ')}, et al.`
      : authors.join(', ')
  const key = sanitizeKey(p.id)

  if (activeFormat.value === 'bibtex') {
    const lines = [
      `@article{${key},`,
      `  title = {${p.title}},`,
      `  author = {${authors.join(' and ')}},`,
    ]
    if (p.publicationYear) lines.push(`  year = {${p.publicationYear}},`)
    if (p.venue) lines.push(`  journal = {${p.venue}},`)
    if (p.doi) lines.push(`  doi = {${p.doi}},`)
    if (p.fullTextUrl) lines.push(`  url = {${p.fullTextUrl}},`)
    lines.push(`  note = {CognitaNexus ID: ${p.id}}`)
    lines.push('}')
    return lines.join('\n')
  }

  if (activeFormat.value === 'ris') {
    const lines = ['TY  - JOUR', `TI  - ${p.title}`]
    for (const a of authors) lines.push(`AU  - ${a}`)
    if (p.publicationYear) lines.push(`PY  - ${p.publicationYear}`)
    if (p.venue) lines.push(`JO  - ${p.venue}`)
    if (p.doi) lines.push(`DO  - ${p.doi}`)
    if (p.fullTextUrl) lines.push(`UR  - ${p.fullTextUrl}`)
    lines.push(`ID  - ${p.id}`, 'ER  - ')
    return lines.join('\n')
  }

  if (activeFormat.value === 'gb_t_7714') {
    const venuePart = p.venue ? `. ${p.venue}` : ''
    const urlPart = p.fullTextUrl ? `. ${p.fullTextUrl}` : ''
    return `[1] ${authorSummary}. ${p.title}[J/OL]${venuePart}, ${year}${urlPart}.`
  }

  // APA
  const venuePart = p.venue ? ` ${p.venue}.` : ''
  const doiOrUrl = p.doi ? ` https://doi.org/${p.doi}` : p.fullTextUrl ? ` ${p.fullTextUrl}` : ''
  return `${authorSummary} (${year}). ${p.title}.${venuePart}${doiOrUrl}`
})

async function copyCitation() {
  if (!citationText.value) return
  try {
    await navigator.clipboard.writeText(citationText.value)
    copied.value = true
    window.setTimeout(() => {
      copied.value = false
    }, 2000)
  } catch {
    copied.value = false
  }
}

function onKeydown(event: KeyboardEvent) {
  if (props.open && event.key === 'Escape') {
    event.preventDefault()
    event.stopPropagation()
    emit('close')
  }
}

watch(
  () => props.open,
  async (isOpen) => {
    copied.value = false
    if (isOpen) {
      await nextTick()
      closeBtn.value?.focus()
    }
  },
)

onMounted(() => window.addEventListener('keydown', onKeydown))
onUnmounted(() => window.removeEventListener('keydown', onKeydown))
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open && paper"
      class="cn-modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-labelledby="cn-cite-modal-title"
      data-testid="citation-modal"
      @click.self="emit('close')"
    >
      <div class="cn-modal">
        <div class="cn-modal-head">
          <h2 id="cn-cite-modal-title">引用格式导出</h2>
          <button
            ref="closeBtn"
            type="button"
            class="cn-btn-tonal small"
            aria-label="关闭引用弹窗"
            @click="emit('close')"
          >
            关闭 (Esc)
          </button>
        </div>

        <div class="cn-modal-body">
          <div class="cn-cite-tabs" role="tablist" aria-label="引用格式">
            <button
              v-for="fmt in FORMATS"
              :key="fmt.key"
              type="button"
              role="tab"
              :aria-selected="activeFormat === fmt.key"
              :class="['cn-pill', { active: activeFormat === fmt.key }]"
              @click="activeFormat = fmt.key; copied = false"
            >
              {{ fmt.label }}
            </button>
          </div>

          <pre class="pre cn-cite-pre" data-testid="citation-preview">{{ citationText }}</pre>

          <div class="notice info tiny" style="margin: 10px 0 0">
            注：Kùzu 500 万只读索引为压缩列式快照，作者字段保存规范学者 ID；若需完整期刊卷期与权威 DOI，请核对原文链接。
          </div>
        </div>

        <div class="cn-modal-foot">
          <button
            type="button"
            class="cn-btn-primary small"
            data-testid="citation-copy-btn"
            @click="copyCitation"
          >
            {{ copied ? '已复制到剪贴板 ✓' : `一键复制 ${FORMATS.find((f) => f.key === activeFormat)?.label}` }}
          </button>
          <button type="button" class="cn-btn-outline small" @click="emit('close')">完成</button>
        </div>
      </div>
    </div>
  </Teleport>
</template>
