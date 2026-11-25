import { expect, test } from '@playwright/test'

test('owner saves, reveals and grants one personal secret through MCP settings', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 900 })
  let items: {id: string; name: string; version: string; updatedAt: string}[] = []
  const value = 'fixture line one\nfixture line two'
  let issuedGrant: unknown
  await page.route('**/api/**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    if (path === '/api/session') return route.fulfill({ json: { login: 'owner' } })
    if (path === '/api/csrf') return route.fulfill({ json: { token: 'fixture-csrf' } })
    if (path === '/api/overview') return route.fulfill({ json: {} })
    if (path === '/api/personal-secrets') return route.fulfill({ json: { configured: true, items } })
    if (path === '/api/personal-secrets/FIXTURE_TOKEN') {
      expect(request.headers()['x-xsrf-token']).toBe('fixture-csrf')
      expect(request.postDataJSON()).toEqual({ value })
      items = [{ id: 'fixture-id', name: 'FIXTURE_TOKEN', version: 'fixture-version', updatedAt: new Date().toISOString() }]
      return route.fulfill({ json: { configured: true, items } })
    }
    if (path === '/api/personal-secrets/FIXTURE_TOKEN/reveal') {
      expect(request.method()).toBe('POST')
      expect(request.headers()['x-xsrf-token']).toBe('fixture-csrf')
      return route.fulfill({ json: { name: 'FIXTURE_TOKEN', value } })
    }
    if (path === '/api/mcp-settings') return route.fulfill({ json: { url: 'https://hub.example/mcp', tokens: [], audit: [] } })
    if (path === '/api/mcp-settings/tokens') {
      issuedGrant = request.postDataJSON()
      return route.fulfill({ json: { id: 'fixture-key', token: 'fake-mcp-key' } })
    }
    return route.fulfill({ json: [] })
  })
  await page.goto('/#settings/secrets')
  await page.getByLabel('Language / Язык').selectOption('en')
  await page.getByRole('button', { name: 'Add secret' }).click()
  await page.getByLabel('Variable name').fill('FIXTURE_TOKEN')
  await page.getByLabel('New value').fill(value)
  await page.getByRole('button', { name: 'Save secret' }).click()
  await expect(page.getByText('FIXTURE_TOKEN', { exact: true })).toBeVisible()
  await expect(page.getByLabel('Secret value')).toHaveCount(0)
  await page.getByRole('button', { name: 'Show value' }).click()
  await expect(page.getByLabel('Secret value')).toHaveValue(value)
  await page.getByRole('button', { name: 'Hide value' }).click()
  await expect(page.getByLabel('Secret value')).toHaveCount(0)
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)

  await page.getByRole('link', { name: 'MCP', exact: true }).click()
  await page.getByLabel('Access type').selectOption('secrets')
  await expect(page.getByRole('button', { name: 'Create key' })).toBeDisabled()
  await page.getByRole('checkbox', { name: 'FIXTURE_TOKEN' }).check()
  await page.getByLabel('Expiry').selectOption('1')
  await page.getByRole('button', { name: 'Create key' }).click()
  await expect(page.getByText('infra_hub_secrets:', { exact: false })).toBeVisible()
  expect(issuedGrant).toEqual({ name: 'Hermes', permissions: ['SECRET_READ'], secretIds: ['fixture-id'], expiresInDays: 1 })
})
