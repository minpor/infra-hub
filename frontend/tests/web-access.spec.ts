import { expect, test } from '@playwright/test'

test('owner adds and revokes a GitHub account from Access settings', async ({ page }) => {
  const account = { githubId: '90210555', login: 'release-operator' }
  let accounts: typeof account[] = []
  await page.route('**/api/session', route => route.fulfill({ json: { login: 'fixture-owner', owner: true } }))
  await page.route('**/api/csrf', route => route.fulfill({ json: { token: 'csrf-fixture' } }))
  await page.route('**/api/web-access', async route => {
    if (route.request().method() === 'POST') {
      expect(route.request().postDataJSON()).toEqual({ login: '@release-operator' })
      expect(route.request().headers()['x-xsrf-token']).toBe('csrf-fixture')
      accounts = [account]
    }
    await route.fulfill({ json: accounts })
  })
  await page.route(`**/api/web-access/${account.githubId}/revoke`, async route => {
    expect(route.request().method()).toBe('POST')
    accounts = []
    await route.fulfill({ json: accounts })
  })
  await page.goto('/#settings/access')
  await expect(page.getByRole('heading', { name: 'Белый список GitHub' })).toBeVisible()
  await expect(page.getByText('@fixture-owner')).toBeVisible()
  await page.getByLabel('Логин GitHub').fill('@release-operator')
  await page.getByRole('button', { name: 'Добавить аккаунт' }).click()
  const row = page.getByRole('list', { name: 'Аккаунты с доступом' }).getByRole('listitem')
  await expect(row).toContainText('@release-operator')
  await page.reload()
  await expect(row).toContainText('90210555')
  await page.setViewportSize({ width: 360, height: 800 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  page.once('dialog', dialog => dialog.accept())
  await row.getByRole('button', { name: 'Отозвать доступ' }).click()
  await expect(row).toHaveCount(0)
  await expect(page.getByRole('status')).toContainText('Доступ отозван')
})

test('operator cannot open owner settings and returns to sign-in after revocation', async ({ page }) => {
  let revoked = false
  await page.route('**/api/session', route => route.fulfill({ json: { login: 'release-operator', owner: false } }))
  await page.route('**/api/projects', route => route.fulfill({ status: revoked ? 403 : 200, json: [] }))
  await page.goto('/#settings/access')
  const tabs = page.getByRole('navigation', { name: 'Разделы настроек' })
  await expect(tabs.getByRole('link', { name: 'Раннер' })).toHaveAttribute('aria-current', 'page')
  await expect(tabs.getByRole('link')).toHaveCount(1)
  await expect(page.getByRole('heading', { name: 'Белый список GitHub' })).toHaveCount(0)
  revoked = true
  await expect(page.getByRole('link', { name: 'Войти через GitHub' })).toBeVisible()
})
