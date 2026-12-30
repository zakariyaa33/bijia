import assert from 'node:assert/strict'
import { once } from 'node:events'
import { request } from 'node:http'
import { test } from 'node:test'
import { createRelay, settings } from './server.mjs'

// Dummy values only. No environment credentials and no outbound network calls.
const env = { OPENAI_API_KEY: 'fake-upstream-for-tests', RELAY_TOKEN: 'fake-phone-for-tests-a'.repeat(2) }
const config = settings(env)
const base = {
  model: config.model, store: false, max_output_tokens: 5700, instructions: '检查商品规格',
  input: [{ role: 'user', content: [{ type: 'input_text', text: '测试商品' }] }]
}
const format = { format: { type: 'json_schema', name: 'result', strict: true,
  schema: { type: 'object', additionalProperties: false, required: ['offers'], properties: {
    offers: { type: 'array', items: { type: 'object', additionalProperties: false, required: ['price'],
      properties: { price: { type: 'number' } } } }
  } }
} }
const web = {
  ...base, text: format, tool_choice: 'required', max_tool_calls: 5,
  include: ['web_search_call.action.sources'],
  tools: [{ type: 'web_search', external_web_access: true, filters: { allowed_domains: ['jd.com', '3.cn'] } }]
}
function withImage(url) {
  const request = structuredClone(base)
  request.input[0].content.push({ type: 'input_image', detail: 'high', image_url: url })
  return request
}
const photo = withImage('data:image/jpeg;base64,/9j/2Q==')
const success = () => Response.json({ status: 'completed', output: [], metadata: 'private' })

