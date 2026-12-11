// 学者门户「资料自助维护」的浏览器级验证。
//
// 这条链路只有真实环境能验：认领 → 授权 → 编辑 → 公开页可见。用假数据跑单测可以覆盖校验规则，
// 但回答不了三个问题：
//   1. 只有该门户的管理者才看得到编辑区（而不是所有登录用户都看得到）；
//   2. 保存后公开页真的变了（写成功但读不到，等于没生效）；
//   3. 头像上传走的是浏览器的 multipart，而不是被前端悄悄转成 JSON。
//
// 前置：整栈已启动，且管理员账号可用。
// 副作用：会新建一个自检账号、认领一位未认领的学者并写入简介/主页/头像/置顶。
// 运行（在 tests/ui 下）：node check-scholar-profile.mjs
// 可覆盖：CN_CHROME、CN_WEB、CN_QUERY、CN_ADMIN_USER、CN_ADMIN_PASS、CN_SHOTS。
import { mkdirSync, writeFileSync } from 'node:fs'
import { randomUUID } from 'node:crypto'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import puppeteer from 'puppeteer-core'

import { chromePath, expectedResponse, adminPassword, login, logout, isLocal } from './browser.js'

const BASE = (process.env.CN_WEB || 'http://127.0.0.1:5173').replace(/\/+$/, '')
const QUERY = process.env.CN_QUERY || 'http://127.0.0.1:8083'
const ADMIN_USER = process.env.CN_ADMIN_USER || 'cnadmin'
const ADMIN_PASS = adminPassword(BASE)
if (!isLocal(BASE) && process.env.CN_ALLOW_REMOTE_WRITES !== '1') {
  throw new Error('此巡检会注册、认领并编辑测试档案，远程测试须显式设置 CN_ALLOW_REMOTE_WRITES=1。')
}
const OUT = process.env.CN_SHOTS || fileURLToPath(new URL('./.shots/', import.meta.url))

const results = []
function check(name, ok, detail = '') {
  results.push({ name, ok: !!ok })
  console.log((ok ? '  PASS  ' : '  FAIL  ') + name + (detail ? '  -> ' + detail : ''))
}


