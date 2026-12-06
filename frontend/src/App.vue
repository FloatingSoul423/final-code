<script setup lang="ts">
/**
 * 应用外壳（严格遵循 DESIGN.md §4 布局骨架）：
 *
 * - 桌面端左侧固定窄导航栏（232px，可折叠为 64px 精简导轨），按「发现 / 学者工作台 / 治理与运维」三组组织；
 * - 中/窄屏（<= 960px）优雅降级为侧滑抽屉，支持遮罩点击与 Esc 关闭并恢复触发焦点；
 * - 顶部精简工具栏保留常驻检索框（按 `/` 快捷聚焦）、数据性质口径选择器与账号状态；
 * - 口径告警条与水位底栏常驻且克制，不抢正文注意力。
 */
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { useSessionStore } from '@/stores/session'
import { useScopeStore } from '@/stores/scope'
import { notificationApi, queryApi } from '@/api'
import type { DataNature } from '@/api/types'
import { useKeyboardWorkspace } from '@/composables/useKeyboardWorkspace'
import NatureBadge from '@/components/NatureBadge.vue'
import SearchSuggest from '@/components/SearchSuggest.vue'

const session = useSessionStore()
const scope = useScopeStore()
const route = useRoute()
const router = useRouter()

const mainEl = ref<HTMLElement | null>(null)
const menuBtn = ref<HTMLButtonElement | null>(null)
const sidebarCollapsed = ref(false)
const mobileNavOpen = ref(false)

function focusMain() {
  mainEl.value?.focus()
}

function toggleMobileNav() {
  mobileNavOpen.value = !mobileNavOpen.value
}

async function closeMobileNav(restoreFocus = true) {
  if (!mobileNavOpen.value) return
  mobileNavOpen.value = false
  if (restoreFocus) {
    await nextTick()
    menuBtn.value?.focus()
  }
}

watch(
  () => route.fullPath,
  () => {
    mobileNavOpen.value = false
  },
)

const quickKeyword = ref('')

const serving = ref<boolean | null>(null)
const servingDetail = ref('')
const coreRevision = ref<number | null>(null)
const publishedRevision = ref<number | null>(null)

const natureOptions: { value: DataNature; label: string }[] = [
  { value: 'REAL', label: '真实公开口径' },
  { value: 'SIMULATED', label: '模拟数据口径' },
  { value: 'MIXED', label: '混合口径' },
  { value: 'ALL', label: '全部口径（演示）' },
]

async function loadConsistency() {
  try {
    const view = await queryApi.consistency()
    serving.value = view.serving
    coreRevision.value = view.coreCatalogRevision ?? null
    publishedRevision.value = view.publishedRevision
    servingDetail.value = view.revisionGap?.blocked
      ? `检测到修订空洞：${view.revisionGap.detail}`
      : ''
  } catch {
    serving.value = null
    servingDetail.value = '无法读取一致性状态：查询服务不可达或正在启动。'
  }
}

async function onScopeChange(event: Event) {
  const value = (event.target as HTMLSelectElement).value as DataNature
  scope.set(value)
  await loadConsistency()
}

function quickSearch(keyword?: string) {
  const q = (keyword ?? quickKeyword.value).trim()
  router.push({ name: 'search', query: q ? { q } : {} })
}

function onPickSuggestion(payload: { kind: 'achievement' | 'scholar'; id: string }) {
  if (payload.kind === 'scholar') {
    router.push({ name: 'scholar', params: { id: payload.id } })
    return
  }
  router.push({ name: 'achievement', params: { id: payload.id } })
}

function logout() {
  session.logout().then(() => router.push({ name: 'home' }))
}

const showScopeStrip = computed(() => scope.isDemo || serving.value === false || serving.value === null)

const unreadNotifications = ref<number | null>(null)
let pollTimer: number | null = null

async function pollUnread() {
  if (!session.authenticated) {
    unreadNotifications.value = null
    return
  }
  try {
    unreadNotifications.value = (await notificationApi.unreadCount()).unreadCount
  } catch {
    unreadNotifications.value = null
  }
}

useKeyboardWorkspace({
  onEscape() {
    if (mobileNavOpen.value) {
      closeMobileNav(true)
      return true
    }
    return false
  },
})

onMounted(() => {
  loadConsistency()
  pollUnread()
  pollTimer = window.setInterval(pollUnread, 30_000)
})

onUnmounted(() => {
  if (pollTimer !== null) window.clearInterval(pollTimer)
})
</script>