async function useRelay(t, fake = success, options = config) {
  const calls = []
  const server = createRelay(options, (...args) => {
    calls.push(args)
    return fake(...args)
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(() => {
    server.closeAllConnections()
    server.close()
  })
  const url = 'http://127.0.0.1:' + server.address().port
  async function send(body = base, headers = {}, path = '/v1/responses') {
    return fetch(url + path, {
      method: 'POST', redirect: 'manual',
      headers: { authorization: 'Bearer ' + config.token, 'content-type': 'application/json', ...headers },
      body: typeof body === 'string' ? body : JSON.stringify(body)
    })
  }
  const list = (headers = {}, path = '/v1/models') => fetch(url + path, {
    redirect: 'manual', headers: { authorization: 'Bearer ' + options.token, ...headers }
  })
  return { calls, send, url, list }
}

test('without TLS bind only to loopback and require independent credentials', () => {
  assert.equal(config.host, '127.0.0.1')
  assert.equal(config.port, 8787)
  assert.equal(config.model, 'gpt-5.4-mini')
  assert.equal(settings({ ...env, RELAY_MODEL: 'test-model' }).model, 'test-model')
  for (const extra of [{ RELAY_HOST: '0.0.0.0' }, { RELAY_TOKEN: '' }, { RELAY_TOKEN: 'weak' },
    { TLS_KEY: 'only-key' }, { OPENAI_API_KEY: env.RELAY_TOKEN }, { RELAY_PORT: -1 }]) {
    assert.throws(() => settings({ ...env, ...extra }))
  }
})

test('forward only the allowed payload and use a fresh fixed authorization header', async t => {
  const { send, calls } = await useRelay(t)
  for (const body of [base, photo, web]) {
    const res = await send(body, { cookie: 'private', 'x-forwarded-host': 'untrusted' })
    assert.equal(res.status, 200)
    assert.equal(res.headers.get('cache-control'), 'no-store')
    assert.deepEqual(await res.json(), { status: 'completed', output: [] })
    const [url, options] = calls.at(-1)
    assert.equal(url, 'https://api.openai.com/v1/responses')
    assert.equal(options.redirect, 'manual')
    assert.deepEqual(options.headers, { authorization: 'Bearer ' + env.OPENAI_API_KEY, 'content-type': 'application/json' })
    assert.deepEqual(JSON.parse(options.body), body)
  }
})

test('reject other routes, untrusted callers and invalid input before contacting OpenAI', async t => {
  const { calls, send, url } = await useRelay(t)
  assert.equal((await send(base, {}, '/v1/responses?debug=1')).status, 404)
  assert.equal((await send(base, { authorization: 'Bearer bad' })).status, 401)
  assert.equal((await send(base, { origin: 'https://example.org' })).status, 415)
  assert.equal((await send(base, { 'content-type': 'text/plain' })).status, 415)
  const offsite = structuredClone(web)
  offsite.tools[0].filters.allowed_domains = ['example.org']
  for (const blocked of [
    'not json', { ...base, store: true }, { ...base, stream: true }, { ...base, model: 'other' },
    { ...base, max_output_tokens: 5701 }, { ...base, previous_response_id: 'r' },
    { ...web, tools: [{ type: 'computer' }] }, { ...web, max_tool_calls: 6 }, offsite,
    withImage('https://example.org/image'), withImage('data:image/jpeg;base64,AAAA'),
    { ...web, input: photo.input }, { ...web, text: { format: { ...format.format, strict: false } } }
  ]) assert.equal((await send(blocked)).status, 400)
  // A connection can reset during a concurrent large upload on Windows. Request
  // permission to send a large payload by flushing only the declared size.
  const oversized = request(url + '/v1/responses', { method: 'POST', headers: {
    authorization: 'Bearer ' + config.token, 'content-type': 'application/json',
    'content-length': 12 * 1024 * 1024 + 1
  } })
  const received = once(oversized, 'response')
  oversized.flushHeaders()
  const [response] = await received
  response.resume()
  assert.equal(response.statusCode, 413)
  oversized.destroy()
  assert.equal(calls.length, 0)
})

test('do not follow redirects or relay upstream secrets, errors or headers', async t => {
  let mode = 302
  const { send, calls } = await useRelay(t, () => {
    if (mode === 302) return Response.redirect('https://example.org/', 302)
    if (mode === 502) throw new Error('test-private-error')
    return Response.json({ error: { code: 'insufficient_quota', message: env.OPENAI_API_KEY,
      param: 'text.format' } }, { status: mode, headers: { 'Set-Cookie': 'private' } })
  })
  const redirect = await send()
  assert.equal(redirect.status, 502)
  assert.equal(redirect.headers.get('location'), null)
  assert.equal(calls.length, 1)
  mode = 429
  const quota = await send()
  assert.equal(quota.status, 429)
  assert.equal(quota.headers.get('set-cookie'), null)
  assert.deepEqual(await quota.json(), { error: { code: 'insufficient_quota', param: 'text.format' } })
  mode = 502
  const failure = await send()
  assert.equal(failure.status, 502)
  assert.equal((await failure.text()).includes('private'), false)
})

test('enforce the per-minute request budget', async t => {
  const { send, calls } = await useRelay(t)
  for (let i = 0; i < 36; ++i) {
    const response = await send()
    assert.equal(response.status, 200)
    await response.text()
  }
  assert.equal((await send()).status, 429)
  assert.equal(calls.length, 36)
})

test('reserve enough simultaneous requests for the three marketplaces while bounding concurrency', async t => {
  const started = Promise.withResolvers()
  const gate = Promise.withResolvers()
  let count = 0
  const { send } = await useRelay(t, async () => {
    if (++count === 4) started.resolve()
    await gate.promise
    return success()
  })
  const pending = [send(), send(), send(), send()]
  await started.promise
  const excess = await send()
  gate.resolve()
  assert.equal(excess.status, 429)
  assert.ok((await Promise.all(pending)).every(x => x.status === 200))
})

test('an authenticated catalog exposes only models allowed by both the relay and the account', async t => {
  const { list, calls } = await useRelay(t, () => Response.json({
    data: [{ id: 'private-unlisted' }, { id: config.model, owned_by: 'private' }, { id: config.model }]
  }))
  assert.equal((await list({ authorization: 'Bearer incorrect' })).status, 401)
  assert.equal((await list({}, '/v1/models?after=bad')).status, 404)
  assert.equal((await list({ origin: 'https://example.org' })).status, 415)
  assert.equal(calls.length, 0)
  const result = await list({ cookie: 'cookie' })
  assert.equal(result.status, 200)
  assert.equal(result.headers.get('cache-control'), 'no-store')
  assert.deepEqual(await result.json(), {
    object: 'list', has_more: false, data: [{ object: 'model', id: config.model }]
  })
  const [url, options] = calls[0]
  assert.equal(url, 'https://api.openai.com/v1/models')
  assert.equal(options.method, 'GET')
  assert.equal(options.redirect, 'manual')
  assert.deepEqual(options.headers, { authorization: 'Bearer ' + env.OPENAI_API_KEY })
  assert.equal(options.body, undefined)
})

test('explicit allowlist governs both endpoints and model pagination stays on the official origin', async t => {
  const extra = settings({ ...env, RELAY_MODELS: 'first, ft:second, first, missing' })
  assert.deepEqual(extra.models, ['first', 'ft:second', 'missing'])
  for (const bad of ['', 'one,', 'one,*', 'https://example.org', env.OPENAI_API_KEY, env.RELAY_TOKEN])
    assert.throws(() => settings({ ...env, RELAY_MODELS: bad }))
  const { list, calls, send } = await useRelay(t, (url, options) => {
    if (options.method === 'POST') return success()
    if (!url.includes('?')) return Response.json({
      has_more: true, last_id: 'ft:page&x=y', next: 'https://untrusted.invalid', data: [{ id: 'ft:second' }]
    })
    return Response.json({ has_more: false, data: [{ id: 'first' }, { id: 'private' }] })
  }, extra)
  assert.deepEqual((await (await list()).json()).data.map(item => item.id), ['first', 'ft:second'])
  assert.equal(calls[1][0], 'https://api.openai.com/v1/models?after=ft%3Apage%26x%3Dy')
  assert.equal((await send({ ...base, model: 'ft:second' })).status, 200)
  assert.equal((await send({ ...base, model: 'private' })).status, 400)
  assert.equal((await send(base)).status, 400)
})

test('catalog does not fabricate availability or follow redirects on bad upstream responses', async t => {
  let scenario = 0
  const { list } = await useRelay(t, () => {
    if (scenario === 0) return Response.json({ data: [{ id: 'not-allowed' }] })
    if (scenario === 1) return Response.redirect('https://example.org', 307)
    if (scenario === 2) return Response.json({ data: [], has_more: true, last_id: 'repeated' })
    return Response.json({ error: { message: env.OPENAI_API_KEY } }, { status: 403 })
  })
  assert.deepEqual((await (await list()).json()).data, [])
  scenario++
  assert.equal((await list()).status, 502)
  scenario++
  assert.equal((await list()).status, 502)
  scenario++
  const denied = await list()
  assert.equal(denied.status, 403)
  assert.equal((await denied.text()).includes(env.OPENAI_API_KEY), false)
})
