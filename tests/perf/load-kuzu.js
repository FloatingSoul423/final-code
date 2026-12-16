import { check, sleep } from 'k6'
import { SharedArray } from 'k6/data'
import exec from 'k6/execution'
import http from 'k6/http'
import { Counter, Trend } from 'k6/metrics'

const target = (__ENV.CN_TEST_QUERY_URL || '').replace(/\/$/, '')
const casesFile = __ENV.CN_TEST_CASES
const vus = Number(__ENV.CN_TEST_VUS || 1)
const maxP95 = Number(__ENV.CN_TEST_P95_MS || 500)
const maxErrorRate = Number(__ENV.CN_TEST_MAX_ERROR_RATE || 0.01)
const ramp = __ENV.CN_TEST_RAMP || '10s'
const duration = __ENV.CN_TEST_DURATION || '30s'
const timeout = __ENV.CN_TEST_TIMEOUT || '5s'
const think = Number(__ENV.CN_TEST_THINK_MS || 100)

function milliseconds(value) {
  const units = { h: 3600000, m: 60000, s: 1000, ms: 1 }
  const parts = [...value.matchAll(/(\d+(?:\.\d+)?)(ms|s|m|h)/g)]
  if (parts.map(m => m[0]).join('') !== value || !parts.length) {
    throw new Error(`无效时长 ${value}`)
  }
  return parts.reduce((sum, m) => sum + Number(m[1]) * units[m[2]], 0)
}

const rampMs = milliseconds(ramp)
const steadyMs = milliseconds(duration)

if (!/^https?:\/\/[^/]+(?:\/query)?$/.test(target) || !casesFile) {
  throw new Error('需要显式设置隔离测试的 CN_TEST_QUERY_URL 和 CN_TEST_CASES')
}
if (!Number.isInteger(vus) || vus < 1 || !Number.isFinite(maxP95) || maxP95 <= 0) {
  throw new Error('CN_TEST_VUS 必须为正整数，CN_TEST_P95_MS 必须为正数')
}
if (steadyMs <= 0 || !Number.isFinite(think) || think < 0 ||
    !Number.isFinite(maxErrorRate) || maxErrorRate <= 0 || maxErrorRate > 1) {
  throw new Error('稳定段时长、思考时间或允许错误率无效')
}

const samples = new SharedArray('固定公开查询集', () => {
  const rows = JSON.parse(open(casesFile))
  if (!Array.isArray(rows) || !rows.length) throw new Error('查询集必须包含至少一条用例')
  for (const row of rows) {
    const valid = row && (
      (row.kind === 'search' && typeof row.q === 'string' && row.q.trim()) ||
      (row.kind === 'work' && typeof row.id === 'string' && row.id.trim()) ||
      (row.kind === 'path' && typeof row.from === 'string' && row.from.trim() &&
        typeof row.to === 'string' && row.to.trim())
    )
    if (!valid || !['REAL', 'SIMULATED', 'MIXED', 'ALL'].includes(row.dataNature) ||
        (row.expectedStatus !== undefined && ![200, 404].includes(row.expectedStatus)) ||
        (row.minItems !== undefined && (!Number.isInteger(row.minItems) || row.minItems < 0)) ||
        (row.reachable !== undefined && typeof row.reachable !== 'boolean')) {
      throw new Error('查询集含无效的请求字段、数据性质或预期状态')
    }
  }
  return rows
})

export const options = {
  scenarios: {
    mixed_reads: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { target: vus, duration: ramp },
        { target: vus, duration },
        { target: 0, duration: '5s' },
      ],
    },
  },
  summaryTrendStats: ['count', 'avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'checks{phase:steady}': [`rate>${1 - maxErrorRate}`],
    'http_req_failed{phase:steady}': [`rate<${maxErrorRate}`],
    steady_requests: ['count>0'],
    steady_latency_ms: [`p(95)<${maxP95}`],
  },
}

const steadyRequests = new Counter('steady_requests')
const steadyCompletions = new Counter('steady_completions')
const steadyLatency = new Trend('steady_latency_ms', true)
const steadyBlocked = new Trend('steady_client_blocked_ms', true)
const steadyConnecting = new Trend('steady_client_connecting_ms', true)

function requestPath(sample) {
  const nature = `dataNature=${encodeURIComponent(sample.dataNature)}`
  const base = '/api/v1/public/search/indexed-achievements'
  switch (sample.kind) {
    case 'search':
      return `${base}?${nature}&q=${encodeURIComponent(sample.q)}&limit=20`
    case 'work':
      return `${base}/${encodeURIComponent(sample.id)}?${nature}`
    case 'path':
      return `/api/v1/public/network/path?${nature}&from=${encodeURIComponent(sample.from)}&to=${encodeURIComponent(sample.to)}`
  }
}

export default function () {
  const sample = samples[exec.scenario.iterationInTest % samples.length]
  const expected = sample.expectedStatus || 200
  const started = Date.now()
  const elapsed = started - exec.scenario.startTime
  const steady = elapsed >= rampMs && elapsed < rampMs + steadyMs
  const phase = steady ? 'steady' : 'ramp'
  const response = http.get(target + requestPath(sample), {
    redirects: 0,
    timeout,
    responseCallback: http.expectedStatuses(expected),
    tags: { name: sample.kind, scope: sample.dataNature, phase, expected_status: String(expected) },
  })
  check(response, {
    '状态码和业务码与查询集一致': (res) => {
      if (res.status !== expected) return false
      try {
        if (expected === 404) return res.json('code') === 'NOT_FOUND'
        if (res.json('code') !== 'OK') return false
        const data = res.json('data')
        if (sample.kind === 'search') return Array.isArray(data.items) && data.items.length >= (sample.minItems ?? 0)
        if (sample.kind === 'work') return data.id === sample.id
        return typeof data.reachable === 'boolean' && (sample.reachable === undefined || data.reachable === sample.reachable)
      } catch {
        return false
      }
    },
  }, { phase })
  if (steady) {
    const ended = Date.now()
    steadyRequests.add(1)
    steadyCompletions.add(ended - exec.scenario.startTime < rampMs + steadyMs ? 1 : 0)
    steadyLatency.add(ended - started)
    steadyBlocked.add(response.timings.blocked)
    steadyConnecting.add(response.timings.connecting)
  }
  if (think > 0) sleep(think / 1000)
}
