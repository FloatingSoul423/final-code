<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { notificationApi, type NotificationItem } from '@/api'
import AsyncBlock from '@/components/AsyncBlock.vue'
import { describeError } from '@/composables/useAsync'

const PAGE = 20
const labels: Record<string, string> = {
  CLAIM_DECIDED: '认领裁决', PORTAL_CHANGE_DECIDED: '门户变更', ACHIEVEMENT_MERGED: '成果合并',
  RELATION_DECIDED: '关系裁决', SOURCE_LICENSE_REVOKED: '许可撤销', SOURCE_LICENSE_RESTORED: '许可恢复',
  SUBMISSION_DECIDED: '提交裁决', SYSTEM_ANNOUNCEMENT: '系统公告',
}
const unreadOnly = ref(false)
const kindFilter = ref('')
const kinds = ref<string[]>([])
const items = ref<NotificationItem[]>([])
const unread = ref<number | null>(null)
const exhausted = ref(false)
const loading = ref(false)
const busy = ref(false)
const locked = computed(() => loading.value || busy.value)
const error = ref('')
const errorCode = ref('')
const feedback = ref('')
const actionError = ref('')
const kindsFailed = ref(false)

async function refreshMeta() {
  const [count, types] = await Promise.allSettled([notificationApi.unreadCount(), notificationApi.kinds()])
  unread.value = count.status === 'fulfilled' ? count.value.unreadCount : null
  kindsFailed.value = types.status === 'rejected'
  if (types.status === 'fulfilled') kinds.value = types.value.kinds ?? []
}

async function load(reset = true) {
  if (loading.value) return
  loading.value = true
  error.value = errorCode.value = actionError.value = feedback.value = ''
  if (reset) items.value = []
  try {
    const [page] = await Promise.all([
      notificationApi.list({
        unreadOnly: unreadOnly.value, kind: kindFilter.value || undefined,
        limit: PAGE, offset: items.value.length,
      }),
      reset ? refreshMeta() : undefined,
    ])
    items.value.push(...page.items)
    exhausted.value = page.items.length < PAGE
  } catch (cause) {
    const detail = describeError(cause)
    if (!reset) actionError.value = '加载更多失败，请重试。' + detail.message
    else {
      error.value = detail.message
      errorCode.value = detail.code
    }
  } finally {
    loading.value = false
  }
}

function toggleFilter() {
  unreadOnly.value = !unreadOnly.value
  load()
}

async function update(action: 'read' | 'archive', item?: NotificationItem) {
  if (locked.value) return
  if (action === 'archive') {
    const prompt = item
      ? (item.read ? '归档这条通知？' : '这条通知尚未阅读，仍要归档吗？')
      : '归档所有类型中已读的通知？未读通知将保留。'
    if (!window.confirm(prompt + '归档后无法恢复显示。')) return
  }
  busy.value = true
  actionError.value = feedback.value = ''
  try {
    if (!item) {
      // 批量操作针对账号的全部通知，筛选条件及当前页不改变服务端的作用范围。
      const message = action === 'read'
        ? '已将 ' + (await notificationApi.markAllRead()).markedRead + ' 条通知标为已读。'
        : '已归档 ' + (await notificationApi.archiveAllRead()).archived + ' 条已读通知。'
      await load()
      feedback.value = message
      return
    }
    if (action === 'read') {
      await notificationApi.markRead([item.id])
      item.read = true
    } else {
      await notificationApi.archive([item.id])
    }
    if (action === 'archive' || unreadOnly.value) {
      items.value = items.value.filter(row => row.id !== item.id)
    }
    if (!items.value.length && !exhausted.value) await load()
    else await refreshMeta()
    feedback.value = action === 'read' ? '已标为已读。' : '已归档这条通知。'
  } catch (cause) {
    actionError.value = describeError(cause).message
  } finally {
    busy.value = false
  }
}

function targetOf(item: NotificationItem) {
  if (!item.refId) return
  if (item.refType === 'SCHOLAR') return { name: 'scholar', params: { id: item.refId } }
  if (item.refType === 'ACHIEVEMENT') return { name: 'achievement', params: { id: item.refId } }
}

onMounted(() => load())
</script>

