<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { accountApi } from '@/api'
import { describeError } from '@/composables/useAsync'

interface Candidate {
  achievementId: string
  title?: string | null
  publicationYear?: number | null
  type?: string | null
}

const props = defineProps<{
  scholarId: string
  displayName?: string | null
  researchSummary?: string | null
  homepageUrl?: string | null
  avatarUrl?: string | null
  profileUpdatedAt?: string | null
  featuredIds: string[]
  maxFeatured: number
  candidates: Candidate[]
}>()
const emit = defineEmits<{ saved: []; removed: [] }>()

const typeLabels: Record<string, string> = {
  PAPER: '论文', PATENT: '专利', PROJECT: '项目', AWARD: '获奖',
}

type Section = 'profile' | 'avatar' | 'featured'
const editor = ref<HTMLElement>()
const summary = ref(props.researchSummary ?? '')
const homepage = ref(props.homepageUrl ?? '')
const featured = ref([...props.featuredIds])
const busy = ref<Section | ''>('')
const section = ref<Section>('profile')
const error = ref('')
const note = ref('')
const dirty = computed(() => summary.value !== (props.researchSummary ?? '') || homepage.value !== (props.homepageUrl ?? ''))
const featuredDirty = computed(() => featured.value.join(',') !== props.featuredIds.join(','))
const missingSelections = computed(() => {
  const available = new Set(props.candidates.map(item => item.achievementId))
  return featured.value.filter(id => !available.has(id))
})

// 头像、资料和置顶各自保存。父组件重新读取时，同一批置顶 ID 会换数组引用，不能因此覆盖其他草稿。
watch(() => props.researchSummary, value => { summary.value = value ?? '' })
watch(() => props.homepageUrl, value => { homepage.value = value ?? '' })
watch(() => props.featuredIds.join(','), () => { featured.value = [...props.featuredIds] })
watch(() => props.scholarId, () => {
  summary.value = props.researchSummary ?? ''
  homepage.value = props.homepageUrl ?? ''
  featured.value = [...props.featuredIds]
  error.value = note.value = ''
})

onMounted(() => {
  // 编辑区在档案和授权取回后才挂载，路由初次滚动时还不存在。
  if (window.location.hash === '#profile-editor') editor.value?.focus()
})

function rankOf(id: string) {
  return featured.value.indexOf(id) + 1
}

function toggleFeatured(id: string) {
  if (busy.value) return
  section.value = 'featured'
  error.value = note.value = ''
  if (rankOf(id)) featured.value = featured.value.filter(item => item !== id)
  else if (featured.value.length < props.maxFeatured) featured.value.push(id)
}

async function save(target: Section, request: () => Promise<unknown>, message: string) {
  if (busy.value) return
  const id = props.scholarId
  busy.value = section.value = target
  error.value = note.value = ''
  try {
    await request()
    if (props.scholarId !== id) return
    note.value = message
    emit('saved')
  } catch (cause) {
    if (props.scholarId === id) error.value = describeError(cause).message
  } finally {
    busy.value = ''
  }
}

function saveProfile() {
  if (!dirty.value || busy.value) return
  const url = homepage.value.trim()
  if (url && (!/^https?:\/\//i.test(url) || !URL.canParse(url))) {
    section.value = 'profile'
    note.value = ''
    error.value = '请填写以 https:// 或 http:// 开头的完整个人主页地址。'
    return
  }
  // 省略的字段保持不变，显式传空串表示清空。
  const body: { researchSummary?: string; homepageUrl?: string } = {}
  if (summary.value !== (props.researchSummary ?? '')) body.researchSummary = summary.value
  if (homepage.value !== (props.homepageUrl ?? '')) body.homepageUrl = url
  void save('profile', () => accountApi.updateScholarProfile(props.scholarId, body), '资料已保存并立即生效')
}

function saveFeatured() {
  if (!featuredDirty.value) return
  void save('featured', () => accountApi.updateScholarFeatured(props.scholarId, featured.value), '置顶已更新')
}

function uploadAvatar(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || busy.value) return
  if (!['image/png', 'image/jpeg'].includes(file.type) || !file.size || file.size > 2 * 1024 * 1024) {
    section.value = 'avatar'
    note.value = ''
    error.value = '请选择非空的 PNG 或 JPEG 图片，大小不超过 2 MiB。'
    return
  }
  void save('avatar', () => accountApi.uploadScholarAvatar(props.scholarId, file), '头像已更新')
}