<template>
  <div :class="['cn-shell', { 'sidebar-collapsed': sidebarCollapsed, 'mobile-nav-open': mobileNavOpen }]">
    <a class="skip-link" href="#main-content" @click.prevent="focusMain">跳转到主内容</a>

    <!-- 移动端导航抽屉遮罩 -->
    <div
      v-if="mobileNavOpen"
      class="cn-nav-backdrop"
      aria-hidden="true"
      @click="closeMobileNav(true)"
    ></div>

    <!-- 左侧窄导航栏（DESIGN.md §4） -->
    <aside class="cn-sidebar" aria-label="主导航">
      <div class="cn-sidebar-brand">
        <RouterLink class="brand" to="/">
          <span class="brand-mark">Cognita<em>Nexus</em></span>
          <span class="brand-sub">学术成果研究工作台</span>
        </RouterLink>
        <button
          type="button"
          class="cn-rail-toggle"
          :aria-label="sidebarCollapsed ? '展开侧边导航' : '折叠侧边导航'"
          :title="sidebarCollapsed ? '展开侧边导航' : '折叠侧边导航'"
          @click="sidebarCollapsed = !sidebarCollapsed"
        >
          {{ sidebarCollapsed ? '»' : '«' }}
        </button>
        <button
          type="button"
          class="cn-mobile-close"
          aria-label="关闭导航抽屉"
          @click="closeMobileNav(true)"
        >
          ✕
        </button>
      </div>

      <nav class="cn-side-nav">
        <div class="cn-nav-group">
          <div class="cn-nav-group-label">发现</div>
          <RouterLink to="/" exact-active-class="router-link-active" title="总览">
            <span class="cn-nav-glyph" aria-hidden="true">◎</span>
            <span class="cn-nav-text">总览</span>
          </RouterLink>
          <RouterLink to="/indexed" title="500万索引库">
            <span class="cn-nav-glyph" aria-hidden="true">❖</span>
            <span class="cn-nav-text">500万索引库</span>
          </RouterLink>
          <RouterLink to="/search" title="成果检索">
            <span class="cn-nav-glyph" aria-hidden="true">⌕</span>
            <span class="cn-nav-text">成果检索</span>
          </RouterLink>
          <RouterLink to="/hotspots" title="关键词热点">
            <span class="cn-nav-glyph" aria-hidden="true">◈</span>
            <span class="cn-nav-text">关键词热点</span>
          </RouterLink>
          <RouterLink to="/organizations" title="机构清单">
            <span class="cn-nav-glyph" aria-hidden="true">▤</span>
            <span class="cn-nav-text">机构</span>
          </RouterLink>
          <RouterLink to="/network" title="合作网络">
            <span class="cn-nav-glyph" aria-hidden="true">☍</span>
            <span class="cn-nav-text">合作网络</span>
          </RouterLink>
        </div>

        <div class="cn-nav-group">
          <div class="cn-nav-group-label">学者工作台</div>
          <template v-if="session.authenticated">
            <RouterLink to="/portal" title="我的门户">
              <span class="cn-nav-glyph" aria-hidden="true">◉</span>
              <span class="cn-nav-text">我的门户</span>
            </RouterLink>
            <RouterLink to="/portal/contributions" title="我的成果">
              <span class="cn-nav-glyph" aria-hidden="true">▤</span>
              <span class="cn-nav-text">我的成果</span>
            </RouterLink>
            <RouterLink to="/portal/submissions" title="提交成果">
              <span class="cn-nav-glyph" aria-hidden="true">＋</span>
              <span class="cn-nav-text">提交成果</span>
            </RouterLink>
            <RouterLink to="/favorites" title="我的收藏">
              <span class="cn-nav-glyph" aria-hidden="true">☆</span>
              <span class="cn-nav-text">我的收藏</span>
            </RouterLink>
            <RouterLink class="notif-link" to="/notifications" title="站内通知">
              <span class="cn-nav-glyph" aria-hidden="true">◔</span>
              <span class="cn-nav-text">通知</span>
              <span v-if="unreadNotifications !== null && unreadNotifications > 0" class="notif-badge">
                {{ unreadNotifications > 99 ? '99+' : unreadNotifications }}
              </span>
            </RouterLink>
            <RouterLink to="/portal/account" title="账号设置">
              <span class="cn-nav-glyph" aria-hidden="true">⚙</span>
              <span class="cn-nav-text">账号设置</span>
            </RouterLink>
          </template>
          <template v-else>
            <RouterLink to="/login" title="登录学者工作台">
              <span class="cn-nav-glyph" aria-hidden="true">→</span>
              <span class="cn-nav-text">登录 / 认领门户</span>
            </RouterLink>
          </template>
        </div>

        <div class="cn-nav-group">
          <div class="cn-nav-group-label">治理与运维</div>
          <RouterLink to="/ops" title="一致性与投递">
            <span class="cn-nav-glyph" aria-hidden="true">≡</span>
            <span class="cn-nav-text">一致性与投递</span>
          </RouterLink>
          <template v-if="session.authenticated">
            <RouterLink to="/todos" title="待办">
              <span class="cn-nav-glyph" aria-hidden="true">☑</span>
              <span class="cn-nav-text">待办</span>
            </RouterLink>
            <RouterLink to="/review" title="审核工作台">
              <span class="cn-nav-glyph" aria-hidden="true">✓</span>
              <span class="cn-nav-text">审核工作台</span>
            </RouterLink>
            <RouterLink to="/review/relations" title="关系争议">
              <span class="cn-nav-glyph" aria-hidden="true">⇄</span>
              <span class="cn-nav-text">关系争议</span>
            </RouterLink>
            <RouterLink to="/governance" title="治理与去重">
              <span class="cn-nav-glyph" aria-hidden="true">⚖</span>
              <span class="cn-nav-text">治理与去重</span>
            </RouterLink>
            <RouterLink to="/governance/submissions" title="待审成果">
              <span class="cn-nav-glyph" aria-hidden="true">◫</span>
              <span class="cn-nav-text">待审成果</span>
            </RouterLink>
            <RouterLink to="/ingestion" title="采集任务">
              <span class="cn-nav-glyph" aria-hidden="true">⇣</span>
              <span class="cn-nav-text">采集任务</span>
            </RouterLink>
            <RouterLink to="/governance/citations" title="引用网络运维">
              <span class="cn-nav-glyph" aria-hidden="true">❖</span>
              <span class="cn-nav-text">引用网络</span>
            </RouterLink>
            <RouterLink to="/audit" title="审计日志">
              <span class="cn-nav-glyph" aria-hidden="true">☰</span>
              <span class="cn-nav-text">审计日志</span>
            </RouterLink>
            <RouterLink to="/announcements" title="系统公告">
              <span class="cn-nav-glyph" aria-hidden="true">⚑</span>
              <span class="cn-nav-text">系统公告</span>
            </RouterLink>
          </template>
        </div>
      </nav>
    </aside>

    <!-- 右侧主工作列 -->
    <div class="cn-workspace-col">
      <header class="topbar">
        <div class="topbar-inner">
          <button
            ref="menuBtn"
            type="button"
            class="cn-mobile-menu-btn"
            aria-label="打开主导航抽屉"
            :aria-expanded="mobileNavOpen"
            data-testid="mobile-nav-btn"
            @click="toggleMobileNav"
          >
            ☰
          </button>

          <SearchSuggest
            v-model="quickKeyword"
            :data-nature="scope.nature"
            aria-label="全局快速检索成果"
            placeholder="按题名、作者、摘要或 DOI 快速检索（按 / 聚焦）"
            @submit="quickSearch"
            @pick="onPickSuggestion"
          />

          <div class="topbar-right">
            <label class="tiny faint nowrap" for="scope-select">口径</label>
            <select
              id="scope-select"
              :value="scope.nature"
              class="cn-scope-select"
              @change="onScopeChange"
            >
              <option v-for="option in natureOptions" :key="option.value" :value="option.value">
                {{ option.label }}
              </option>
            </select>

            <template v-if="session.authenticated">
              <span class="small dim nowrap">{{ session.session?.displayName }}</span>
              <button class="cn-btn-outline small" @click="logout">退出</button>
            </template>
            <template v-else>
              <RouterLink class="cn-btn-tonal small" to="/login">登录</RouterLink>
              <RouterLink class="cn-btn-primary small" to="/register">注册</RouterLink>
            </template>
          </div>
        </div>
      </header>

      <div v-if="session.session?.mustChangePassword" class="scope-strip">
        <div class="strip warn">
          <strong>当前口令是管理员重置的一次性口令。</strong>
          为账号安全，请<RouterLink to="/portal/account">立即修改口令</RouterLink>。
        </div>
      </div>

      <div v-if="showScopeStrip" class="scope-strip">
        <div v-if="scope.isDemo" class="strip demo">
          <strong>当前为演示口径（不限数据性质）。</strong>
          本页数字包含模拟与混合数据，只能用于演示与容量验证，
          <strong>不得作为平台真实收录口径引用</strong>。切回「真实公开口径」可查看仅含真实公开元数据的统计。
        </div>
        <div v-if="serving === false" class="strip danger">
          <strong>公开视图正在更新，当前查询结果可能不可用。</strong>
          {{ servingDetail || '本地已发布水位落后于权威要求，请稍后重试。' }}
        </div>
        <div v-else-if="serving === null" class="strip warn">{{ servingDetail }}</div>
      </div>

      <main id="main-content" ref="mainEl" class="page" tabindex="-1">
        <RouterView :key="route.fullPath" />
      </main>

      <footer class="footer">
        <div class="footer-inner">
          <span>
            CognitaNexus · 学术成果研究工作台 · 当前口径
            <NatureBadge :nature="scope.nature" />
          </span>
          <span class="mono">
            <template v-if="publishedRevision !== null">
              已发布修订 {{ publishedRevision }}
              <template v-if="coreRevision !== null"> / 权威修订 {{ coreRevision }}</template>
            </template>
            <template v-else>水位未知</template>
          </span>
        </div>
      </footer>
    </div>
  </div>
</template>