<template>
  <section class="inbox">
    <header>
      <h1>通知</h1>
      <span class="count" aria-live="polite">{{ unread === null ? '未读数未知' : '未读 ' + unread + ' 条' }}</span>
    </header>
    <p>查看审核结果、档案变更和系统公告。批量操作适用于所有类型和所有分页。</p>
    <div class="messages">
      <div class="notif-toolbar">
        <select v-model="kindFilter" class="notif-kind" aria-label="通知类型" :disabled="locked" @change="load()">
          <option value="">全部类型</option>
          <option v-if="kindFilter && !kinds.includes(kindFilter)" :value="kindFilter">{{ labels[kindFilter] || kindFilter }}</option>
          <option v-for="kind in kinds" :key="kind" :value="kind">{{ labels[kind] || kind }}</option>
        </select>
        <button class="btn" :disabled="locked" :aria-pressed="unreadOnly" @click="toggleFilter">
          {{ unreadOnly ? '显示全部通知' : '只看未读' }}
        </button>
        <button class="btn" :disabled="locked || unread === 0" @click="update('read')">全部标为已读</button>
        <button class="btn" :disabled="locked" @click="update('archive')">归档已读</button>
      </div>
      <p v-if="kindsFailed || (unread === null && !loading && !error)" role="status">
        {{ kindsFailed ? '通知分类暂时不可用。' : '未能获取未读数。' }}
        <button class="btn" :disabled="locked" @click="load()">重新读取</button>
      </p>
      <p v-if="feedback" role="status">{{ feedback }}</p>
      <p v-if="actionError" role="alert">{{ actionError }}</p>
      <AsyncBlock :loading="loading && !items.length" :error="error" :error-code="errorCode"
        :empty="!items.length" :empty-text="unreadOnly ? '当前没有未读通知。' : kindFilter ? '这个类型下还没有通知。' : '还没有通知。'"
        @retry="load()">
        <article v-for="item in items" :key="item.id" class="notif-item" :class="{ unread: !item.read }">
          <div class="meta">
            <span v-if="!item.read" class="dot" role="img" aria-label="未读"></span>
            {{ labels[item.kind] || item.kind }}
            <time :datetime="item.createdAt">{{ new Date(item.createdAt).toLocaleString() }}</time>
          </div>
          <h2>{{ item.title }}</h2>
          <p class="body">{{ item.body }}</p>
          <div class="actions">
            <RouterLink v-if="targetOf(item)" :to="targetOf(item)!">查看关联对象</RouterLink>
            <button v-if="!item.read" class="btn" :disabled="locked" @click="update('read', item)">标记已读</button>
            <button class="btn" :disabled="locked" @click="update('archive', item)">归档</button>
          </div>
        </article>
        <footer>
          <button v-if="!exhausted" class="btn" :disabled="locked" @click="load(false)">{{ loading ? '正在加载…' : '加载更多' }}</button>
          <span v-else>没有更多通知了</span>
        </footer>
      </AsyncBlock>
    </div>
  </section>
</template>

<style scoped>
.inbox { max-width: 880px; margin: 0 auto; overflow-wrap: anywhere; }
header, .notif-toolbar, .actions, .meta { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
h1 { margin: 0; font-size: 26px; }
.count { border-radius: 20px; padding: 3px 10px; background: var(--cn-accent-tint); color: var(--cn-accent); font-size: 13px; }
p { margin: 8px 0 0; color: var(--cn-ink-muted); }
.messages { margin-top: 24px; padding: 0 clamp(16px, 3vw, 24px); background: var(--cn-surface); border: 1px solid var(--cn-hairline); border-radius: 12px; }
.notif-toolbar { padding: 20px 0; }
.notif-kind { width: auto; max-width: 100%; min-width: 136px; margin-right: auto; }
.btn, .notif-kind { height: 38px; font-size: 14px; border-radius: 8px; }
.btn[aria-pressed=true] { background: var(--cn-accent-tint); color: var(--cn-accent); border-color: var(--cn-accent); }
.messages > p { margin: 0 0 16px; color: var(--cn-accent); }
.messages > [role=alert] { color: var(--cn-negative); }
article, footer { padding: 20px 0; border-top: 1px solid var(--cn-hairline-soft); }
.meta, footer { font-size: 13px; color: var(--cn-ink-muted); }
.dot { width: 8px; height: 8px; border-radius: 50%; background: var(--cn-accent); }
time { margin-left: auto; font-variant-numeric: tabular-nums; }
h2 { font-size: 17px; margin: 8px 0 0; font-weight: 500; }
.unread h2 { font-weight: 650; }
.body { white-space: pre-wrap; }
.actions { margin-top: 12px; font-size: 14px; }
.actions .btn { height: 34px; }
footer { text-align: center; }
@media (max-width: 540px) { .notif-kind { width: 100%; } }
</style>
