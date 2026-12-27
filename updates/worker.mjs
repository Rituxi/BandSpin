// The DAV credential belongs only to the origin request. Never forward client headers or follow redirects.
const origin = 'https://dav.jianguoyun.com/dav/BandSpin/'

async function readFile(name, env, ctx, isManifest) {
  const key = new Request('https://bandspin.luro.928889.xyz/' + name)
  const cached = await caches.default.match(key)
  if (cached) return cached
  const response = await fetch(origin + name, {
    headers: { Authorization: 'Basic ' + env.BANDSPIN_DAV },
    redirect: 'manual',
    signal: AbortSignal.timeout(isManifest ? 12000 : 90000),
  })
  if (response.status !== 200) throw new Error('Origin unavailable')
  const headers = {
    'Content-Type': isManifest ? 'application/json' : 'application/vnd.android.package-archive',
    'Cache-Control': isManifest ? 'public, max-age=120' : 'public, max-age=86400, immutable',
    'X-Content-Type-Options': 'nosniff',
  }
  if (!isManifest) headers['Content-Disposition'] = 'attachment; filename="BandSpin.apk"'
  const result = new Response(response.body, { headers })
  ctx.waitUntil(caches.default.put(key, result.clone()))
  return result
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url)
    if (request.method !== 'GET') return new Response(null, { status: 405 })
    const file = url.pathname.slice(1)
    const manifest = file === 'latest.json'
    const stable = file === 'BandSpin.apk'
    if (url.search || (!manifest && !stable && !/^BandSpin-[1-9]\d{7,9}\.apk$/.test(file))) {
      return new Response(null, { status: 404 })
    }
    try {
      const latest = await readFile('latest.json', env, ctx, true)
      if (manifest) return latest
      const { versionCode } = await latest.json()
      if (!Number.isSafeInteger(versionCode) || versionCode < 1) throw new Error('Invalid version')
      const published = 'BandSpin-' + versionCode + '.apk'
      if (stable) {
        return new Response(null, {
          status: 302,
          headers: { Location: '/' + published, 'Cache-Control': 'no-store' },
        })
      }
      if (file !== published) return new Response(null, { status: 404 })
      return await readFile(file, env, ctx, false)
    } catch {
      return new Response(null, { status: 503, headers: { 'Cache-Control': 'no-store' } })
    }
  },
}