function removeAvatar() {
  void save('avatar', () => accountApi.removeScholarAvatar(props.scholarId), '头像已移除')
}
</script>

<template>
  <section id="profile-editor" ref="editor" class="cn-panel editor" tabindex="-1" aria-labelledby="editor-title">
    <header>
      <h2 id="editor-title">维护这个门户</h2>
      <small v-if="profileUpdatedAt">上次更新于 {{ profileUpdatedAt.slice(0, 10) }}</small>
    </header>
    <p>简介、主页与头像均标注为本人填写，保存后公开展示。修改所属机构请前往<RouterLink to="/portal">我的门户</RouterLink>提交审核。</p>

    <div class="profile-layout">
      <form novalidate @submit.prevent="saveProfile">
        <div class="label-row">
          <label for="profile-summary">研究简介</label>
          <small id="summary-count">{{ summary.length }} / 2000</small>
        </div>
        <textarea id="profile-summary" v-model="summary" :disabled="!!busy" rows="5" maxlength="2000"
          aria-describedby="summary-count" placeholder="介绍研究方向、正在解决的问题或近期工作。" />
        <label for="profile-homepage">个人主页</label>
        <input id="profile-homepage" v-model="homepage" :disabled="!!busy" type="url" autocomplete="url" maxlength="500"
          placeholder="https://example.edu/~you" />
        <div class="actions">
          <button class="cn-btn-primary" type="submit" :disabled="!dirty || !!busy">
            {{ busy === 'profile' ? '保存中…' : '保存资料' }}
          </button>
          <small v-if="dirty && !busy">有未保存的改动</small>
        </div>
        <template v-if="section === 'profile'">
          <p v-if="error" class="error" role="alert">{{ error }}</p>
          <p v-if="note" class="success" role="status">{{ note }}</p>
        </template>
      </form>

      <section class="avatar-editor">
        <h3>公开头像</h3>
        <div class="actions">
          <img v-if="avatarUrl" :src="avatarUrl" alt="当前头像" />
          <span v-else class="avatar-placeholder" aria-hidden="true">{{ (displayName || '?').slice(0, 1).toUpperCase() }}</span>
          <label class="cn-btn-outline upload" :class="{ disabled: !!busy }">
            {{ avatarUrl ? '更换头像' : '上传头像' }}
            <input id="profile-avatar" type="file" accept="image/png,image/jpeg" :disabled="!!busy"
              aria-describedby="avatar-hint" @change="uploadAvatar" />
          </label>
          <button v-if="avatarUrl" class="cn-btn-outline" type="button" :disabled="!!busy" @click="removeAvatar">移除</button>
        </div>
        <p id="avatar-hint">支持 PNG、JPEG，最大 2 MiB。选择后立即上传，所有访客均可查看，请勿使用含隐私信息的图片。</p>
        <template v-if="section === 'avatar'">
          <p v-if="error" class="error" role="alert">{{ error }}</p>
          <p v-else-if="busy === 'avatar'" role="status">正在更新头像…</p>
          <p v-else-if="note" class="success" role="status">{{ note }}</p>
        </template>
      </section>
    </div>

    <section class="featured">
      <header>
        <h3>代表作置顶</h3>
        <span class="cn-badge cn-badge--accent" role="status">已选 {{ featured.length }} / {{ maxFeatured }}</span>
      </header>
      <p>按勾选顺序排列，仅可选择本人参与关系合格的公开成果。取消后重新勾选即可调整顺序。</p>
      <ul v-if="missingSelections.length" class="unavailable">
        <li v-for="id in missingSelections" :key="id">
          第 {{ rankOf(id) }} 条未在当前候选中 · {{ id }}
          <button type="button" class="cn-btn-outline small" :disabled="!!busy" @click="toggleFeatured(id)">取消置顶</button>
        </li>
      </ul>
      <p v-if="!candidates.length" class="no-candidates">暂无可置顶的成果。可在<RouterLink to="/portal/contributions">我的成果</RouterLink>核对本人署名。</p>
      <ul v-else class="featured-picker">
        <li v-for="row in candidates" :key="row.achievementId" class="featured-option">
          <label>
            <input type="checkbox" :checked="!!rankOf(row.achievementId)"
              :disabled="!!busy || (!rankOf(row.achievementId) && featured.length >= maxFeatured)"
              @change="toggleFeatured(row.achievementId)" />
            <span>
              <span v-if="rankOf(row.achievementId)" class="badge ok">第 {{ rankOf(row.achievementId) }} 条</span>
              {{ row.title || '来源未提供标题' }}
              <small v-if="row.publicationYear"> · {{ row.publicationYear }}</small>
              <small v-if="row.type"> · {{ typeLabels[row.type] ?? row.type }}</small>
            </span>
          </label>
        </li>
      </ul>
      <div v-if="candidates.length || featuredDirty || missingSelections.length" class="actions">
        <button class="cn-btn-primary" type="button" :disabled="!featuredDirty || !!busy" @click="saveFeatured">
          {{ busy === 'featured' ? '保存中…' : '保存置顶' }}
        </button>
        <small v-if="featured.length >= maxFeatured">已达上限，取消一条后可重新选择。</small>
      </div>
      <template v-if="section === 'featured'">
        <p v-if="error" class="error" role="alert">{{ error }}</p>
        <p v-if="note" class="success" role="status">{{ note }}</p>
      </template>
    </section>
  </section>
