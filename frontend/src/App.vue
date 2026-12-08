<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { useSessionStore } from '@/stores/session'
import { useScopeStore } from '@/stores/scope'
import { notificationApi, queryApi } from '@/api'
import type { DataNature } from '@/api/types'
import { useKeyboardWorkspace } from '@/composables/useKeyboardWorkspace'
import NatureBadge from '@/components/NatureBadge.vue'
import CnIcon from '@/components/CnIcon.vue'
import SearchSuggest from '@/components/SearchSuggest.vue'

const session = useSessionStore()
const scope = useScopeStore()
const route = useRoute()
const router = useRouter()

const mainEl = ref<HTMLElement | null>(null)
const menuBtn = ref<HTMLButtonElement | null>(null)
const mobileCloseBtn = ref<HTMLButtonElement | null>(null)
const sidebarCollapsed = ref(false)
const mobileNavOpen = ref(false)
const governanceOpen = ref(false)
const statusPanel = ref<HTMLDetailsElement | null>(null)
const statusToggle = ref<HTMLElement | null>(null)
const usePageSearch = computed(() => route.name === 'home' || route.name === 'search')
const viewKey = computed(() => route.name === 'search' ? 'search' : route.fullPath)

function focusMain() {
  mainEl.value?.focus()
}

async function toggleMobileNav() {
  if (mobileNavOpen.value) {
    await closeMobileNav()
    return
  }
  mobileNavOpen.value = true
  await nextTick()
  mobileCloseBtn.value?.focus()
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
let consistencyRequest = 0

const natureOptions: { value: DataNature; label: string }[] = [
  { value: 'REAL', label: '真实公开口径' },
  { value: 'SIMULATED', label: '模拟数据口径' },
  { value: 'MIXED', label: '混合口径' },
  { value: 'ALL', label: '全部口径（演示）' },
]

async function loadConsistency() {
  const request = ++consistencyRequest
  try {
    const view = await queryApi.consistency()
    if (request !== consistencyRequest) return
    serving.value = view.serving
    coreRevision.value = view.coreCatalogRevision ?? null
    publishedRevision.value = view.publishedRevision
    servingDetail.value = view.revisionGap?.blocked
      ? `检测到修订空洞：${view.revisionGap.detail}`
      : ''
  } catch {
    if (request !== consistencyRequest) return
    serving.value = null
    coreRevision.value = null
    publishedRevision.value = null
    servingDetail.value = '无法读取一致性状态：查询服务不可达或正在启动。'
  }
}

function refreshStatus(event: Event) {
  if ((event.currentTarget as HTMLDetailsElement).open) void loadConsistency()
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

const scopeLabel = computed(() => natureOptions.find((option) => option.value === scope.nature)?.label)
const statusLabel = computed(() => {
  if (serving.value === false) return '视图更新中'
  if (serving.value === null) return '水位未知'
  return '水位正常'
})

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
    if (statusPanel.value?.open) {
      statusPanel.value.open = false
      statusToggle.value?.focus()
      return true
    }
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
    <aside id="cn-main-navigation" class="cn-sidebar" aria-label="主导航">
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
          <CnIcon :name="sidebarCollapsed ? 'chevron-right' : 'chevron-left'" />
        </button>
        <button
          ref="mobileCloseBtn"
          type="button"
          class="cn-mobile-close"
          aria-label="关闭导航抽屉"
          @click="closeMobileNav(true)"
        >
          <CnIcon name="close" />
        </button>
      </div>

      <nav class="cn-side-nav">
        <div class="cn-nav-group">
          <div class="cn-nav-group-label">发现</div>
          <RouterLink to="/" exact-active-class="router-link-active" title="总览">
            <CnIcon name="home" />
            <span class="cn-nav-text">总览</span>
          </RouterLink>
          <RouterLink to="/search" title="成果检索">
            <CnIcon name="search" />
            <span class="cn-nav-text">成果检索</span>
          </RouterLink>
          <RouterLink to="/hotspots" title="关键词热点">
            <CnIcon name="trend" />
            <span class="cn-nav-text">关键词热点</span>
          </RouterLink>
          <RouterLink to="/organizations" title="机构清单">
            <CnIcon name="building" />
            <span class="cn-nav-text">机构</span>
          </RouterLink>
          <RouterLink to="/network" title="合作网络">
            <CnIcon name="network" />
            <span class="cn-nav-text">合作网络</span>
          </RouterLink>
        </div>

        <div class="cn-nav-group">
          <div class="cn-nav-group-label">学者工作台</div>
          <template v-if="session.authenticated">
            <RouterLink to="/portal" title="我的门户">
              <CnIcon name="user" />
              <span class="cn-nav-text">我的门户</span>
            </RouterLink>
            <RouterLink to="/portal/contributions" title="我的成果">
              <CnIcon name="file" />
              <span class="cn-nav-text">我的成果</span>
            </RouterLink>
            <RouterLink to="/portal/submissions" title="提交成果">
              <CnIcon name="plus" />
              <span class="cn-nav-text">提交成果</span>
            </RouterLink>
            <RouterLink to="/favorites" title="我的收藏">
              <CnIcon name="star" />
              <span class="cn-nav-text">我的收藏</span>
            </RouterLink>
            <RouterLink class="notif-link" to="/notifications" title="站内通知">
              <CnIcon name="bell" />
              <span class="cn-nav-text">通知</span>
              <span v-if="unreadNotifications !== null && unreadNotifications > 0" class="notif-badge">
                {{ unreadNotifications > 99 ? '99+' : unreadNotifications }}
              </span>
            </RouterLink>
            <RouterLink to="/portal/account" title="账号设置">
              <CnIcon name="settings" />
              <span class="cn-nav-text">账号设置</span>
            </RouterLink>
          </template>
          <template v-else>
            <RouterLink to="/login" title="登录学者工作台">
              <CnIcon name="login" />
              <span class="cn-nav-text">登录 / 认领门户</span>
            </RouterLink>
          </template>
        </div>

        <div class="cn-nav-group">
          <button
            class="cn-nav-disclosure"
            type="button"
            aria-label="治理与运维"
            title="治理与运维"
            aria-controls="cn-governance-links"
            :aria-expanded="governanceOpen"
            @click="governanceOpen = !governanceOpen"
          >
            <CnIcon name="shield" />
            <span class="cn-nav-text">治理与运维</span>
            <CnIcon class="cn-disclosure-chevron" :name="governanceOpen ? 'chevron-down' : 'chevron-right'" :size="13" />
          </button>
          <div v-show="governanceOpen" id="cn-governance-links" class="cn-disclosure-links">
            <RouterLink to="/ops" title="一致性与投递">
              <CnIcon name="activity" />
              <span class="cn-nav-text">一致性与投递</span>
            </RouterLink>
            <template v-if="session.authenticated">
              <RouterLink to="/todos" title="待办">
                <CnIcon name="list" />
                <span class="cn-nav-text">待办</span>
              </RouterLink>
              <RouterLink to="/review" title="审核工作台">
                <CnIcon name="check" />
                <span class="cn-nav-text">审核工作台</span>
              </RouterLink>
              <RouterLink to="/review/relations" title="关系争议">
                <CnIcon name="swap" />
                <span class="cn-nav-text">关系争议</span>
              </RouterLink>
              <RouterLink to="/governance" title="治理与去重">
                <CnIcon name="shield" />
                <span class="cn-nav-text">治理与去重</span>
              </RouterLink>
              <RouterLink to="/governance/submissions" title="待审成果">
                <CnIcon name="inbox" />
                <span class="cn-nav-text">待审成果</span>
              </RouterLink>
              <RouterLink to="/ingestion" title="采集任务">
                <CnIcon name="download" />
                <span class="cn-nav-text">采集任务</span>
              </RouterLink>
              <RouterLink to="/governance/citations" title="引用网络运维">
                <CnIcon name="quote" />
                <span class="cn-nav-text">引用网络</span>
              </RouterLink>
              <RouterLink to="/audit" title="审计日志">
                <CnIcon name="file" />
                <span class="cn-nav-text">审计日志</span>
              </RouterLink>
              <RouterLink to="/announcements" title="系统公告">
                <CnIcon name="flag" />
                <span class="cn-nav-text">系统公告</span>
              </RouterLink>
            </template>
          </div>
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
            aria-controls="cn-main-navigation"
            @click="toggleMobileNav"
          >
            <CnIcon name="menu" />
          </button>

          <SearchSuggest
            v-if="!usePageSearch"
            v-model="quickKeyword"
            :data-nature="scope.nature"
            aria-label="全局快速检索成果"
            placeholder="搜索题名、作者或 DOI"
            @submit="quickSearch"
            @pick="onPickSuggestion"
          />

          <div class="topbar-right">
            <details ref="statusPanel" class="cn-status" @toggle="refreshStatus">
              <summary ref="statusToggle" class="cn-status-trigger">
                <span class="cn-status-dot" :class="{ 'is-ready': serving === true, 'is-watch': serving === false }"></span>
                <span class="cn-status-scope">{{ scopeLabel }}</span>
                <span class="cn-status-text" role="status">{{ statusLabel }}</span>
                <CnIcon name="chevron-down" :size="13" />
              </summary>
              <div class="cn-status-panel">
                <label for="scope-select">数据口径</label>
                <select id="scope-select" :value="scope.nature" @change="onScopeChange">
                  <option v-for="option in natureOptions" :key="option.value" :value="option.value">
                    {{ option.label }}
                  </option>
                </select>
                <p v-if="scope.nature !== 'REAL'">当前口径可能包含模拟数据，请按所选口径解读统计。</p>
                <p v-if="serving === false">{{ servingDetail || '本地视图落后于权威要求，请稍后重试。' }}</p>
                <p v-else-if="serving === null">{{ servingDetail || '正在读取一致性状态。' }}</p>
                <dl class="cn-status-revisions">
                  <dt>已发布修订</dt><dd>{{ publishedRevision ?? '未知' }}</dd>
                  <dt>权威修订</dt><dd>{{ coreRevision ?? '未知' }}</dd>
                </dl>
              </div>
            </details>

            <template v-if="session.authenticated">
              <span class="small dim nowrap cn-session-name">{{ session.session?.displayName }}</span>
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

      <main
        id="main-content"
        ref="mainEl"
        class="page"
        :class="{ 'cn-reading-page': route.meta.publicDiscovery }"
        tabindex="-1"
      >
        <RouterView :key="viewKey" />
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
