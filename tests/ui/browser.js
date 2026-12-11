import { execFileSync } from 'node:child_process'
import { existsSync } from 'node:fs'
import { join } from 'node:path'

export const chromePath = process.env.CN_CHROME || [
  'C:/Program Files/Google/Chrome/Application/chrome.exe',
  'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
  join(process.env.LOCALAPPDATA || '', 'Google/Chrome/Application/chrome.exe'),
  '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser',
].find(path => existsSync(path))

export function isLocal(base) {
  return ['localhost', '127.0.0.1', '[::1]'].includes(new URL(base).hostname)
}

export function adminPassword(base) {
  const pass = process.env.CN_ADMIN_PASS || process.env.ADMIN_PASS || process.env.CN_PASS
  if (pass) return pass
  if (!isLocal(base)) throw new Error('请用 CN_ADMIN_PASS 指定巡检账号口令。')
  return 'cn-admin-Dev-2026'
}

// 只放行对应端点的预期鉴权状态。服务故障、其它路径的未授权响应仍然报错。
export function expectedResponse(response) {
  const path = new URL(response.url()).pathname
  const status = response.status()
  return (status === 401 && path === '/core/api/v1/auth/me') ||
    ([401, 403].includes(status) && path.startsWith('/core/internal/')) ||
    (status === 403 && response.request().method() === 'GET' &&
      /^\/core\/api\/v1\/account\/scholars\/[^/]+\/profile$/.test(path))
}

export async function login(page, base, user, pass) {
  await page.goto(base + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  await page.waitForSelector('#login-username', { visible: true, timeout: 20000 })
  if (new URL(page.url()).origin !== new URL(base).origin) throw new Error('登录页已跳转到其他站点')
  for (const [selector, value] of [['#login-username', user], ['#login-password', pass]]) {
    await page.$eval(selector, el => el.select())
    await page.type(selector, value)
  }
  const [response] = await Promise.all([
    page.waitForResponse(r => new URL(r.url()).pathname === '/core/api/v1/auth/login' &&
      r.request().method() === 'POST', { timeout: 20000 }),
    page.keyboard.press('Enter'),
  ])
  if (!response.ok()) throw new Error('登录失败，HTTP ' + response.status())
  await page.waitForFunction(() => location.pathname !== '/login', { timeout: 20000 })
  if ((await response.json()).data?.mustChangePassword) {
    throw new Error('巡检账号需要先修改初始密码，请使用已完成改密的账号。')
  }
  return true
}

export async function logout(page) {
  const [response] = await Promise.all([
    page.waitForResponse(r => new URL(r.url()).pathname === '/core/api/v1/auth/logout' &&
      r.request().method() === 'POST', { timeout: 15000 }),
    page.evaluate(() => {
      const button = [...document.querySelectorAll('button')].find(b => b.textContent.trim() === '退出')
      if (!button) throw new Error('未找到退出按钮')
      button.click()
    }),
  ])
  if (!response.ok()) throw new Error('退出失败，HTTP ' + response.status())
  await page.waitForFunction(() => ![...document.querySelectorAll('button')].some(b => b.textContent.trim() === '退出'))
}

// 可指定样本 ID 复跑，无需在浏览器巡检机安装数据库客户端。
export function sampleId(variable, sql) {
  if (process.env[variable]) return process.env[variable]
  const legacy = 'D:/dev-tools/pgsql/bin/psql.exe'
  const psql = process.env.CN_PSQL || (existsSync(legacy) ? legacy : 'psql')
  const env = { ...process.env, PGCLIENTENCODING: 'UTF8' }
  const host = env.PGHOST || '127.0.0.1'
  if (!env.PGPASSWORD && ['127.0.0.1', 'localhost'].includes(host)) env.PGPASSWORD = 'cn_core_app_dev'
  return execFileSync(psql, [
    '-X', '-w', '-h', host, '-p', env.PGPORT || '5432', '-U', env.PGUSER || 'core_app',
    '-d', env.PGDATABASE || 'core_db', '-At', '-v', 'ON_ERROR_STOP=1', '-c', sql,
  ], { env, encoding: 'utf8', timeout: 20000 }).trim()
}