</template>

<style scoped>
.editor { padding: clamp(16px, 2.5vw, 24px); overflow-wrap: anywhere; scroll-margin-top: 20px; }
.editor header, .actions, .label-row { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.editor header, .label-row { justify-content: space-between; }
.editor h2, .editor h3 { margin: 0; font-size: 18px; }
.editor h3 { font-size: 16px; }
.editor small, .editor p { margin: 6px 0 0; font-size: 13px; color: var(--cn-ink-muted); }
.editor small { margin: 0; font-variant-numeric: tabular-nums; }
.profile-layout { display: grid; grid-template-columns: minmax(0, 3fr) minmax(0, 2fr); gap: 24px; margin: 22px 0; }
.editor form label { font-size: 14px; font-weight: 600; }
.editor textarea, #profile-homepage { display: block; margin: 8px 0 16px; padding: 10px 12px; width: 100%; font: inherit; border-radius: 8px; background: var(--cn-surface); color: var(--cn-ink); border: 1px solid var(--cn-hairline); }
.editor textarea:focus, #profile-homepage:focus { border-color: var(--cn-accent); }
.actions { margin-top: 14px; }
.avatar-editor { padding: 20px; border-radius: 12px; background: var(--cn-surface-subtle); align-self: start; }
.avatar-editor img, .avatar-placeholder { width: 60px; height: 60px; border-radius: 50%; object-fit: cover; border: 1px solid var(--cn-hairline-soft); }
.avatar-placeholder { display: inline-grid; place-items: center; font-size: 24px; color: var(--cn-accent); background: var(--cn-accent-tint); }
.upload { position: relative; overflow: hidden; }
.upload:focus-within { outline: 2px solid var(--cn-accent); outline-offset: 3px; }
.upload input { position: absolute; inset: 0; width: 100%; height: 100%; opacity: 0; cursor: pointer; }
.upload.disabled { opacity: 0.5; }
.featured { padding-top: 20px; border-top: 1px solid var(--cn-hairline); }
.featured-picker, .unavailable { padding: 0; margin: 12px 0; list-style: none; }
.featured-picker { max-height: 340px; overflow-y: auto; }
.featured-option { border-bottom: 1px solid var(--cn-hairline-soft); }
.featured-option label { display: flex; align-items: baseline; gap: 10px; padding: 12px 6px; cursor: pointer; }
.featured-option label:hover { background: var(--cn-surface-subtle); }
.featured-option input { margin: 0; flex: none; accent-color: var(--cn-accent); }
.featured-option .badge { margin-right: 6px; }
.unavailable { color: var(--cn-warn); }
.no-candidates { padding: 16px 0; }
.editor .error { color: var(--cn-negative); }
.editor .success { color: var(--cn-positive); }
@media (max-width: 860px) {
  .profile-layout { grid-template-columns: minmax(0, 1fr); gap: 18px; }
}
</style>
