// 真实浏览器巡检会注册临时账号、提交一篇带唯一标记的论文，并批准这条提交。
// 默认只在本地运行。指定独立的远程测试环境时需设置 CN_ALLOW_REMOTE_WRITES=1。
import { randomUUID } from 'node:crypto'
import { mkdirSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import puppeteer from 'puppeteer-core'
import { adminPassword, chromePath, expectedResponse, isLocal, login, logout } from './browser.js'

const base = (process.env.CN_WEB || 'http://127.0.0.1:5173').replace(/\/+$/, '')
const origin = new URL(base).origin
if (!isLocal(base) && process.env.CN_ALLOW_REMOTE_WRITES !== '1') {
  throw new Error('成果巡检需要写入测试数据。远程测试环境须显式设置 CN_ALLOW_REMOTE_WRITES=1。')
}
const admin = process.env.CN_ADMIN_USER || 'cnadmin'
const adminPass = adminPassword(base)
const out = process.env.CN_SHOTS || fileURLToPath(new URL('./.shots/', import.meta.url))
mkdirSync(out, { recursive: true })

const stamp = randomUUID().replaceAll('-', '').slice(0, 16)
const username = 'uisub' + stamp
const password = 'UiSub9-' + randomUUID()
const title = '界面自检论文 ' + stamp
const reason = '界面自检材料已核对 ' + stamp
const submitPath = '/core/api/v1/account/submissions'
const searchPath = '/query/api/v1/public/search/achievements?q=' + encodeURIComponent(stamp) + '&size=5'
const errors = []
let passed = 0
let submissionCount = 0
let decisionCount = 0
let allowedDecision = ''

function check(name, ok) {
  if (!ok) throw new Error(name)
  passed++
  console.log('  PASS  ' + name)
}

const browser = await puppeteer.launch({
  executablePath: chromePath, headless: true, args: ['--disable-dev-shm-usage'],
})

try {
  const page = await browser.newPage()
  await page.setViewport({ width: 1440, height: 1100 })
  page.setDefaultTimeout(20000)
  page.on('pageerror', err => errors.push(err.message))
  page.on('console', msg => {
    // 资源响应按下方 URL 和状态码精确核对，避免把匿名 me 的 401 记两遍。
    if (msg.type() === 'error' && !msg.text().startsWith('Failed to load resource')) {
      errors.push(msg.text())
    }
  })
  page.on('response', response => {
    if (response.status() >= 400 && !expectedResponse(response)) {
      errors.push('HTTP ' + response.status() + ' ' + new URL(response.url()).pathname)
    }
  })
  page.on('requestfailed', request => {
    const failure = request.failure()?.errorText
    if (failure !== 'net::ERR_ABORTED') errors.push(failure + ' ' + new URL(request.url()).pathname)
  })

  // 双重隔离：按后端返回的 ID 定位审核表单，且仅放行本轮创建的提交及其首次批准。
  // 若页面回归导致误点其他卡片，写请求必须在到达服务端前被拦下。
  await page.setRequestInterception(true)
  page.on('request', request => {
    if (['GET', 'HEAD', 'OPTIONS'].includes(request.method())) return request.continue()
    const url = new URL(request.url())
    const path = url.pathname
    if (url.origin === origin && request.method() === 'POST') {
      if (/^\/core\/api\/v1\/auth\/(login|logout|register)$/.test(path)) return request.continue()
      let body
      try { body = JSON.parse(request.postData() || '{}') } catch { /* 非 JSON 的写入一律拦截 */ }
      if (path === submitPath && ++submissionCount === 1 && body?.type === 'PAPER' && body.title === title) {
        return request.continue()
      }
      if (path === allowedDecision && ++decisionCount === 1 && body?.decision === 'APPROVE' && body.reason === reason) {
        return request.continue()
      }
    }
    errors.push('已拦截非预期写入 ' + path)
    return request.abort('blockedbyclient')
  })

  async function go(path, selector) {
    await page.goto(base + path, { waitUntil: 'domcontentloaded', timeout: 60000 })
    if (new URL(page.url()).origin !== origin) throw new Error('巡检页面跳转到其他站点')
    await page.waitForSelector(selector, { visible: true })
  }

  async function postFromUi(path, action) {
    const [response] = await Promise.all([
      page.waitForResponse(r => new URL(r.url()).pathname === path && r.request().method() === 'POST'),
      action(),
    ])
    const payload = await response.json()
    if (!response.ok() || payload.code !== 'OK') {
      throw new Error(path + ' HTTP ' + response.status() + ' ' + payload.code)
    }
    return payload.data
  }

  // 先确认公开检索可用且没有重名数据，避免只启动了前端时留下无法完成审批的测试记录。
  const baseline = await fetch(base + searchPath, { signal: AbortSignal.timeout(15000), redirect: 'error' })
  check('公开检索已就绪且本次标记唯一', baseline.ok && (await baseline.json()).data?.total === 0)
  await go('/register', '#reg-username')
  await page.type('#reg-username', username)
  await page.type('#reg-display', '提交自检 ' + stamp)
  await page.type('#reg-password', password)
  await page.type('#reg-password2', password)
  const account = await postFromUi('/core/api/v1/auth/register', () => page.keyboard.press('Enter'))
  check('回车注册独立巡检账号', !!account.accountId)
  await login(page, base, username, password)
  await go('/portal/submissions', '#sub-title')
  await page.type('#sub-title', title)
  await page.type('#sub-venue', '界面自检期刊')
  await page.type('#sub-year', '2023')

  const extraFields = [['PATENT', 'applicationNo'], ['PROJECT', 'projectNo'], ['AWARD', 'awardName']]
  for (const [kind, field] of extraFields) {
    await page.click('#sub-type-' + kind)
    await page.waitForSelector('#sub-' + field, { visible: true })
    check(kind + ' 显示独立草稿，未提供论文提交入口', await page.evaluate(() =>
      !document.querySelector('#sub-title').value && !document.querySelector('#sub-submit') &&
      !document.querySelector('#sub-doi') && !!document.querySelector('#sub-draft-download'),
    ))
    await page.type('#sub-' + field, kind + '-' + stamp)
  }
  for (const [kind, field] of extraFields) {
    await page.click('#sub-type-' + kind)
    check(kind + ' 切换后保留原字段', await page.$eval('#sub-' + field, el => el.value) === kind + '-' + stamp)
  }
  await page.click('#sub-type-PAPER')
  await page.waitForSelector('#sub-submit:enabled')
  check('论文草稿保持完整，切换类型未写入后台', submissionCount === 0 &&
    await page.$eval('#sub-title', el => el.value) === title && await page.$eval('#sub-year', el => el.value) === '2023')

  const submitted = await postFromUi(submitPath, () => page.click('#sub-submit'))
  check('仅提交本次论文', submissionCount === 1 && /^sub_[a-zA-Z0-9_-]+$/.test(submitted.id) &&
    submitted.title === title && submitted.type === 'PAPER' && submitted.status === 'SUBMITTED')
  const row = '#submission-history tr[data-submission-id="' + submitted.id + '"]'
  await page.waitForSelector(row + '[data-status="SUBMITTED"]')
  check('提交后立即反馈待审核', await page.$eval('#sub-note', el => el.innerText.includes('已提交，待审核')))
  check('本条记录显示正确题名和待审核状态', await page.$eval(row, (el, expected) =>
    el.innerText.includes(expected) && el.innerText.includes('待审核') && !el.querySelector('a'), title))

  const hidden = await page.evaluate(async path => {
    const response = await fetch(path, { cache: 'no-store' })
    const result = await response.json()
    return response.ok && result.code === 'OK' && result.data?.total === 0 && result.data?.items?.length === 0
  }, searchPath)
  check('未审论文的唯一标记在公开检索中没有匹配项', hidden)

  await logout(page)
  await login(page, base, admin, adminPass)
  const input = '#reason-' + submitted.id
  await go('/governance/submissions', input)
  async function clickDecision(label) {
    await page.$eval(input, (field, expected, text) => {
      const article = field.closest('article')
      if (article?.querySelector('h2')?.textContent.trim() !== expected) throw new Error('提交编号与题名不匹配')
      const matches = [...article.querySelectorAll('button')].filter(button => button.textContent.trim() === text)
      if (matches.length !== 1 || matches[0].disabled) throw new Error('找不到唯一可用的审核按钮 ' + text)
      matches[0].click()
    }, title, label)
  }
  await clickDecision('驳回')
  await page.waitForFunction(() => document.querySelector('main')?.innerText.includes('必须写明原因'))
  check('空理由驳回被前端阻止，本条仍在队列', !errors.length && !!(await page.$(input)))
  await page.type(input, reason)
  allowedDecision = '/core/api/v1/admin/core/submissions/' + submitted.id + '/decision'
  const result = await postFromUi(allowedDecision, () => clickDecision('批准并建档'))
  allowedDecision = ''
  check('审批请求和建档结果均指向本次提交', decisionCount === 1 && result.status === 'APPROVED' && !!result.achievementId)
  await page.waitForSelector(input, { hidden: true })
  check('已批准的条目离开待审队列，页面显示建档编号', await page.evaluate(id => {
    const text = document.querySelector('main').innerText
    return text.includes('已通过并建档') && text.includes(id)
  }, result.achievementId))

  await logout(page)
  await login(page, base, username, password)
  await go('/portal/submissions', row + '[data-status="APPROVED"]')
  const href = '/achievements/' + result.achievementId
  check('作者看到本条审核结论、理由和对应成果链接', await page.$eval(row, (el, expected, reason, href) =>
    el.innerText.includes(expected) && el.innerText.includes('已通过并建档') &&
    el.innerText.includes(reason) && el.querySelector('a')?.getAttribute('href') === href, title, reason, href))
  // 单页跳转后只等待本成果的详情与关联请求。应用有常驻轮询，全页网络空闲不代表详情已就绪。
  const detailPath = '/core/api/v1/public' + href
  const [detail] = await Promise.all([
    ...['', '/citation-network', '/citations', '/related'].map(suffix =>
      page.waitForResponse(r => new URL(r.url()).pathname === detailPath + suffix)),
    page.click(row + ' a'),
  ])
  await page.waitForFunction((path, expected) =>
    location.pathname === path && document.querySelector('main h1')?.textContent.trim() === expected, {}, href, title)
  check('作者点击链接后打开本次登记的成果详情', detail.ok() && (await detail.json()).data?.id === result.achievementId)
  await page.screenshot({ path: join(out, 'submission.png') })
  check('全程无非预期 HTTP 错误、拦截写入或浏览器异常', errors.length === 0)
  console.log('共通过 ' + passed + ' 项断言')
} catch (error) {
  console.error('  FAIL  ' + error.message)
  for (const message of new Set(errors)) console.error('  - ' + message)
  process.exitCode = 1
} finally {
  await browser.close()
}
