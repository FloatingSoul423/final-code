<script setup lang="ts">
/**
 * 合作网络页。
 *
 * 三个刻意的设计：
 *
 * 1. **不提供「全图」入口**。图必须从一个学者出发并按深度展开，因为一张没有起点的全网图既
 *    无法阅读，也会把「两个人之间有路径」误读成「他们合作过」——路径与直连是两件事。
 * 2. **路径结果单独讲清「几跳」**。1 跳与 3 跳在学术含义上完全不同：前者是直接合作，后者只是
 *    通过中间人可达。界面把跳数放在最显眼处，并在多跳时明确写「不是直接合作」。
 * 3. **超限与超时如实报告**。图太大时返回的是明确的「范围过大，请先缩小」而不是一张被静默
 *    截断的图——被截断的图会让人以为「这个人只有这些合作者」。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { publicApi, queryApi } from '@/api'
import type { CooperationGraph, PathResult } from '@/api/types'
import { describeError } from '@/composables/useAsync'
import { useScopeStore } from '@/stores/scope'
import BarList from '@/components/BarList.vue'
import CnIcon from '@/components/CnIcon.vue'
import CoauthorGraph from '@/components/CoauthorGraph.vue'
import NatureBadge from '@/components/NatureBadge.vue'

const route = useRoute()
const scope = useScopeStore()

const scholarId = ref(String(route.query.scholarId ?? ''))
const depth = ref(1)
const loadedCenter = ref('')
const centerName = ref('')
const profileCollaborators = ref<{ label: string; to: string; value: number; hint?: string }[]>([])
const profileLoading = ref(false)
const profileError = ref('')
let graphRequest = 0
let pathRequest = 0

const graph = ref<CooperationGraph | null>(null)
const graphLoading = ref(false)
const graphError = ref('')
const graphErrorCode = ref('')

const pathFrom = ref(String(route.query.scholarId ?? ''))
const pathTo = ref('')
const path = ref<PathResult | null>(null)
const pathLoading = ref(false)
const pathError = ref('')
const pathErrorCode = ref('')

function pathName(id: string) {
  return path.value?.pathNodes.find((node) => node.scholarId === id)?.scholarName ?? id
}

/** 供选择：从检索接口取一批学者，避免手输 id。 */
const candidates = ref<{ scholarId: string; scholarName: string }[]>([])
const candidatesLoading = ref(false)

const graphTruncated = computed(
  () => graph.value !== null && (graph.value.truncated === true || graph.value.withinLimits === false),
)

async function loadCandidates() {
  candidatesLoading.value = true
  try {
    const page = await queryApi.searchScholars({ dataNature: scope.nature, size: 50 })
    candidates.value = page.items.map((item) => ({
      scholarId: item.scholarId,
      scholarName: item.scholarName,
    }))
  } catch {
    // 候选列表拿不到不影响核心功能：仍可手输 id。这里不把它显示成页面级错误。
    candidates.value = []
  } finally {
    candidatesLoading.value = false
  }
}

async function loadProfileCollaborators(id: string, request: number) {
  profileLoading.value = true
  profileError.value = ''
  profileCollaborators.value = []
  try {
    const view = await publicApi.scholar(id)
    if (request !== graphRequest) return
    const metrics = view.metrics as {
      topCoauthors?: { scholarId: string; displayName?: string; organizationName?: string; sharedAchievements: number }[]
    } | undefined
    profileCollaborators.value = (metrics?.topCoauthors ?? []).map((item) => ({
      label: item.displayName || item.scholarId,
      to: '/scholars/' + encodeURIComponent(item.scholarId),
      value: item.sharedAchievements,
      hint: item.organizationName,
    }))
  } catch (cause) {
    if (request === graphRequest) profileError.value = describeError(cause).message
  } finally {
    if (request === graphRequest) profileLoading.value = false
  }
}

async function loadGraph() {
  const id = scholarId.value.trim()
  const request = ++graphRequest
  if (!id) {
    graphError.value = '请先指定一个起始学者。'
    graphErrorCode.value = ''
    graph.value = null
    graphLoading.value = false
    profileLoading.value = false
    profileError.value = ''
    profileCollaborators.value = []
    loadedCenter.value = ''
    return
  }
  loadedCenter.value = id
  void loadProfileCollaborators(id, request)
  graphLoading.value = true
  graphError.value = ''
  graphErrorCode.value = ''
  try {
    const data = await queryApi.graph({
      scholarId: id,
      depth: depth.value,
      dataNature: scope.nature,
    })
    if (request !== graphRequest) return
    graph.value = data
    centerName.value = data.nodes.find((node) => node.scholarId === id)?.scholarName ?? ''
  } catch (cause) {
    if (request !== graphRequest) return
    const described = describeError(cause)
    graphError.value = described.message
    graphErrorCode.value = described.code
    graph.value = null
  } finally {
    if (request === graphRequest) graphLoading.value = false
  }
}

