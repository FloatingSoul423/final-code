import { check, sleep } from 'k6'
import { SharedArray } from 'k6/data'
import exec from 'k6/execution'
import http from 'k6/http'

const target = (__ENV.CN_TEST_QUERY_URL || '').replace(/\/$/, '')
const casesFile = __ENV.CN_TEST_CASES
const vus = Number(__ENV.CN_TEST_VUS || 1)
const maxP95 = Number(__ENV.CN_TEST_P95_MS || 500)
const duration = __ENV.CN_TEST_DURATION || '30s'

if (!/^https?:\/\/[^/]+(?:\/query)?$/.test(target) || !casesFile) {
  throw new Error('需要显式设置隔离测试的 CN_TEST_QUERY_URL 和 CN_TEST_CASES')
}
if (!Number.isInteger(vus) || vus < 1 || !Number.isFinite(maxP95) || maxP95 <= 0) {
  throw new Error('CN_TEST_VUS 必须为正整数，CN_TEST_P95_MS 必须为正数')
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
        (row.expectedStatus !== undefined && ![200, 404].includes(row.expectedStatus))) {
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
        { target: vus, duration: __ENV.CN_TEST_RAMP || '10s' },
        { target: vus, duration },
        { target: 0, duration: '5s' },
      ],
    },
  },
  summaryTrendStats: ['count', 'avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    checks: ['rate>0.99'],
    http_req_failed: ['rate<0.01'],
    http_req_duration: [`p(95)<${maxP95}`],
  },
}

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
  const response = http.get(target + requestPath(sample), {
    redirects: 0,
    timeout: '5s',
    responseCallback: http.expectedStatuses(expected),
    tags: { name: sample.kind, scope: sample.dataNature },
  })
  check(response, {
    '状态码和业务码与查询集一致': (res) => {
      if (res.status !== expected) return false
      try {
        if (expected === 404) return res.json('code') === 'NOT_FOUND'
        const data = res.json('data')
        if (sample.kind === 'search') return Array.isArray(data.items)
        if (sample.kind === 'work') return data.id === sample.id
        return typeof data.reachable === 'boolean'
      } catch {
        return false
      }
    },
  })
  sleep(0.1)
}
