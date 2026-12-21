import { expect, test } from '@playwright/test'

const API_KEY = process.env.PLAYWRIGHT_API_KEY ?? 'ci-test-key'

/**
 * Single happy-path scenario against the UI as it is now:
 * 1. Reset state via the v1 test-mode endpoint.
 * 2. Load the mocked Sonarr series, then push a fake OnGrab (which
 *    creates a managed_download row because DRY_RUN=false in CI).
 * 3. Load the UI with the API key in localStorage. There is no login
 *    page any more: in production Traefik injects the key, and the UI
 *    sends `prioritarr_api_key` from localStorage when one is set.
 * 4. Assert the series list renders the mocked Sonarr series.
 * 5. Open its drawer (Series and Downloads are one view now): the
 *    seeded download is listed there.
 * 6. Recompute the series' priority from the drawer without an error.
 */
test('happy path: series → drawer downloads → recompute', async ({ page, request, baseURL }) => {
  test.setTimeout(60_000)

  const api = baseURL!
  const headers = { 'X-Api-Key': API_KEY }

  // Seed state: reset + push OnGrab.
  const reset = await request.post(`${api}/api/v1/_testing/reset`, { headers })
  expect(reset.ok()).toBeTruthy()

  // Load the mocked Sonarr series into series_cache (the list's source)
  // instead of waiting for the scheduler's heavy refresh job.
  const refresh = await request.post(`${api}/api/v1/_testing/refresh-series-cache`, { headers })
  expect(refresh.ok()).toBeTruthy()

  const onGrab = await request.post(`${api}/api/sonarr/on-grab`, {
    headers,
    data: {
      eventType: 'Grab',
      series: { id: 1, title: 'Contract Test Series', tvdbId: 111111 },
      episodes: [{ id: 99901, episodeNumber: 1, seasonNumber: 1, airDateUtc: '2026-01-01T00:00:00Z' }],
      downloadClient: 'QBittorrent',
      downloadId: 'E2E-HAPPY-PATH',
    },
  })
  expect(onGrab.ok()).toBeTruthy()

  // Do what Traefik does in production: the UI is built for the
  // /prioritarr/ prefix (assets and API calls alike) and Traefik strips
  // it before the backend. Here the browser talks to the container
  // directly, so strip it in the browser.
  await page.route(/\/prioritarr(\/|$)/, async (route) => {
    const url = new URL(route.request().url())
    url.pathname = url.pathname.replace(/^\/prioritarr/, '') || '/'
    // continue(), not fetch(): the event stream never ends, so a
    // buffered fetch would hang until the page closes.
    await route.continue({ url: url.toString() })
  })
  await page.addInitScript((key) => localStorage.setItem('prioritarr_api_key', key), API_KEY)
  const pageErrors: string[] = []
  page.on('pageerror', (e) => pageErrors.push(e.message))

  // Series list: the heading, then the mocked Sonarr series.
  await page.goto('/prioritarr/')
  await expect(page.getByRole('heading', { name: /^Series/ })).toBeVisible()
  const row = page.getByText('Contract Test Series').first()
  await expect(row).toBeVisible()

  // Drawer: the seeded download, then Recompute.
  await row.click()
  await expect(page.getByText(/^Downloads \(\d+\)/)).toBeVisible()
  await expect(page.getByText('E2E-HAPPY-PATH', { exact: false })).toBeVisible()

  const recompute = page.getByRole('button', { name: /recompute priority/i })
  await recompute.click()
  await expect(recompute).toBeEnabled()

  // The drawer is a modal dialog; close it and the list is still there.
  await page.keyboard.press('Escape')
  await expect(page.getByRole('dialog')).toBeHidden()
  await expect(page.getByRole('heading', { name: /^Series/ })).toBeVisible()
  await expect(page.getByText('Contract Test Series').first()).toBeVisible()

  expect(pageErrors).toEqual([])
})
