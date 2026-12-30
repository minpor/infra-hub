import { test, expect } from '@playwright/test'

test('owner can change retention and confirm a one-off run with the saved policy', async ({ page }) => {
  const view = { policy: { enabled: false, days: 14, keepVersions: 5, cacheGiB: 12 }, candidates: 31, running: false, requested: false,
    lastFinishedAt: '2026-12-29T04:11:00Z', lastError: null, lastCount: 6, freedBytes: 2 ** 31 }
  await page.route('**/api/session', route => route.fulfill({ json: { login: 'owner', owner: true } }))
  await page.route('**/api/image-cleanup', async route => {
    if (route.request().method() === 'POST') {
      expect(route.request().postDataJSON()).toEqual({ enabled: true, days: 21, keepVersions: 4, cacheGiB: 0 })
      view.policy = route.request().postDataJSON()
      view.candidates = 17
    }
    await route.fulfill({ json: view })
  })
  await page.route('**/api/image-cleanup/run', async route => {
    expect(route.request().postDataJSON()).toEqual(view.policy)
    view.requested = true
    await route.fulfill({ json: view })
  })
  await page.goto('/#settings/images')
  await expect(page.getByRole('heading', { name: 'Очистка образов' })).toBeVisible()
  await page.getByLabel('Срок хранения, дней').fill('21')
  await page.getByLabel('Оставлять версий').fill('4')
  await page.getByLabel('Кэш BuildKit').fill('0')
  await page.getByRole('switch', { name: 'Ежедневная очистка' }).check()
  await expect(page.getByRole('button', { name: 'Очистить сейчас' })).toBeDisabled()
  await page.getByRole('button', { name: 'Сохранить настройки' }).click()
  await expect(page.getByRole('status')).toContainText('Правила хранения сохранены')
  await expect(page.getByText('17', { exact: true })).toBeVisible()
  await page.screenshot({ path: '../.local/checks/cleanup.png', fullPage: true })
  await page.setViewportSize({ width: 360, height: 800 })
  await page.screenshot({ path: '../.local/checks/cleanup-mobile.png', fullPage: true })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await page.getByLabel('Language / Язык').selectOption('en')
  page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: 'Clean up now' }).click()
  await expect(page.getByRole('status')).toContainText('Cleanup requested')
  await expect(page.getByRole('button', { name: 'Clean up now' })).toBeDisabled()
})
