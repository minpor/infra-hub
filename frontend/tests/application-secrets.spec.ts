import { test, expect } from '@playwright/test'

for (const width of [390, 1440]) test(`secrets are write-only and scoped to DEV at ${width}px`, async ({ page }) => {
  await page.setViewportSize({ width, height: 900 })
  const writes: { path: string; body: Record<string, unknown> }[] = []
  let items = [{ name: 'EXISTING_TOKEN', version: 'first-version', updatedAt: new Date().toISOString() }]
  const app = { id: 'dev-app', projectId: 'project', serverId: 'dev-server', name: 'Aukni DEV', kind: 'COMPOSE', containerPort: 8080, healthPath: '/api/health', environmentKeys: [], configuration: { ref: 'dev', root: '/opt/example', url: 'https://example.test' }, currentDeployment: null }
  await page.route('**/api/**', async route => {
    const req = route.request(), path = new URL(req.url()).pathname
    if (path === '/api/session') return route.fulfill({ json: { login: 'owner', owner: true } })
    if (path === '/api/csrf') return route.fulfill({ json: { token: 'fixture-csrf' } })
    if (path === '/api/applications') return route.fulfill({ json: [app] })
    if (path === '/api/projects') return route.fulfill({ json: [{ id: 'project', name: 'Aukni' }] })
    if (path === '/api/pipelines') return route.fulfill({ json: [{ id: 'dev-pipeline', application_id: app.id, environment: 'dev', ref: 'dev', enabled: true }] })
    if (path === '/api/servers') return route.fulfill({ json: [{ id: 'dev-server', name: 'DEV' }] })
    if (path === '/api/applications/dev-app/secrets') return route.fulfill({ json: { configured: true, items } })
    if (path.startsWith('/api/applications/dev-app/secrets/')) {
      const body = req.postDataJSON(); writes.push({ path, body })
      expect(req.headers()['x-xsrf-token']).toBe('fixture-csrf')
      const name = decodeURIComponent(path.split('/').pop()!)
      items = items.filter(i => i.name !== name)
      if (!body.remove) items.push({ name, version: 'next-version', updatedAt: new Date().toISOString() })
      return route.fulfill({ json: { configured: true, items } })
    }
    return route.fulfill({ json: [] })
  })
  await page.goto('/#applications')
  await page.getByLabel('Language / Язык').selectOption('en')
  const section = page.locator('details').filter({ hasText: 'Application secrets' })
  await section.locator('summary').click()
  await expect(section).toContainText('DEV')
  await section.getByLabel('Variable name').fill('NEW_TOKEN')
  await section.getByLabel('New value').fill('fixture-private-value')
  await expect(section.getByLabel('New value')).toHaveAttribute('type', 'password')
  await section.getByRole('button', { name: 'Save secret', exact: true }).click()
  await expect(section.getByLabel('New value')).toHaveValue('')
  await expect(section).toContainText('NEW_TOKEN')
  await expect(section).not.toContainText('fixture-private-value')
  expect(writes[0]).toEqual({ path: '/api/applications/dev-app/secrets/NEW_TOKEN', body: { version: null, value: 'fixture-private-value' } })
  const row = section.locator('li').filter({ hasText: 'NEW_TOKEN' })
  await row.getByRole('button', { name: 'Replace' }).click()
  await expect(section.getByLabel('New value')).toHaveValue('')
  await row.getByRole('button', { name: 'Delete', exact: true }).click()
  await section.getByRole('group', { name: 'Remove secret' }).getByRole('button', { name: 'Delete', exact: true }).click()
  await expect(section.locator('li').filter({ hasText: 'NEW_TOKEN' })).toHaveCount(0)
  expect(writes[1].body).toEqual({ version: 'next-version', remove: true })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await section.screenshot({ path: `/tmp/hub-secrets-${width}.png` })
})
