import { test, expect, type Page } from '@playwright/test'

const buildId = '11111111-1111-4111-8111-111111111111'
function history(cpuCores = 4) {
  const now = Date.now()
  const samples = Array.from({ length: 81 }, (_, i) => ({ id: i + 1, observedAt: new Date(now - (80 - i) * 3000).toISOString(), buildId, projectName: 'Aukni', ref: 'dev', reading: { state: 'RUNNING', cpuCores: i === 80 ? cpuCores : 1 + (Math.sin(i / 6) + 1) * 2, cpuLimit: 8, memoryBytes: (3 + i / 80 * 3) * 2 ** 30, memoryLimitBytes: 12 * 2 ** 30, pids: 240 + i * 6.6, pidsLimit: 1536, oomKills: 0, pidLimitEvents: 0 } }))
  return { serverTime: new Date(now).toISOString(), intervalSeconds: 3, staleAfterSeconds: 15, latest: samples[samples.length - 1], samples }
}

async function base(page: Page) {
  await page.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname
    if (path === '/api/session') return route.fulfill({ json: { login: 'owner', owner: true } })
    if (path === '/api/runner-settings') return route.fulfill({ json: { cpus: 8, memoryGiB: 12, maxCpus: 20, maxMemoryGiB: 18, dependencyCacheEnabled: true, inherited: false } })
    if (path === '/api/overview') return route.fulfill({ json: {} })
    return route.fulfill({ json: [] })
  })
}

test('live charts update actual allocated utilization, offer history and fit mobile', async ({ page }) => {
  await base(page)
  let cpuCores = 4
  const periods: string[] = []
  await page.route('**/api/runner/metrics?*', route => {
    periods.push(new URL(route.request().url()).searchParams.get('minutes')!)
    return route.fulfill({ json: history(cpuCores) })
  })
  await page.goto('/#runner')
  const panel = page.getByRole('region', { name: 'Нагрузка раннера', exact: true })
  const cpu = panel.getByRole('figure', { name: 'График нагрузки: CPU', exact: true })
  await expect(cpu.locator('.runner-chart-value')).toHaveText('50%')
  await expect(cpu).toContainText('4 / 8 CPU')
  await expect(panel.getByRole('link', { name: /Aukni/ })).toHaveAttribute('href', `#builds/${buildId}`)
  await expect(panel.locator('svg')).toHaveCount(3)
  cpuCores = 6
  await expect(cpu.locator('.runner-chart-value')).toHaveText('75%', { timeout: 7000 })
  await expect(cpu).toContainText('6 / 8 CPU')
  await cpu.locator('svg').focus()
  await page.keyboard.press('Home')
  await expect(cpu.locator('.runner-chart-inspect')).toContainText('CPU')
  await panel.getByRole('button', { name: '15 мин', exact: true }).click()
  await expect.poll(() => periods).toContain('15')
  await expect(panel.getByRole('button', { name: '15 мин', exact: true })).toHaveAttribute('aria-pressed', 'true')
  await page.screenshot({ path: test.info().outputPath('desktop.png'), fullPage: true })
  await page.getByLabel('Language / Язык').selectOption('en')
  await expect(page.getByRole('heading', { name: 'Live utilization', exact: true })).toBeVisible()
  await expect(page.getByRole('figure', { name: 'Utilization chart: Processes and threads', exact: true })).toBeVisible()
  await page.setViewportSize({ width: 390, height: 844 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await page.screenshot({ path: test.info().outputPath('mobile.png'), fullPage: true })
})

test('connection failures preserve history and recovery can report verified idle', async ({ page }) => {
  await base(page)
  let fail = false, idle = false
  await page.route('**/api/runner/metrics?*', route => {
    if (fail) return route.fulfill({ status: 503, json: {} })
    const value = history()
    if (idle) Object.assign(value.latest, { buildId: null, projectName: null, ref: null, reading: { state: 'IDLE', cpuCores: 0, memoryBytes: 0, pids: 0 } })
    return route.fulfill({ json: value })
  })
  await page.goto('/#runner')
  const panel = page.getByRole('region', { name: 'Нагрузка раннера', exact: true })
  const cpu = panel.getByRole('figure', { name: 'График нагрузки: CPU', exact: true })
  await expect(cpu.locator('.runner-chart-value')).toHaveText('50%')
  fail = true
  await expect(panel).toContainText('Нет связи с раннером', { timeout: 7000 })
  await expect(cpu.locator('.runner-chart-value')).toHaveText('50%')
  await expect(cpu.locator('.chart-line')).toHaveCount(1)
  await expect(panel.getByRole('status')).toContainText('сохранена история')
  fail = false; idle = true
  await expect(panel.locator('.runner-live-state')).toHaveText('Раннер свободен', { timeout: 7000 })
  await expect(cpu.locator('.runner-chart-value')).toHaveText('0%')
  await expect(panel.getByRole('link', { name: /Aukni/ })).toHaveCount(0)
})

test('missing samples break chart lines and old measurements cannot look live', async ({ page }) => {
  await base(page)
  let empty = true
  await page.route('**/api/runner/metrics?*', route => {
    const value = history()
    if (empty) return route.fulfill({ json: { ...value, samples: [], latest: null } })
    value.samples[40].reading.state = 'UNAVAILABLE'
    for (const point of value.samples) point.observedAt = new Date(Date.parse(point.observedAt) - 30000).toISOString()
    return route.fulfill({ json: value })
  })
  await page.goto('/#runner')
  const panel = page.getByRole('region', { name: 'Нагрузка раннера', exact: true })
  await expect(panel).toContainText('История появится после подключения worker.')
  await expect(panel.locator('.chart-line')).toHaveCount(0)
  empty = false
  await expect(panel).toContainText('Нет связи с раннером', { timeout: 7000 })
  const cpu = panel.getByRole('figure', { name: 'График нагрузки: CPU', exact: true })
  await expect(cpu.locator('.chart-line')).toHaveCount(2)
  await expect(cpu.locator('.runner-chart-value')).toHaveText('50%')
})