async function findPath() {
  const from = pathFrom.value.trim()
  const to = pathTo.value.trim()
  const request = ++pathRequest
  if (!from || !to) {
    pathError.value = '请填写起点与终点学者标识。'
    path.value = null
    pathLoading.value = false
    return
  }
  path.value = null
  pathLoading.value = true
  pathError.value = ''
  pathErrorCode.value = ''
  try {
    const result = await queryApi.shortestPath({
      from,
      to,
      dataNature: scope.nature,
    })
    if (request === pathRequest) path.value = result
  } catch (cause) {
    if (request !== pathRequest) return
    const described = describeError(cause)
    pathError.value = described.message
    pathErrorCode.value = described.code
    path.value = null
  } finally {
    if (request === pathRequest) pathLoading.value = false
  }
}

function useAsStart(id: string) {
  scholarId.value = id
  pathFrom.value = id
  loadGraph()
}

onMounted(() => {
  void loadCandidates()
  if (scholarId.value) void loadGraph()
})

watch(() => scope.nature, () => {
  void loadCandidates()
  if (loadedCenter.value) void loadGraph()
  if (path.value || pathLoading.value) void findPath()
})
</script>

<template>
  <div>
    <header class="cn-public-head">
      <h1>合作网络</h1>
      <p>查看学者的共同成果、论文合作图和最短路径证据。</p>
    </header>

    <div class="panel">
      <div class="panel-head">
        <h2>从一位学者开始</h2>
        <span class="small dim">口径 <NatureBadge :nature="scope.nature" /></span>
      </div>
      <div class="panel-body">
        <div class="grid cols-3">
          <div class="field cn-network-seed">
            <label for="sid">起始学者</label>
            <input
              id="sid"
              v-model="scholarId"
              type="text"
              placeholder="学者标识，例如 sch_..."
              @keyup.enter="loadGraph"
            />
          </div>
          <div class="field">
            <label for="depth">展开深度</label>
            <select id="depth" v-model.number="depth">
              <option :value="1">1 跳（直接合作者）</option>
              <option :value="2">2 跳</option>
            </select>
          </div>
        </div>

        <div class="btn-row cn-network-actions">
          <button class="btn primary" :disabled="graphLoading" @click="loadGraph">加载网络</button>
          <span class="small dim">
            <template v-if="candidatesLoading">正在读取学者候选…</template>
            <template v-else-if="candidates.length">
              或从下列学者中选：
              <button
                v-for="item in candidates.slice(0, 8)"
                :key="item.scholarId"
                class="cn-pill"
                @click="useAsStart(item.scholarId)"
              >
                {{ item.scholarName }}
              </button>
            </template>
          </span>
        </div>

      </div>
    </div>

    <section v-if="loadedCenter" class="panel" aria-label="四类共同成果">
      <div class="panel-head">
        <h2>共同成果合作者</h2>
        <span class="tiny dim">论文、专利、项目、获奖 · 学者档案口径</span>
      </div>
      <div class="panel-body">
        <p v-if="profileLoading" role="status">正在读取学者档案…</p>
        <p v-else-if="profileError" class="notice warn">{{ profileError }}</p>
        <BarList v-else :items="profileCollaborators" empty-text="这位学者的档案暂无合格共同成果统计。" />
      </div>
    </section>

    <div v-if="graphErrorCode === 'GRAPH_SCOPE_TOO_LARGE'" class="notice warn">
      <strong>该子图超出可展示范围。</strong>
      {{ graphError }}
      请减少展开跳数，或更换起始学者。
    </div>
    <div v-else-if="graphErrorCode === 'GRAPH_TIMEOUT'" class="notice warn">
      <strong>图计算超出时间预算。</strong>{{ graphError }}
    </div>
    <div v-else-if="graphError" class="notice danger">
      <strong>读取失败：</strong>{{ graphError }}
      <div class="tiny mono cn-network-note">错误码 {{ graphErrorCode }}</div>
    </div>

    <div v-if="graphLoading" class="panel">
      <div class="loading"><span class="spinner"></span> 正在计算子图…</div>
    </div>

    <template v-if="graph && !graphLoading">
      <div v-if="graphTruncated" class="notice warn">
        该子图已被限制在展示上限内，<strong>图上不是全部合作者</strong>。请缩小深度或收窄筛选条件后重新查看。
      </div>

      <div v-if="graph.nodes.length === 0" class="panel">
        <div class="empty">
          当前口径下未找到这位学者的合格论文合作关系。
        </div>
      </div>

      <div v-else class="panel">
        <div class="panel-head">
          <h2>
            论文合作图
            <span v-if="centerName" class="dim cn-network-note">（{{ centerName }}）</span>
          </h2>
          <span class="small dim mono">
            {{ graph.nodes.length }} 位学者 · {{ graph.edges.length }} 条边 · 修订 {{ graph.publishedRevision }}
          </span>
        </div>
        <div class="panel-body">
          <CoauthorGraph
            :nodes="graph.nodes"
            :edges="graph.edges"
            :center-id="loadedCenter"
            :edge-rule="graph.edgeRule"
          />
        </div>
      </div>
    </template>

    <div class="panel">
      <div class="panel-head">
        <h2>论文合作最短路径</h2>
        <span class="tiny faint">每一跳由共同发表的合格论文提供证据</span>
      </div>
      <div class="panel-body">
        <div class="grid cols-2">
          <div class="field">
            <label for="pf">起点学者</label>
            <input id="pf" v-model="pathFrom" type="text" placeholder="sch_..." />
          </div>
          <div class="field">
            <label for="pt">终点学者</label>
            <input id="pt" v-model="pathTo" type="text" placeholder="sch_..." />
          </div>
        </div>
        <div class="btn-row">
          <button class="btn primary" :disabled="pathLoading" @click="findPath">查找最短路径</button>
          <button
            v-if="graph"
            class="btn"
            :disabled="graph.nodes.length < 2"
            @click="pathTo = graph.nodes.find((n) => n.scholarId !== loadedCenter)?.scholarId ?? ''"
          >
            用当前图中的一位合作者填入终点
          </button>
        </div>

        <div v-if="pathError" class="notice danger cn-network-result">
          <strong>查询失败：</strong>{{ pathError }}
        </div>

        <p v-else-if="pathLoading" role="status">正在计算最短路径…</p>
        <div v-else-if="path" class="cn-network-result">
          <div v-if="!path.reachable" class="notice warn">
            <strong>当前搜索范围内未找到路径。</strong>
            <div v-if="path.note" class="tiny dim cn-network-note">{{ path.note }}</div>
          </div>
          <div v-else>
            <div class="cn-network-path-head">
              <strong v-if="path.hops === 0">同一学者（0 跳）</strong>
              <strong v-else-if="path.hops === 1">直接论文合作（1 跳）</strong>
              <strong v-else>经中间学者可达（{{ path.hops }} 跳）</strong>
              <span class="tiny dim">修订 {{ path.publishedRevision }}</span>
            </div>
            <ol class="cn-path-nodes" aria-label="路径学者">
              <li v-for="(nodeId, index) in path.path" :key="nodeId">
                <CnIcon v-if="index > 0" name="arrow-right" :size="14" />
                <RouterLink :to="{ name: 'scholar', params: { id: nodeId } }">{{ pathName(nodeId) }}</RouterLink>
              </li>
            </ol>

            <h3 v-if="path.hops > 0">逐跳论文证据</h3>
            <ol v-if="path.hopEvidence?.length" class="cn-evidence-list">
              <li v-for="hop in path.hopEvidence" :key="hop.from + ':' + hop.to + ':' + hop.workId">
                <div class="tiny dim">{{ pathName(hop.from) }} 与 {{ pathName(hop.to) }}</div>
                <RouterLink :to="{ name: 'achievement', params: { id: hop.workId } }">
                  {{ hop.title || hop.workId }}
                </RouterLink>
              </li>
            </ol>
            <p v-else-if="path.hops > 0" class="tiny dim">本次响应未提供逐跳证据。</p>

            <p class="tiny dim cn-network-note">{{ path.pathRule }}</p>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.cn-network-seed {
  grid-column: span 2;
}

.cn-network-actions,
.cn-network-result {
  margin-top: 14px;
}

.cn-network-note {
  margin-top: 6px;
  font-weight: 400;
}

.cn-network-path-head,
.cn-path-nodes,
.cn-path-nodes li {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.cn-path-nodes {
  list-style: none;
  margin: 10px 0 16px;
  padding: 0;
}

.cn-path-nodes a,
.cn-evidence-list a {
  overflow-wrap: anywhere;
}

.cn-evidence-list {
  padding-left: 22px;
}

.cn-evidence-list li {
  padding: 7px 0;
  border-bottom: 1px solid var(--cn-hairline-soft);
}

@media (max-width: 640px) {
  .cn-network-seed {
    grid-column: auto;
  }
}
</style>
