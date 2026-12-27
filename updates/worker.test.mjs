import assert from 'node:assert/strict'
import test from 'node:test'
import worker from './worker.mjs'

test('serves only the promoted version and never proxies client credentials', async t => {
  const cache = new Map()
  const pending = []
  const original = globalThis.caches
  t.after(() => { globalThis.caches = original })
  globalThis.caches = { default: {
    match: key => cache.get(key.url)?.clone(),
    put: async (key, value) => cache.set(key.url, value),
  } }
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, opts) => {
    calls.push(url)
    assert.equal(opts.redirect, 'manual')
    assert.deepEqual(opts.headers, { Authorization: 'Basic example' })
    if (url.endsWith('latest.json')) return Response.json({ versionCode: 10000011 })
    assert.equal(url, 'https://dav.jianguoyun.com/dav/BandSpin/BandSpin-10000011.apk')
    return new Response('apk', { headers: { 'Set-Cookie': 'private' } })
  })
  const get = (name, method = 'GET') => worker.fetch(
    new Request('https://bandspin.luro.928889.xyz/' + name, { method, headers: { Authorization: 'ignored' } }),
    { BANDSPIN_DAV: 'example' },
    { waitUntil: job => pending.push(job) },
  )
  for (const path of ['private', 'x/latest.json', 'latest.json?a=1', 'a%2Fb.apk']) {
    assert.equal((await get(path)).status, 404)
  }
  assert.equal((await get('latest.json', 'PUT')).status, 405)
  assert.equal(calls.length, 0)
  assert.equal((await (await get('latest.json')).json()).versionCode, 10000011)
  assert.equal((await get('BandSpin-10000012.apk')).status, 404)
  const stable = await get('BandSpin.apk')
  assert.equal(stable.status, 302)
  assert.equal(stable.headers.get('Location'), '/BandSpin-10000011.apk')
  assert.equal(stable.headers.get('Cache-Control'), 'no-store')
  const result = await get('BandSpin-10000011.apk')
  assert.equal(result.headers.get('Set-Cookie'), null)
  assert.equal(await result.text(), 'apk')
  await Promise.all(pending)
  assert.equal(await (await get('BandSpin-10000011.apk')).text(), 'apk')
  assert.equal(calls.length, 2)
  cache.clear()
  globalThis.fetch.mock.mockImplementation(async () => new Response('private', { status: 401 }))
  const failure = await get('latest.json')
  assert.equal(failure.status, 503)
  assert.equal(await failure.text(), '')
})