const browser = await puppeteer.launch({
  executablePath: chromePath,
  headless: true,
  args: ['--no-sandbox', '--disable-dev-shm-usage'],
})
async function run() {
  const page = await browser.newPage()
  await page.setViewport({ width: 1440, height: 1100 })

  let anonymousProbe = ''
  const errors = []
  page.on('console', (msg) => {
    if (msg.type() !== 'error') return
    const text = msg.text()
    if (/Failed to load resource/.test(text)) return
    errors.push('console: ' + text)
  })
  page.on('pageerror', (err) => errors.push('pageerror: ' + err.message))
  page.on('response', (res) => {
    if (res.request().method() === 'PUT' && new URL(res.url()).pathname === anonymousProbe && [401, 403].includes(res.status())) return
    if (res.status() >= 400 && !expectedResponse(res)) errors.push(`http ${res.status()}: ${res.url()}`)
  })

  mkdirSync(OUT, { recursive: true })

  /** 在页面上下文里发请求：这样 Cookie 与 CSRF 的取值方式与真实前端一致。 */
  async function api(path, { method = 'GET', body } = {}) {
    return page.evaluate(
      async (path, method, body) => {
        const needCsrf = method !== 'GET'
        let token = ''
        if (needCsrf) {
          await fetch('/core/api/v1/auth/csrf', { credentials: 'same-origin' })
          const match = document.cookie
            .split(';')
            .map((part) => part.trim())
            .find((part) => part.startsWith('XSRF-TOKEN='))
          token = match ? decodeURIComponent(match.slice('XSRF-TOKEN='.length)) : ''
        }
        const init = { method, credentials: 'same-origin', headers: { Accept: 'application/json' } }
        if (token) init.headers['X-XSRF-TOKEN'] = token
        if (body !== undefined) {
          init.headers['Content-Type'] = 'application/json'
          init.body = JSON.stringify(body)
        }
        const response = await fetch(path, init)
        const text = await response.text()
        let payload = {}
        try {
          payload = text ? JSON.parse(text) : {}
        } catch {
          payload = { raw: text.slice(0, 120) }
        }
        return { status: response.status, payload }
      },
      path,
      method,
      body,
    )
  }

  /**
   * 按可见文案点按钮。
   *
   * 不能用 `button.btn.primary` 取第一个：页面上的主按钮不止一个（保存资料、保存置顶），
   * 顺序由模板决定，将来在上面插一个按钮，这条脚本就会去点别的按钮而「成功」地什么也没保存。
   */
  async function clickButton(text) {
    const buttons = await page.$$('button')
    for (const button of buttons) {
      const label = await button.evaluate((el) => el.textContent.trim())
      if (label.includes(text)) {
        await button.click()
        return true
      }
    }
    return false
  }

  // ---- 1. 造一个真实认领链：新账号认领一位未认领学者，管理员批准 ----
  await page.goto(BASE + '/', { waitUntil: 'networkidle2', timeout: 60000 })

  const stamp = Date.now().toString(36)
  const username = 'uismoke' + stamp
  const password = 'UiSmoke9-' + randomUUID()

  const registered = await api('/core/api/v1/auth/register', {
    method: 'POST',
    body: { username, password, displayName: '界面自检 ' + stamp },
  })
  check('注册自检账号', registered.status === 200 || registered.status === 201, registered.status)

  // 找一位未认领学者：从检索接口取候选，再逐个看认领状态。
  let scholarId = ''
  let scholarName = ''
  for (let pageNo = 1; pageNo <= 3 && !scholarId; pageNo += 1) {
    const listing = await fetch(
      `${QUERY}/api/v1/public/search/scholars?q=&size=20&page=${pageNo}`,
    ).then((r) => r.json())
    for (const row of listing.data.items) {
      const detail = await api(`/core/api/v1/public/scholars/${row.scholarId}`)
      const status = detail.payload?.data?.claimedStatus
      if (status === 'UNCLAIMED' && row.qualifiedAchievementCount >= 2) {
        // 数据库的大小写规则和同名排序可能不同，先确认该学者能在首屏被准确选中。
        for (const term of new Set([row.scholarName, row.scholarName.split(/\s+/).at(-1)])) {
          const url = new URL('/api/v1/public/search/scholars', QUERY)
          url.search = new URLSearchParams({ q: term, size: '5', dataNature: 'REAL' })
          const matches = await fetch(url).then(response => response.json())
          if (matches.data.items.some(item => item.scholarId === row.scholarId)) {
            scholarName = term
            scholarId = row.scholarId
            break
          }
        }
        if (scholarId) break
      }
    }
  }
  check('找到一位未认领学者', !!scholarId, scholarId)

  if (!scholarId) throw new Error('需要一位至少有两项成果的未认领学者。')
  const loggedIn = await login(page, BASE, username, password)
  check('自检账号可登录', loggedIn, page.url())

  await page.goto(BASE + '/portal', { waitUntil: 'networkidle2' })
  await page.type('#claim-search', scholarName)
  await page.keyboard.press('Enter')
  const select = '[data-scholar-id="' + scholarId + '"] button'
  await page.waitForSelector(select, { visible: true })
  await page.click(select)
  await page.waitForSelector('#claim-form .selected')
  await page.type('#claim-statement', '本地界面自检 ' + stamp)
  const [claimResponse] = await Promise.all([
    page.waitForResponse(r => new URL(r.url()).pathname === '/core/api/v1/account/claims' && r.request().method() === 'POST'),
    page.click('#claim-form button[type=submit]'),
  ])
  const claim = (await claimResponse.json()).data
  if (!claim?.id || claim.scholarId !== scholarId) throw new Error('认领结果与所选学者不一致，停止审核')
  const claimId = claim.id
  await page.waitForSelector('[data-claim-id="' + claimId + '"] .timeline')
  check('通过页面提交认领申请并显示进度', claimResponse.ok(), claim.status)

  // 仅上传脚本生成的测试图片。真实材料不得出现在测试仓库或截图中。
  const png = Buffer.from(await page.evaluate(() => {
    const canvas = document.createElement('canvas')
    canvas.width = canvas.height = 16
    const context = canvas.getContext('2d')
    context.fillStyle = '#016a71'
    context.fillRect(0, 0, 16, 16)
    return canvas.toDataURL('image/png').split(',')[1]
  }), 'base64')
  const pngPath = join(OUT, 'avatar-' + stamp + '.png')
  writeFileSync(pngPath, png)
  const proof = await page.waitForSelector('#evidence-' + claimId)
  await proof.uploadFile(pngPath)
  await page.click('#claim-detail-' + claimId + ' button[type=submit]')
  const proofLink = await page.waitForSelector('#claim-detail-' + claimId + ' .evidence-list a')
  const content = await proofLink.evaluate(async link => {
    const response = await fetch(link.href)
    return response.ok ? [...new Uint8Array(await response.arrayBuffer())] : []
  })
  check('认领申请的证明可下载且与上传内容一致', Buffer.from(content).equals(png))

  await logout(page)
  await login(page, BASE, ADMIN_USER, ADMIN_PASS)
  const approved = await api(`/core/api/v1/admin/core/claims/${claimId}/decision`, {
    method: 'POST',
    body: { decision: 'APPROVE', reason: '界面自检授权' },
  })
  check('管理员批准认领', approved.status === 200 && approved.payload?.data?.status === 'APPROVED', approved.payload?.data?.status)
  await logout(page)

  await login(page, BASE, username, password)

  // 仅操作本轮注册账号的审核通知和收藏。
  await page.goto(BASE + '/notifications', { waitUntil: 'networkidle2' })
  await page.waitForSelector('.notif-item.unread')
  await clickButton('只看未读')
  await page.waitForSelector('.notif-item.unread .actions button:not(:disabled)')
  await clickButton('标记已读')
  await page.waitForSelector('.inbox .empty')
  check('标为已读后立即离开未读列表', (await page.$('.notif-item')) === null)
  await clickButton('显示全部通知')
  await page.waitForSelector('.notif-item:not(.unread) .actions button:not(:disabled)')
  page.once('dialog', dialog => dialog.accept())
  await page.click('.notif-item .actions button')
  await page.waitForSelector('.inbox .empty')
  check('归档后列表清空', (await page.$('.notif-item')) === null)

  await page.goto(BASE + '/portal/contributions', { waitUntil: 'networkidle2' })
  await page.waitForSelector('[data-contribution-id]')
  check('授权后可核对本人的成果关系', await page.$eval('#portal-pick', el => el.value) === scholarId)
  const favoritePath = '/core/api/v1/account/favorites/' + encodeURIComponent(scholarId)
  const added = await api(favoritePath, { method: 'POST' })
  if (!added.payload?.data?.favorited) throw new Error('创建本轮收藏样本失败')
  await page.goto(BASE + '/favorites', { waitUntil: 'networkidle2' })
  const favorite = await page.waitForSelector('.favorite-item a')
  check('收藏链接指向本次认领的学者', await favorite.evaluate(a => a.pathname) === '/scholars/' + scholarId)
  await page.click('.favorite-item button')
  await page.waitForSelector('.favorites .empty')
  check('取消收藏后服务端同步更新', (await api(favoritePath)).payload?.data?.favorited === false)

  // ---- 2. 档案页出现编辑区 ----
  await page.goto(BASE + '/scholars/' + scholarId, { waitUntil: 'networkidle2', timeout: 60000 })
  await page.waitForSelector('h1', { timeout: 20000 })
  const hasEditor = await page
    .waitForSelector('#profile-summary', { timeout: 15000 })
    .then(() => true)
    .catch(() => false)
  check('认领人能看到资料编辑区', hasEditor)
  if (!hasEditor) {
    const probe = await api(`/core/api/v1/account/scholars/${scholarId}/profile`)
    console.log('  诊断：直接请求编辑视图 ->', probe.status)
    console.log('  诊断：页面运行期错误 ->', errors.slice(-4).join(' | '))
  }

  // ---- 3. 改简介与主页 ----
  const summary = '界面自检写入的研究简介 ' + stamp
  const homepage = 'https://example.edu/~uismoke-' + stamp
  await page.$eval('#profile-summary', (el) => (el.value = ''))
  await page.type('#profile-summary', summary)
  await page.$eval('#profile-homepage', (el) => (el.value = ''))
  await page.type('#profile-homepage', homepage)
  const clickedSave = await clickButton('保存资料')
  check('找到「保存资料」按钮', clickedSave)
  await page.waitForFunction(
    (text) => document.body.innerText.includes(text),
    { timeout: 20000 },
    '资料已保存并立即生效',
  ).catch(() => null)
  const saved = await page.evaluate(() => document.body.innerText.includes('资料已保存并立即生效'))
  check('保存资料成功', saved)

  await page.reload({ waitUntil: 'networkidle2' })
  await page.waitForSelector('h1', { timeout: 20000 })
  const shownSummary = await page.evaluate(() => document.body.innerText)
  check('刷新后简介已更新', shownSummary.includes(summary), shownSummary.includes(summary) ? '' : '未找到简介')
  check('首页链接指向填写的主页', (await page.$$eval('a', (as) => as.map((a) => a.href))).some((h) => h === homepage))

  // ---- 4. 上传头像（真实 multipart）----
  const fileInput = await page.$('#profile-avatar')
  await fileInput.uploadFile(pngPath)
  await page.waitForFunction(() => document.body.innerText.includes('头像已更新'), { timeout: 20000 }).catch(() => null)
  check('上传头像成功', await page.evaluate(() => document.body.innerText.includes('头像已更新')))

  const avatarSrc = await page
    .waitForFunction(() => document.querySelector('img.scholar-avatar')?.getAttribute('src') || '', {
      timeout: 20000,
    })
    .then((handle) => handle.jsonValue())
    .catch(() => '')
  check('页头显示头像图片', !!avatarSrc && avatarSrc.includes('/avatar'), avatarSrc)

  // 头像必须真的能取到字节：只断言 <img> 存在，图裂了也会通过。
  const avatarOk = await page.evaluate(async (src) => {
    const response = await fetch(src, { credentials: 'same-origin' })
    const buffer = await response.arrayBuffer()
    return { status: response.status, type: response.headers.get('content-type'), size: buffer.byteLength }
  }, avatarSrc)
  check(
    '头像地址返回真实图片字节',
    avatarOk.status === 200 && (avatarOk.type || '').startsWith('image/') && avatarOk.size > 50,
    `${avatarOk.status} ${avatarOk.type} ${avatarOk.size}B`,
  )

  // ---- 5. 置顶代表作 ----
  const boxes = await page.$$('.featured-picker input[type=checkbox]')
  check('可置顶的候选非空', boxes.length >= 2, boxes.length)
  if (boxes.length >= 2) {
    await boxes[0].click()
    await boxes[1].click()
    await page.waitForFunction(() => document.querySelectorAll('.featured-option .badge').length === 2)
    const ranks = await page.$$eval('.featured-option .badge', (nodes) => nodes.map((n) => n.textContent.trim()))
    check('勾选后标出名次', ranks[0] === '第 1 条' && ranks[1] === '第 2 条', ranks.join(' / '))

    const clickedFeatured = await clickButton('保存置顶')
    check('找到「保存置顶」按钮', clickedFeatured)
    await page.waitForFunction(() => document.body.innerText.includes('置顶已更新'), { timeout: 20000 }).catch(() => null)
    check('保存置顶成功', await page.evaluate(() => document.body.innerText.includes('置顶已更新')))

    await page.reload({ waitUntil: 'networkidle2' })
    await page.waitForSelector('.featured-list', { timeout: 20000 }).catch(() => null)
    const featuredCount = await page.$$eval('.featured-list li', (nodes) => nodes.length).catch(() => 0)
    check('公开页出现置顶代表作', featuredCount === 2, featuredCount)
    await page.screenshot({ path: join(OUT, 'scholar-profile.png'), fullPage: false })
  }

  // ---- 6. 匿名访客看不到编辑区 ----
  await logout(page)
  await page.goto(BASE + '/scholars/' + scholarId, { waitUntil: 'networkidle2', timeout: 60000 })
  await page.waitForSelector('h1', { timeout: 20000 })
  check('匿名访客看不到资料编辑区（入口隐藏，且服务端也会拒绝写入）', (await page.$('#profile-summary')) === null)

  // 这次写入必须被拒绝，因此它的 401 不参与「全程无 4xx」的判定。
  anonymousProbe = '/core/api/v1/account/scholars/' + scholarId + '/profile'
  const anonymousWrite = await api(`/core/api/v1/account/scholars/${scholarId}/profile`, {
    method: 'PUT',
    body: { researchSummary: '匿名写入' },
  })
  check('匿名写入被服务端拒绝', anonymousWrite.status === 401 || anonymousWrite.status === 403, anonymousWrite.status)

  check('全程无控制台错误、无 4xx/5xx（未登录读会话除外）', errors.length === 0, errors.slice(0, 3).join(' | '))
}

try {
  await run()
} finally {
  await browser.close()
}

const failed = results.filter((r) => !r.ok)
console.log(`\n结果：${results.length - failed.length}/${results.length} 通过`)
if (failed.length) {
  console.log('失败项：\n' + failed.map((f) => '  - ' + f.name).join('\n'))
  process.exitCode = 1
}
