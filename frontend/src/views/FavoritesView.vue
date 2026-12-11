<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { accountApi, type FavoriteScholarView } from '@/api'
import AsyncBlock from '@/components/AsyncBlock.vue'
import { describeError, useAsync } from '@/composables/useAsync'

const { data, loading, error, errorCode, run } = useAsync(() => accountApi.myFavorites(100))
const query = ref('')
const busy = ref('')
const feedback = ref('')
const failed = ref(false)
const rows = computed(() => {
  const keyword = query.value.trim().toLowerCase()
  return (data.value?.items ?? []).filter(row =>
    [row.displayName, row.organizationName, row.scholarId].some(value => value?.toLowerCase().includes(keyword)))
})

async function remove(row: FavoriteScholarView) {
  if (busy.value || !data.value) return
  busy.value = row.scholarId
  feedback.value = ''
  failed.value = false
  try {
    await accountApi.unfavorite(row.scholarId)
    const items = data.value.items.filter(item => item.scholarId !== row.scholarId)
    data.value = { ...data.value, items, count: items.length }
    feedback.value = '已取消收藏「' + row.displayName + '」。'
  } catch (cause) {
    failed.value = true
    feedback.value = describeError(cause).message
  } finally {
    busy.value = ''
  }
}

function timeLabel(iso: string) {
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleDateString()
}
onMounted(() => run())
</script>

<template>
  <section class="favorites">
    <h1>我的收藏</h1>
    <p>收藏的学者仅自己可见。学者发布新成果时不会发送通知。</p>
    <div class="list">
      <header>
        <h2>收藏的学者 <span v-if="data">{{ data.items.length }}</span></h2>
        <input v-if="data?.items.length" v-model="query" type="search" aria-label="筛选收藏"
          placeholder="搜索姓名、机构或学者标识" />
      </header>
      <p v-if="feedback" :class="{ failed }" role="status">{{ feedback }}</p>
      <AsyncBlock :loading="loading" :error="error" :error-code="errorCode" :empty="!rows.length"
        :empty-text="data?.items.length ? '没有匹配的学者。' : '还没有收藏学者。在学者档案页点击「收藏」即可添加。'"
        @retry="run()">
        <template #empty-action>
          <button v-if="data?.items.length" type="button" class="btn" @click="query = ''">清除筛选</button>
          <RouterLink v-else to="/search?scope=scholars">查找学者</RouterLink>
        </template>
        <article v-for="row in rows" :key="row.scholarId" class="favorite-item">
          <div>
            <RouterLink :to="{ name: 'scholar', params: { id: row.scholarId } }">{{ row.displayName }}</RouterLink>
            <p>{{ row.organizationName || '机构未提供' }}</p>
            <small>{{ row.scholarId }} <time v-if="row.favoritedAt" :datetime="row.favoritedAt">收藏于 {{ timeLabel(row.favoritedAt) }}</time></small>
          </div>
          <button class="btn" type="button" :disabled="!!busy" :aria-label="'取消收藏 ' + row.displayName" @click="remove(row)">
            {{ busy === row.scholarId ? '正在移除…' : '取消收藏' }}
          </button>
        </article>
        <footer>按收藏时间倒序显示，最多 100 位。{{ data?.note }}</footer>
      </AsyncBlock>
    </div>
  </section>
</template>

<style scoped>
.favorites { max-width: 880px; margin: 0 auto; overflow-wrap: anywhere; }
h1 { margin: 0 0 8px; font-size: 26px; }
p, small, footer { color: var(--cn-ink-muted); margin: 0; }
.list { margin-top: 24px; padding: 0 clamp(16px, 3vw, 24px); border: 1px solid var(--cn-hairline); border-radius: 12px; background: var(--cn-surface); }
header, article { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 12px; align-items: center; padding: 20px 0; }
h2 { font-size: 18px; margin: 0; }
h2 span { color: var(--cn-accent); font: 500 15px var(--mono, monospace); }
header input { max-width: 280px; height: 40px; border-radius: 8px; }
article, footer { border-top: 1px solid var(--cn-hairline-soft); }
article > div { flex: 1 1 200px; }
article a { font-size: 18px; font-weight: 600; color: var(--cn-ink); }
article a:hover { color: var(--cn-accent); }
article p { margin: 4px 0; }
time { display: inline-block; margin-left: 8px; }
small, footer { font-size: 13px; }
footer { padding: 16px 0; }
.btn { height: 36px; border-radius: 8px; }
.list > p { padding-bottom: 12px; color: var(--cn-accent); }
.list > p.failed { color: var(--cn-negative); }
</style>
