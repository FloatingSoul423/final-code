// CognitaNexus 只读控件验收：按钮点下去，到底有没有反应。
//
// 与另外两个脚本的分工：
//   shoot-pages.mjs     —— 断言「页面画出了什么」，页面清单手写。
//   audit-site.mjs      —— 断言「链接指向的路由存不存在」，只点链接不点按钮。
//   本脚本（audit-controls）—— 断言「控件点下去有可观察的反应」。
//
// 为什么必须有这一层：链接、路由、渲染全对，也不代表功能可用。筛选条件改了不重新检索、
// 引用格式切换按钮点了文本不变、导出按钮点了没有任何请求——这些都是「页面看起来正常」的坏。
// 路由验收（audit-site）对这类问题完全无感。
//
// ⚠️ 只点**只读**控件。默认只检测本地整栈，页面上混着「执行合并」「停用任务」「驳回」这类
// 真实写操作。因此本脚本**不按文案猜**、也不做「把看得见的按钮都点一遍」：
// 每一项都由下面的 PROBES 白名单显式声明，点哪个控件、期望观察到什么，都写在代码里。
// 新增只读控件后再往白名单里加一条；不在白名单里的控件永远不会被点。
//
// 三条判定原则：
//   1. 「点完有反应」= 地址变了 / 正文变了 / 指定元素出现 / 期间有成功的请求。四者至少中一个，
//      并且要说清是哪一种。只说「没报错」等于什么都没验。
//   2. 控件不存在记「缺失」而**不**记通过。空集合判绿是这个仓库反复警惕的假绿；
//      「这一页本该有筛选按钮却没有」正是要发现的东西。
//   3. 控件存在但被禁用记「禁用」并附禁用原因（disabled 属性或页面上的提示文案）。
//      这些探针在动作前先满足启用条件，仍然禁用时计为失败。
//
// 运行（在 tests/ui 下）：
//   node audit-controls.mjs
//   CN_WEB=http://127.0.0.1:5173 node audit-controls.mjs
// 可覆盖：CN_CHROME / CN_WEB / CN_QUERY / CN_USER / CN_PASS / CN_OUT / CN_Q
import { mkdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import puppeteer from 'puppeteer-core'
import { adminPassword, chromePath, expectedResponse, login } from './browser.js'

const BASE = process.env.CN_WEB || 'http://127.0.0.1:5173'
const QUERY = process.env.CN_QUERY || 'http://127.0.0.1:8083'
const OUT = process.env.CN_OUT || fileURLToPath(new URL('./.audit/', import.meta.url))
const USER = process.env.CN_USER || 'cnadmin'
const PASS = process.env.CN_PASS || adminPassword(BASE)
// 翻页、全选和导出需要 11～5000 条结果，以免台账过小或命中导出上限。
const Q = process.env.CN_Q || 'graph'

mkdirSync(OUT, { recursive: true })
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

// ---------------------------------- 取真实标识 ----------------------------------
// 带参数的页面必须有真标识，否则验的是空态而不是功能。
async function sampleIds() {
  const get = (u) => fetch(u).then((r) => r.json()).catch(() => null)
  const ach = await get(`${QUERY}/api/v1/public/search/achievements?size=1&q=${encodeURIComponent(Q)}`)
  const sch = await get(`${QUERY}/api/v1/public/search/scholars?size=3`)
  return {
    achievementId: ach?.data?.items?.[0]?.id ?? '',
    scholarId: sch?.data?.items?.[0]?.scholarId ?? '',
    scholarName: sch?.data?.items?.[0]?.scholarName ?? '',
  }
}
const ids = await sampleIds()
console.log(
  `样本标识：成果 ${ids.achievementId || '(未取到)'} / 学者 ${ids.scholarId || '(未取到)'} / 关键词 ${Q}`,
)

// ---------------------------------- 浏览器 ----------------------------------
const browser = await puppeteer.launch({
  executablePath: chromePath,
  headless: true,
  args: ['--no-sandbox', '--disable-dev-shm-usage'],
  defaultViewport: { width: 1440, height: 1000 },
})
// 剪贴板权限：详情页的「复制」按钮要写剪贴板。不给权限时浏览器会拒绝，页面会打印
// 「浏览器拒绝了剪贴板写入」——那是环境限制，不是产品缺陷，两者必须能分开。
try {
  await browser
    .defaultBrowserContext()
    .overridePermissions(new URL(BASE).origin, ['clipboard-read', 'clipboard-write', 'clipboard-sanitized-write'])
} catch {
  /* 旧版 Chrome 不认 clipboard-sanitized-write，忽略即可 */
}
const bp = await browser.newPage()

/** 当前探针名，用于把控制台异常归到具体控件上。 */
let currentProbe = 'startup'
const softFindings = []
bp.on('console', (m) => {
  if (m.type() !== 'error') return
  const t = m.text()
  if (/Failed to load resource/.test(t)) return
  softFindings.push({ probe: currentProbe, kind: 'console.error', text: t.slice(0, 240) })
})
bp.on('pageerror', (e) =>
  softFindings.push({ probe: currentProbe, kind: 'pageerror', text: String(e.message).slice(0, 240) }),
)

/** 每个探针独立收集的响应与失败：只统计「点这一下」引起的流量，不把上个探针的错算在它头上。 */
let traffic = []
bp.on('response', (r) => {
  if (expectedResponse(r)) return
  traffic.push({ status: r.status(), url: r.url(), method: r.request().method() })
  if (r.status() >= 400) {
    softFindings.push({ probe: currentProbe, kind: `http-${r.status()}`, text: new URL(r.url()).pathname })
  }
})

bp.on('requestfailed', (r) => {
  softFindings.push({ probe: currentProbe, kind: 'requestfailed', text: `${new URL(r.url()).pathname} ${r.failure()?.errorText}` })
})

const snap = () =>
  bp.evaluate(() => {
    const main = document.querySelector('#main-content') || document.querySelector('main') || document.body
    return {
      url: location.pathname + location.search,
      text: (main.innerText || '').replace(/\s+/g, ' ').trim(),
    }
  })

/**
 * 按文案点按钮，**只在主内容区里找**。
 *
 * 为什么必须限定范围：页头有一个同名「检索」提交按钮（外壳的常驻检索框），它在 DOM 里排在
 * 主内容之前。第一版不限范围，排序探针点「检索」时点中了页头那个 —— 输入框是空的，于是地址
 * 变成不带任何条件的 /search，排序自然没写进去。把脚本自己点错元素报成产品缺陷，正是这个仓库
 * 最该避免的假红。
 *
 * 返回：
 *   字符串（点到的文案）= 已点击
 *   'disabled:文案'    = 存在但禁用
 *   null               = 主内容区里没有这个控件
 * 只认 button / a.btn：普通 <a> 是链接，归 audit-site.mjs 管。
 */
const clickText = (labels) =>
  bp.evaluate((labels) => {
    const main = document.querySelector('#main-content') || document.body
    const els = [...main.querySelectorAll('button, a.btn')]
    for (const el of els) {
      const t = el.textContent?.trim() || el.getAttribute('aria-label') || ''
      if (!labels.includes(t)) continue
      const box = el.getBoundingClientRect()
      if (!box.width || !box.height) continue // 不可见的不点：用户点不到，点了也证明不了可用
      if (el.disabled) return `disabled:${t}`
      el.click()
      return t
    }
    return null
  }, labels)

/** 主内容区里的选择器前缀。同上：页头还有「数据口径」下拉与检索框，不能让它们混进页面内的验收。 */
const IN = '#main-content '

/** 主内容区里某个选择器存在时返回 true。 */
const has = (sel) => bp.evaluate((s) => !!document.querySelector(s), sel)

const failures = () =>
  traffic.filter((t) => t.status >= 400).map((t) => `${t.status} ${new URL(t.url).pathname}`)

// 校验确切请求与筛选参数。列表恰好为空或内容相同时，文字差异不能证明筛选是否生效。
function requested(path, params = {}) {
  return traffic.some(({ status, url }) => {
    const target = new URL(url)
    return status >= 200 && status < 300 && target.pathname.endsWith(path) &&
      Object.entries(params).every(([key, value]) => target.searchParams.get(key) === value)
  })
}

currentProbe = '登录'
let loginResult
try {
  await login(bp, BASE, USER, PASS)
  await bp.waitForNetworkIdle({ idleTime: 300, timeout: 20000 })
  loginResult = { ok: true, landed: new URL(bp.url()).pathname, username: USER }
} catch (error) {
  loginResult = { ok: false, reason: error.message }
}
console.log(loginResult.ok ? 'OK   登录' : `FAIL 登录：${loginResult.reason}`)

// ---------------------------------- 探针执行器 ----------------------------------
const results = []

async function probe({ page, name, act, check }) {
  currentProbe = `${page} :: ${name}`
  let acted, before, after
  traffic = []
  try {
    await bp.goto(BASE + page, { waitUntil: 'domcontentloaded', timeout: 45000 })
    await bp.waitForSelector('#main-content > *', { timeout: 15000 })
    await bp.waitForNetworkIdle({ idleTime: 250, timeout: 20000 })
    before = await snap()
    if (new URL(bp.url()).pathname !== new URL(page, BASE).pathname) throw new Error(`意外跳转至 ${before.url}`)
    traffic = []
    acted = await act()
    await bp.waitForNetworkIdle({ idleTime: 250, timeout: 20000 })
    after = await snap()
  } catch (e) {
    acted = `err:${e.message}`
  }
  const errs = failures()

  let verdict
  if (acted === null) {
    verdict = { status: '缺失', ok: false, detail: '页面上找不到这个控件（或当前状态下不渲染）' }
  } else if (typeof acted === 'string' && acted.startsWith('disabled:')) {
    verdict = { status: '禁用', ok: false, detail: `控件存在但处于禁用状态（${acted.slice(9)}）` }
  } else if (typeof acted === 'string' && acted.startsWith('err:')) {
    verdict = { status: '异常', ok: false, detail: acted.slice(4) }
  } else {
    try {
      // check 允许是 async（要读 DOM 状态），必须 await，否则拿到的是 Promise，恒判失败。
      const r = await check(before, after, acted, errs)
      // check 可以覆盖状态名（例如「降级通过」）：ok 表示「行为符合设计」，状态名负责说清是哪一种符合。
      verdict = { status: r.status || (r.ok ? '通过' : '未达预期'), ok: r.ok, detail: r.detail }
    } catch (e) {
      verdict = { status: '异常', ok: false, detail: `校验抛错：${e.message}` }
    }
  }
  if (errs.length && verdict.ok) {
    // 反应对了但同时有失败请求，不能算通过：那可能是一次静默失败后的兜底渲染。
    verdict = { status: '未达预期', ok: false, detail: `${verdict.detail}；但期间有失败请求：${errs[0]}` }
  }
  results.push({ page, name, ...verdict, acted: String(acted), errs })
  console.log(
    `${verdict.ok ? 'OK  ' : 'FAIL'} ${page.padEnd(24)} ${name.padEnd(20)} ${verdict.status} — ${String(verdict.detail).slice(0, 110)}`,
  )
}

const hit = (s, re) => re.test(s)

// 页面内探针只允许读取，不允许真正提交注册、账号变更、认领或投稿。
// 目前 CSV、批量引用、审计和认领检索均走 GET。
await bp.setRequestInterception(true)
bp.on('request', (r) => {
  if (['GET', 'HEAD', 'OPTIONS'].includes(r.method())) return r.continue()
  return r.abort('blockedbyclient')
})

await probe({
  page: '/register',
  name: '注册密码不一致提示',
  act: async () => {
    await bp.type('#reg-password', 'test-phrase-001')
    await bp.type('#reg-password2', 'test-phrase-002')
    await bp.keyboard.press('Tab')
    return '输入两次不同密码'
  },
  check: (_, after) => ({
    ok: /不一致|不相同/.test(after.text) && !traffic.some((r) => r.method === 'POST'),
    detail: '确认密码不一致时行内提示，未发送注册请求',
  }),
})

await probe({
  page: '/portal/account',
  name: '新口令不一致时拦截',
  act: async () => {
    await bp.type('#pwd-current', 'ui-check-current')
    await bp.type('#pwd-new', 'ui-check-next-1')
    await bp.type('#pwd-confirm', 'ui-check-next-2')
    return '确认口令不一致'
  },
  check: async () => ({
    ok: await has('#pwd-confirm[aria-invalid="true"]') && await has('#pwd-mismatch[role="alert"]') &&
      await has('#pwd-submit:disabled'),
    detail: '检查行内告警与提交禁用状态',
  }),
})

await probe({
  page: '/portal/account',
  name: '邮箱验证码格式校验',
  act: async () => {
    if (await has('[aria-labelledby="email-title"] .badge.ok')) return 'verified'
    await bp.type('#bind-email', 'ui-check@example.invalid')
    await bp.type('#bind-email-code', '12345')
    const blocked = await has('#bind-email-submit:disabled')
    await bp.type('#bind-email-code', '6')
    return { blocked }
  },
  check: async (_, after, action) => {
    if (action === 'verified') {
      return {
        ok: after.text.includes('已验证') && !await has('#bind-email-request'),
        status: '已绑定状态核验', detail: '已绑定邮箱，核对验证状态，未请求或提交验证码',
      }
    }
    return {
      ok: action.blocked && await has('#bind-email-submit:enabled') && !traffic.some((r) => r.method === 'POST'),
      detail: '仅 6 位数字启用绑定按钮，未请求或提交验证码',
    }
  },
})

await probe({
  page: '/portal/account',
  name: '取消注销二次确认',
  act: async () => {
    if (!await has('#closure-open')) return null
    await bp.type('#closure-reason', '只读巡检，取消操作')
    await bp.click('#closure-open')
    await bp.waitForSelector('#closure-dialog[open] #closure-confirm', { visible: true, timeout: 3000 })
    const guarded = await has('#closure-dialog[open] #closure-submit:disabled')
    await bp.click('#closure-dismiss')
    return { guarded }
  },
  check: async (_, after, action) => ({
    ok: action.guarded && !await has('#closure-dialog[open]') && !traffic.some((r) => r.method === 'POST'),
    detail: '未输入确认文字时禁用提交，取消后返回账号设置',
  }),
})

await probe({
  page: '/portal',
  name: '查找并选中学者',
  act: async () => {
    if (!ids.scholarName) return null
    await bp.type('#claim-search', ids.scholarName)
    await bp.click('#claim-search-form button[type=submit]')
    const row = '#claim-results [data-scholar-id]'
    await bp.waitForSelector(`${row} button`, { visible: true, timeout: 10000 })
    const selected = await bp.$eval(row, (el) => el.dataset.scholarId)
    await bp.click(`${row} button`)
    return { selected }
  },
  check: async (_, after, { selected }) => ({
    ok: Boolean(selected) && requested('/public/search/scholars', { q: ids.scholarName }) &&
      (await bp.$eval('#claim-scholar', (el) => el.value)) === selected && await has('#claim-statement') &&
      await has('#claim-form .selected a[href^="/scholars/"]'),
    detail: '检索结果带入认领目标，未提交申请',
  }),
})

await probe({
  page: '/portal/submissions',
  name: '切换四类成果专属字段',
  act: async () => {
    for (const [type, field] of [['PATENT', 'applicationNo'], ['PROJECT', 'projectNo'], ['AWARD', 'awardName'], ['PAPER', 'venue']]) {
      const mode = `#sub-type-${type}`
      await bp.click(mode)
      await bp.waitForSelector(`#sub-${field}`, { visible: true, timeout: 3000 })
      if (!await has(`${mode}[aria-pressed="true"]`)) throw new Error(`${type} 没有正确选中`)
    }
    return '四类成果'
  },
  check: async () => ({
    ok: await has('#sub-submit') && !traffic.some((r) => r.method === 'POST'),
    detail: '四组专属字段与选中状态一致，返回论文表单',
  }),
})

await probe({
  page: '/favorites',
  name: '收藏列表与学者入口',
  act: async () => {
    const target = await bp.evaluate(() => {
      const main = document.querySelector('#main-content')
      const row = main.querySelector('.favorite-item')
      const link = row ? row.querySelector('a[href^="/scholars/"]') : main.querySelector('a[href*="scope=scholars"]')
      return link && link.getClientRects().length ? link.getAttribute('href') : null
    })
    if (!target) return null
    await bp.click(`#main-content a[href="${target}"]`)
    return { target }
  },
  check: (before, after, { target }) => ({
    ok: after.url === target && before.text !== after.text,
    detail: `从收藏列表或空态跳转到 ${after.url}`,
  }),
})

// ---------------------------------- 检索页（12 项） ----------------------------------
const SEARCH = `/search?q=${encodeURIComponent(Q)}`

await probe({
  page: SEARCH,
  name: '切换作用域到学者',
  act: () => clickText(['学者', '找学者']),
  check: (b, a) => ({
    ok: a.url.includes('scope=scholars') && a.text !== b.text && requested('/public/search/scholars'),
    detail: a.url.includes('scope=scholars')
      ? `地址写入 scope=scholars，正文由 ${b.text.length} 字变为 ${a.text.length} 字`
      : `点击后地址没有 scope=scholars，实际 ${a.url}`,
  }),
})

await probe({
  page: `${SEARCH}&scope=scholars`,
  name: '切回成果作用域',
  act: () => clickText(['成果', '成果检索']),
  check: (b, a) => ({
    ok: !a.url.includes('scope=scholars') && requested('/public/search/achievements'),
    detail: a.url.includes('scope=scholars') ? `仍是学者作用域，地址 ${a.url}` : `已回到成果作用域（${a.url}）`,
  }),
})

await probe({
  page: SEARCH,
  name: '展开筛选条件',
  act: () => clickText(['筛选条件', '高级筛选']),
  check: async (b, a) => {
    const shown = await has(`${IN}#tp`) && await has(`${IN}#org`) && await has(`${IN}#topic`) &&
      (await has(`${IN}#yf`) || await has(`${IN}.cn-composer button[aria-expanded]`))
    return { ok: shown, detail: shown ? '类型／年份／机构／领域筛选入口已出现' : '点击后筛选区没有渲染出来' }
  },
})

await probe({
  page: SEARCH,
  name: '类型筛选并应用',
  act: async () => {
    const opened = await clickText(['筛选条件', '高级筛选'])
    if (!['筛选条件', '高级筛选'].includes(opened)) return opened
    await sleep(500)
    const value = await bp.evaluate((s) => {
      const el = document.querySelector(s)
      return el ? ([...el.options].find((o) => o.value)?.value ?? null) : null
    }, `${IN}#tp`)
    if (!value) return null
    await bp.select(`${IN}#tp`, value)
    await sleep(300)
    const applied = await clickText(['应用筛选'])
    return applied === '应用筛选' ? { applied: value } : applied
  },
  check: (b, a, { applied }) => {
    const ok = new URL(a.url, BASE).searchParams.get('type') === applied && a.text !== b.text &&
      requested('/public/search/achievements', { type: applied })
    return {
      ok,
      detail: ok
        ? `地址写入 ${a.url.split('?')[1]?.slice(0, 80)}，结果区随之变化`
        : `地址未写入 type=（实际 ${a.url}）或结果没变`,
    }
  },
})

await probe({
  page: `${SEARCH}&type=PAPER`,
  name: '重置筛选条件',
  act: () => clickText(['重置']),
  check: (b, a) => ({
    ok: !/type=|yearFrom=|yearTo=|organization=|topic=/.test(a.url) && requested('/public/search/achievements'),
    detail: /type=/.test(a.url) ? `重置后条件仍在：${a.url}` : `条件已清空（${a.url}）`,
  }),
})

await probe({
  page: SEARCH,
  name: '排序切换后重新检索',
  act: async () => {
    // 限定主内容区：页头还有「数据口径」下拉，取错它会让本探针变成「改口径」而不是「改排序」。
    const sel = `${IN}select[aria-label="排序方式"]`
    const exists = await has(sel)
    if (!exists) return null
    const value = await bp.evaluate((s) => {
      const el = document.querySelector(s)
      return [...el.options].map((o) => o.value).find((v) => v && v !== 'relevance') ?? null
    }, sel)
    if (!value) return null
    await bp.select(sel, value)
    await sleep(300)
    const clicked = await clickText(['检索'])
    return clicked === '检索' ? { sort: value } : clicked
  },
  check: (b, a, acted) => {
    // 排序必须写进地址栏（页面把条件当唯一真相来源），否则分享出去的链接会丢排序。
    const want = acted?.sort
    const ok = want && a.url.includes(`sort=${encodeURIComponent(want)}`) && requested('/public/search/achievements', { sort: want })
    return { ok, detail: ok ? `排序 ${want} 已写入地址栏` : `地址里没有 sort=${want}（实际 ${a.url}）` }
  },
})

await probe({
  page: SEARCH,
  name: '翻到下一页',
  act: () => clickText(['下一页']),
  check: (b, a) => {
    const ok = new URL(a.url, BASE).searchParams.get('page') === '2' && b.text !== a.text &&
      requested('/public/search/achievements', { q: Q, page: '2' })
    return { ok, detail: ok ? '地址写入 page=2，结果列表已更换' : `翻页未生效（实际 ${a.url}）` }
  },
})

await probe({
  page: SEARCH,
  name: '全选本页',
  act: () => clickText(['全选本页']),
  check: (b, a) => {
    const n = Number(/已选 (\d+) 条/.exec(a.text)?.[1] ?? 0)
    return { ok: n > 0, detail: n > 0 ? `计数变为「已选 ${n} 条」` : '点击后「已选」计数仍为 0' }
  },
})

await probe({
  page: SEARCH,
  name: '清空已选',
  act: async () => {
    const all = await clickText(['全选本页'])
    if (all !== '全选本页') return all
    await sleep(600)
    return clickText(['清空'])
  },
  check: (b, a) => {
    const n = Number(/已选 (\d+) 条/.exec(a.text)?.[1] ?? -1)
    return { ok: n === 0, detail: n >= 0 ? `清空后计数为 ${n}` : '找不到「已选」计数' }
  },
})

await probe({
  page: SEARCH,
  name: '勾选单条成果',
  act: async () => {
    const clicked = await bp.evaluate(() => {
      const box = document.querySelector('.result-item input[type="checkbox"]')
      if (!box) return null
      box.click()
      return 'checkbox'
    })
    return clicked
  },
  check: (b, a) => {
    const n = Number(/已选 (\d+) 条/.exec(a.text)?.[1] ?? -1)
    return { ok: n === 1, detail: n >= 0 ? `勾选后计数为 ${n}` : '找不到「已选」计数' }
  },
})

await probe({
  page: SEARCH,
  name: '导出 CSV',
  act: () => clickText(['导出 CSV']),
  check: (b, a) => {
    // 导出走 fetch（拿到 blob 再触发下载），所以成功与否看请求状态，不看有没有落盘。
    const exported = requested('/search/achievements/export', { q: Q })
    const settled = hit(a.text, /导出 CSV/)
    return {
      ok: exported && settled,
      detail: exported
        ? `导出请求 ${traffic.find((t) => /export/i.test(t.url) && t.status < 400)?.status}，按钮回到「导出 CSV」`
        : `点下去没有发出导出请求（按钮文案：${settled ? '已复原' : '仍在导出中'}）`,
    }
  },
})

await probe({
  page: SEARCH,
  name: '批量导出引用',
  act: async () => {
    const sel = `${IN}select[aria-label="批量导出的引用格式"]`
    const exists = await has(sel)
    if (!exists) return null
    await bp.select(sel, 'bibtex')
    const all = await clickText(['全选本页'])
    if (all !== '全选本页') return all
    await sleep(700)
    const run = await clickText(['导出引用'])
    return run === '导出引用' ? '导出引用' : run
  },
  check: (b, a) => {
    const ok = requested('/public/citations/batch', { format: 'bibtex' }) && a.text.includes('导出引用')
    return {
      ok,
      detail: ok
        ? `引用导出请求 ${traffic.find((t) => /citation/i.test(t.url) && t.status < 400)?.status}，按钮回到「导出引用」`
        : `点下去没有发出引用导出请求（正文里是否出现报错：${hit(a.text, /失败|错误/) ? '是' : '否'}）`,
    }
  },
})

// ---------------------------------- 成果详情：引用格式（2 项） ----------------------------------
if (ids.achievementId) {
  const DETAIL = `/achievements/${ids.achievementId}`
  // 新版引用面板经 Teleport 放在 body 的 dialog 下，旧版直接内嵌在详情正文中。
  async function openCitation() {
    const tabs = '[aria-label="引用格式"] button[role="tab"]'
    if (await has(`#main-content ${tabs}`)) return '#main-content'
    if (await clickText(['导出引用']) !== '导出引用') throw new Error('找不到引用面板入口')
    const modal = 'dialog[data-testid="citation-modal"][open]'
    await bp.waitForSelector(`${modal} ${tabs}`, { visible: true, timeout: 5000 })
    return modal
  }
  await probe({
    page: DETAIL,
    name: '逐一切换引用格式',
    act: async () => {
      const scope = await openCitation()
      const tabs = await bp.$$(`${scope} [aria-label="引用格式"] button[role="tab"]`)
      const n = tabs.length
      if (!n) return null
      const texts = []
      for (const tab of tabs) {
        await tab.click()
        if (!await tab.evaluate((el) => el.getAttribute('aria-selected') === 'true')) throw new Error('引用格式没有选中')
        texts.push(await bp.$eval(`${scope} pre.pre[aria-live]`, (el) => el.innerText.trim()))
      }
      return { count: n, texts }
    },
    check: (b, a, acted) => {
      const empty = acted.texts.filter((t) => !t).length
      const distinct = new Set(acted.texts).size
      return {
        ok: empty === 0 && acted.count >= 4 && distinct === acted.count,
        detail:
          `切换 ${acted.count} 种格式：空文本 ${empty} 个、互不相同 ${distinct} 种` +
          (empty ? `；空的是第 ${acted.texts.map((t, i) => (t ? null : i + 1)).filter(Boolean).join(',')} 个` : ''),
      }
    },
  })

  await probe({
    page: DETAIL,
    name: '复制引用文本',
    act: async () => {
      const scope = await openCitation()
      const button = `${scope} [aria-label="引用格式"] button:not([role="tab"])`
      if (!await has(button)) return null
      await bp.click(button)
      return scope
    },
    check: async (b, a, scope) => {
      const note = await bp.evaluate((root) => {
        const ps = [...document.querySelectorAll(`${root} p`)]
        const p = ps.find((x) => /已复制|剪贴板/.test(x.textContent || ''))
        return p ? p.textContent.trim() : ''
      }, scope)
      if (/已复制/.test(note)) return { ok: true, detail: `页面提示「${note}」` }
      if (/剪贴板/.test(note)) {
        // 站点以 http 暴露（不是 HTTPS），浏览器按规范把 window.isSecureContext 置为 false，
        // Clipboard API 必然被拒。页面此时给出的是「浏览器拒绝了剪贴板写入，请手动选中复制」——
        // 这是**设计好的降级路径**，按钮的反应（提示文案）是正确且可观察的，不该报成缺陷。
        // 但它确实不是「复制成功」，所以单独给一个状态，别混进「通过」里去。
        return { ok: true, status: '降级通过', detail: `非 HTTPS 下浏览器拒绝写剪贴板，页面按设计提示「${note}」` }
      }
      return { ok: false, detail: '点击后没有任何剪贴板相关提示' }
    },
  })
} else {
  results.push({ page: '/achievements/:id', name: '引用格式', status: '无法验证', ok: false, detail: '未取到成果标识' })
}

// ---------------------------------- 关系网络（1 项） ----------------------------------
if (ids.scholarId) {
  await probe({
    page: `/network?scholarId=${encodeURIComponent(ids.scholarId)}`,
    name: '重新加载关系网络',
    act: async () => {
      await bp.select(`${IN}#depth`, '1')
      const clicked = await clickText(['加载网络'])
      return clicked
    },
    check: async (b, a) => {
      const nodes = await bp.evaluate(() => document.querySelectorAll('#main-content .graph-wrap svg circle').length)
      const danger = await bp.evaluate(
        () => document.querySelector('.notice.danger')?.textContent?.trim().slice(0, 80) ?? '',
      )
      const ok = requested('/network/graph', { scholarId: ids.scholarId, depth: '1' }) && !danger &&
        (nodes > 0 || await has('#main-content .empty'))
      return {
        ok,
        detail: danger
          ? `页面报错「${danger}」`
          : `图请求成功，画布上 ${nodes} 个节点${nodes === 0 ? '（该学者没有合作关系数据，属数据现状）' : ''}`,
      }
    },
  })
} else {
  results.push({ page: '/network', name: '重新加载关系网络', status: '无法验证', ok: false, detail: '未取到学者标识' })
}

// ---------------------------------- 通知（2 项） ----------------------------------
await probe({
  page: '/notifications',
  name: '通知类型筛选',
  act: async () => {
    const sel = `${IN}.notif-kind`
    const exists = await has(sel)
    if (!exists) return null
    const alt = await bp.evaluate((s) => {
      const el = document.querySelector(s)
      return [...el.options].map((o) => o.value).find(Boolean) ?? null
    }, sel)
    if (!alt) return null
    await bp.select(sel, alt)
    return { kind: alt }
  },
  check: async (b, a, acted) => ({
    ok: requested('/api/v1/notifications', { kind: acted.kind }) && await bp.evaluate(() => {
      const label = document.querySelector('.notif-kind').selectedOptions[0].textContent.trim()
      const rows = [...document.querySelectorAll('.notif-item')]
      return rows.length > 0 && rows.every((row) => row.querySelector('.meta').innerText.includes(label))
    }),
    detail: `按「${acted.kind}」重新读取通知`,
  }),
})

await probe({
  page: '/notifications',
  name: '只看未读切换',
  act: () => clickText(['只看未读', '显示全部通知']),
  check: async (b, a, acted) => ({
    ok: requested('/api/v1/notifications', { unreadOnly: 'true' }) && a.text.includes('显示全部通知') &&
      !await has('.notif-item:not(.unread)') && await has('.notif-toolbar [aria-pressed="true"]'),
    detail: `点击「${acted}」后应仅请求未读通知，并提供返回全部的操作`,
  }),
})

// ---------------------------------- 审计（1 项） ----------------------------------
await probe({
  page: '/audit',
  name: '审计对象类型筛选',
  act: async () => {
    // 必须限定主内容区：页头「数据口径」下拉也是 <select>，取第一个会取到它，
    // 于是「按对象类型筛选」变成「换数据口径」，表格内容当然也跟着变——测的却不是这件事。
    const sel = `${IN}select:has(option[value=ACHIEVEMENT])`
    const exists = await has(sel)
    if (!exists) return null
    const value = await bp.evaluate((s) => {
      const el = document.querySelector(s)
      return el ? ([...el.options].map((o) => o.value).find(Boolean) ?? null) : null
    }, sel)
    if (!value) return null
    await bp.select(sel, value)
    await sleep(300)
    const clicked = await clickText(['查询'])
    return clicked === '查询' ? { value } : clicked
  },
  check: (b, a, acted) => {
    const ok = requested('/admin/core/audit', { targetType: acted.value })
    return { ok, detail: ok ? `按对象类型「${acted.value}」查询已返回结果` : `审计请求未成功或未传入所选对象类型` }
  },
})

// ---------------------------------- 关键词热点（1 项） ----------------------------------
await probe({
  page: '/hotspots',
  name: '统计热点',
  act: async () => {
    await bp.type('#hs-from', '2020')
    return clickText(['统计热点'])
  },
  check: (b, a, acted) => {
    const ok = requested('/analytics/keywords', { yearFrom: '2020' })
    return { ok, detail: ok ? `点击「${acted}」后按 2020 年起统计` : '统计请求未成功或未传入年份' }
  },
})

// ---------------------------------- 门户贡献（1 项） ----------------------------------
await probe({
  page: '/portal/contributions',
  name: '学者门户选择及认领入口',
  act: async () => {
    const sel = `${IN}#portal-pick`
    const opts = await bp.evaluate((s) => {
      const el = document.querySelector(s)
      return el ? [...el.options].map((o) => o.value) : []
    }, sel)
    if (opts.length === 0) {
      // 无授权时只有申请入口。实际访问该入口并确认能检索，不把缺少选择器误报为故障。
      const link = `${IN}a[href="/portal"]`
      if (!await has(link)) return null
      await bp.click(link)
      return 'claim'
    }
    if (opts.length === 1) return 'single'
    await bp.select(sel, opts[1])
    return { picked: opts[1] }
  },
  check: async (b, a, acted) => {
    if (acted === 'claim') return {
      ok: b.text.includes('没有生效的学者门户') && a.url === '/portal' && await has('#claim-search'),
      status: '无授权入口核验',
      detail: '无已授权门户，核对认领入口及其落地表单，未执行多门户切换',
    }
    const selected = await bp.$eval('#portal-pick', (el) => el.value)
    const bound = await bp.$eval('#contribution-list', (el) => el.dataset.portalId)
    if (acted === 'single') return {
      ok: Boolean(selected) && selected === bound,
      status: '单门户核验',
      detail: '只有一个生效门户，核对所选门户与结果区绑定，未执行多门户切换',
    }
    return {
      ok: selected === acted.picked && bound === selected && requested('/account/contributions', { scholarId: selected }),
      detail: '检查所选门户、请求参数和结果区绑定',
    }
  },
})

await browser.close()

// ---------------------------------- 汇总 ----------------------------------
const bad = results.filter((r) => !r.ok)
const byPage = new Map()
for (const r of results) {
  if (!byPage.has(r.page)) byPage.set(r.page, [])
  byPage.get(r.page).push(r)
}

console.log('\n=== 只读控件验收 ===')
console.log(`共 ${results.length} 项：通过 ${results.length - bad.length}，未通过 ${bad.length}`)
for (const r of bad) console.log(`  ✗ [${r.page}] ${r.name} — ${r.status}：${r.detail}`)
if (softFindings.length) {
  console.log('\n=== 运行期异常 ===')
  for (const f of softFindings.slice(0, 20)) console.log(`  [${f.probe}] ${f.kind} ${f.text}`)
}

const report = {
  generatedAt: new Date().toISOString(),
  base: BASE,
  keyword: Q,
  login: loginResult,
  results,
  softFindings,
}
writeFileSync(join(OUT, 'controls.json'), JSON.stringify(report, null, 2))

const md = [
  `# 只读控件验收（${BASE}）`,
  '',
  `- 生成时间：${report.generatedAt}`,
  `- 登录：${loginResult.ok ? `通过（${loginResult.username}）` : `未通过 — ${loginResult.reason}`}`,
  `- 探针：${results.length} 项，通过 ${results.length - bad.length}，未通过 ${bad.length}`,
  `- 检索关键词：${Q}`,
  '',
  '## 边界',
  '',
  '> 只点**只读**控件，且只点本脚本白名单里显式声明的那几项。写操作（合并、停用、驳回、保存）一律不碰。',
  '> 因此「通过」的含义是：这一点有可观察的反应且没有失败请求，不等于该功能在所有数据下都对。',
  '',
  '| 页面 | 控件 | 结果 | 证据 |',
  '| --- | --- | --- | --- |',
  ...results.map(
    (r) => `| ${r.page} | ${r.name} | ${r.status} | ${String(r.detail).replace(/\|/g, '/')} |`,
  ),
  '',
  '## 未通过项',
  '',
  ...(bad.length === 0
    ? ['无']
    : bad.map((r) => `- ${r.page} 的「${r.name}」：${r.status} — ${r.detail}`)),
  '',
  '## 运行期异常',
  '',
  ...(softFindings.length === 0 ? ['无'] : softFindings.map((f) => `- [${f.probe}] ${f.kind}：${f.text}`)),
].join('\n')
writeFileSync(join(OUT, 'controls.md'), md)

console.log(`\n报告：${join(OUT, 'controls.md')}`)
process.exitCode = loginResult.ok && !bad.length && !softFindings.length ? 0 : 1
