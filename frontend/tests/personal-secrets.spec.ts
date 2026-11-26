import { expect, test } from '@playwright/test'

test('owner renames a personal secret and issues a permanent combined key', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 900 })
  let items: {id: string; name: string; version: string; updatedAt: string}[] = []
  const value = 'fixture line one\nfixture line two'
  let issuedGrant: unknown
  await page.route('**/api/**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    if (path === '/api/session') return route.fulfill({ json: { login: 'owner', owner: true } })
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
    if (path === '/api/personal-secrets/FIXTURE_TOKEN/rename') {
      expect(request.postDataJSON()).toEqual({ name: 'RENAMED_TOKEN', version: 'fixture-version' })
      items = [{ ...items[0], name: 'RENAMED_TOKEN', version: 'renamed-version' }]
      return route.fulfill({ json: { configured: true, items } })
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
  await page.getByRole('button', { name: 'Rename', exact: true }).click()
  await page.getByLabel('New variable name').fill('RENAMED_TOKEN')
  await page.getByRole('button', { name: 'Save name' }).click()
  await expect(page.getByText('RENAMED_TOKEN', { exact: true })).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)

  await page.getByRole('link', { name: 'MCP', exact: true }).click()
  await expect(page.getByLabel('Access type')).toHaveValue('combined')
  await expect(page.getByLabel('Expiry')).toHaveValue('0')
  await page.getByLabel('Client name', { exact: true }).fill('Deployment client')
  await page.getByRole('button', { name: 'Create key' }).click()
  await expect(page.getByRole('button', { name: 'Copy JSON' })).toBeVisible()
  expect(issuedGrant).toEqual({ name: 'Deployment client', permissions: ['READ', 'RELEASE', 'SECRET_READ'], projectIds: null, expiresInDays: 0 })
})
