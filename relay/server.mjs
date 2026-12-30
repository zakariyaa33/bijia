import { timingSafeEqual } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { createServer as http } from 'node:http'
import { createServer as https } from 'node:https'
import { isIP } from 'node:net'

const upstream = 'https://api.openai.com/v1/responses'
const catalog = 'https://api.openai.com/v1/models'
const markets = [
  ['taobao.com', 'tmall.com', 'tb.cn'],
  ['jd.com', '3.cn'],
  ['yangkeduo.com', 'pinduoduo.com', 'pdd.cn']
]
const MiB = 1024 * 1024
const maxBody = 12 * MiB
const maxResponse = 4 * MiB

export function settings(env) {
  const { OPENAI_API_KEY: key, RELAY_TOKEN: token, RELAY_MODEL: model = 'gpt-5.4-mini',
    TLS_CERT: cert, TLS_KEY: privateKey, RELAY_HOST: host = '127.0.0.1', RELAY_PORT = '8787' } = env
  const port = Number(RELAY_PORT)
  if (!key || !/^[!-~]{12,1024}$/.test(key)) throw new Error('请配置服务端 OPENAI_API_KEY')
  if (!token || !/^[\w.-]{32,200}$/.test(token) || token.startsWith('sk-') || token === key)
    throw new Error('请配置独立的随机 RELAY_TOKEN')
  const models = env.RELAY_MODELS === undefined ? [model] :
    [...new Set(env.RELAY_MODELS.split(',').map(value => value.trim()))]
  if (models.some(id => !/^[\w.:-]{1,512}$/.test(id) || id === key || id === token || id.startsWith('sk-')))
    throw new Error('RELAY_MODEL 或 RELAY_MODELS 无效')
  if (!!cert !== !!privateKey) throw new Error('必须同时设置 TLS_CERT 和 TLS_KEY')
  if (!isIP(host) || (!cert && host !== '127.0.0.1')) throw new Error('无 TLS 时只能绑定 127.0.0.1')
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('RELAY_PORT 无效')
  const tls = cert && { cert: readFileSync(cert), key: readFileSync(privateKey), minVersion: 'TLSv1.2' }
  return { key, token, model: models[0], models, tls, host, port }
}

function check(condition) {
  if (!condition) throw new Error('invalid_request')
}
function only(object, keys) {
  check(object && typeof object === 'object' && !Array.isArray(object))
  check(Object.keys(object).every(k => keys.includes(k)))
}
function one(array) {
  check(Array.isArray(array) && array.length === 1)
  return array[0]
}
function short(value, size) {
  check(typeof value === 'string' && value.length > 0 && value.length <= size)
}

// Android specifies closed objects, arrays and primitive fields only.
function schema(value, depth = 0) {
  check(depth < 5)
  if (value?.type === 'object') {
    only(value, ['type', 'properties', 'required', 'additionalProperties'])
    check(value.additionalProperties === false && Array.isArray(value.required))
    const fields = Object.keys(value.properties)
    check(fields.length <= 25 && fields.length === value.required.length)
    for (const field of fields) {
      check(/^[a-zA-Z]{1,40}$/.test(field) && value.required.includes(field))
      schema(value.properties[field], depth + 1)
    }
  } else if (value?.type === 'array') {
    only(value, ['type', 'items'])
    schema(value.items, depth + 1)
  } else {
    only(value, ['type'])
    check(['boolean', 'string', 'number'].includes(value.type))
  }
}

function validate(body, models) {
  only(body, ['model', 'store', 'instructions', 'input', 'max_output_tokens', 'text',
    'tools', 'max_tool_calls', 'tool_choice', 'include'])
  check(models.includes(body.model) && body.store === false)
  check(Number.isInteger(body.max_output_tokens) && body.max_output_tokens > 0 && body.max_output_tokens <= 5700)
  short(body.instructions, 8000)
  const msg = one(body.input)
  only(msg, ['role', 'content'])
  check(msg.role === 'user' && Array.isArray(msg.content) && [1, 2].includes(msg.content.length))
  const [text, photo] = msg.content
  only(text, ['type', 'text'])
  check(text.type === 'input_text')
  short(text.text, 120000)
  if (msg.content.length === 2) {
    only(photo, ['type', 'image_url', 'detail'])
    const prefix = 'data:image/jpeg;base64,'
    check(photo.type === 'input_image' && photo.detail === 'high' && typeof photo.image_url === 'string')
    check(photo.image_url.startsWith(prefix))
    const encoded = photo.image_url.slice(prefix.length)
    const bytes = Buffer.from(encoded, 'base64')
    check(bytes.length <= 8 * MiB && bytes[0] === 255 && bytes[1] === 216 &&
      bytes.at(-2) === 255 && bytes.at(-1) === 217 && bytes.toString('base64') === encoded)
  }
  if ('text' in body) {
    only(body.text, ['format'])
    const format = body.text.format
    only(format, ['type', 'name', 'strict', 'schema'])
    check(format.type === 'json_schema' && format.name === 'result' && format.strict === true)
    check(format.schema?.type === 'object' && JSON.stringify(format.schema).length <= 8000)
    schema(format.schema)
  }
  if ('tools' in body) {
    check(!photo && body.tool_choice === 'required' && one(body.include) === 'web_search_call.action.sources')
    check(Number.isInteger(body.max_tool_calls) && body.max_tool_calls >= 1 && body.max_tool_calls <= 5)
    const web = one(body.tools)
    only(web, ['type', 'filters', 'external_web_access'])
    check(web.type === 'web_search' && web.external_web_access === true)
    only(web.filters, ['allowed_domains'])
    const domains = web.filters.allowed_domains
    check(Array.isArray(domains) && markets.some(group =>
      domains.length === group.length && group.every(d => domains.includes(d))))
  } else {
    check(!('max_tool_calls' in body || 'include' in body || 'tool_choice' in body))
  }
}

const tooLarge = Symbol('tooLarge')
async function read(stream, cap) {
  let size = 0
  const parts = []
  for await (const chunk of stream) {
    size += chunk.length
    if (size > cap) throw tooLarge
    parts.push(chunk)
  }
  return JSON.parse(Buffer.concat(parts).toString('utf8'))
}

function send(res, status, data = { error: { code: 'request_failed' } }) {
  if (res.destroyed || res.writableEnded) return
  if (status !== 200) res.shouldKeepAlive = false
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff'
  })
  res.end(JSON.stringify(data))
}

async function forward(fetchImpl, config, body, res) {
  const controller = new AbortController()
  res.once('close', () => controller.abort())
  const listing = body === undefined
  const deadline = AbortSignal.timeout(listing ? 14_000 : 85_000)
  const signal = AbortSignal.any([controller.signal, deadline])
  const authorization = 'Bearer ' + config.key
  const fetchJson = async (url, options) => {
    const result = await fetchImpl(url, { ...options, redirect: 'manual', signal })
    if (result.status >= 300 && result.status < 400) {
      await result.body?.cancel()
      return send(res, 502)
    }
    const data = await read(result.body, listing ? 8 * MiB : maxResponse)
    if (result.ok) {
      check(data && typeof data === 'object')
      return data
    }
    // Never relay diagnostic text or headers. Preserve only the two hints consumed by the app.
    const code = data.error?.code === 'insufficient_quota' ? 'insufficient_quota' : 'upstream'
    const param = /^text(?:\.format(?:\.\w+)*)?$/.test(data.error?.param) ? 'text.format' : ''
    send(res, result.status, { error: { code, param } })
  }
  try {
    if (listing) {
      const after = new Set()
      const available = new Set()
      let query = ''
      while (true) {
        const page = await fetchJson(catalog + query, { method: 'GET', headers: { authorization } })
        if (!page) return
        check(Array.isArray(page.data) && (page.has_more === undefined || typeof page.has_more === 'boolean'))
        for (const item of page.data) if (config.models.includes(item?.id)) available.add(item.id)
        if (!page.has_more || available.size === config.models.length) break
        const cursor = page.last_id
        short(cursor, 512)
        check(!after.has(cursor) && after.size < 100)
        after.add(cursor)
        query = '?after=' + encodeURIComponent(cursor)
      }
      const data = config.models.filter(id => available.has(id)).map(id => ({ object: 'model', id }))
      return send(res, 200, { object: 'list', has_more: false, data })
    }
    const data = await fetchJson(upstream, {
      method: 'POST', headers: { authorization, 'content-type': 'application/json' },
      body: JSON.stringify(body)
    })
    if (!data) return
    check(typeof data.status === 'string' && Array.isArray(data.output))
    send(res, 200, { status: data.status, output: data.output })
  } catch {
    send(res, deadline.aborted ? 504 : 502)
  }
}

export function createRelay(config, fetchImpl = fetch) {
  const auth = Buffer.from('Bearer ' + config.token)
  const times = []
  let active = 0
  const handler = async (req, res) => {
    const listing = req.method === 'GET' && req.url === '/v1/models'
    if (!listing && (req.method !== 'POST' || req.url !== '/v1/responses')) return send(res, 404)
    const actual = Buffer.from(req.headers.authorization ?? '')
    if (req.headersDistinct.authorization?.length !== 1 || actual.length !== auth.length ||
        !timingSafeEqual(auth, actual)) return send(res, 401)
    if (req.headers.origin || req.headers['content-encoding']) return send(res, 415)
    if (listing && (req.headers['transfer-encoding'] || Number(req.headers['content-length'] ?? 0) !== 0))
      return send(res, 400)
    if (!listing && req.headers['content-type']?.split(';')[0].trim().toLowerCase() !== 'application/json')
      return send(res, 415)
    if (Number(req.headers['content-length']) > maxBody) return send(res, 413)
    const now = Date.now()
    while (times.length && times[0] <= now - 60_000) times.shift()
    if (active >= 4 || times.length >= 36) return send(res, 429)
    active++
    times.push(now)
    try {
      const body = listing ? undefined : await read(req.iterator({ destroyOnReturn: false }), maxBody)
      if (!listing) validate(body, config.models)
      if (!res.destroyed) await forward(fetchImpl, config, body, res)
    } catch (error) {
      send(res, error === tooLarge ? 413 : 400)
    } finally {
      active--
    }
  }
  const options = { requestTimeout: 20_000, headersTimeout: 8_000, maxHeaderSize: 8192, keepAliveTimeout: 5000 }
  const server = config.tls ? https({ ...options, ...config.tls }, handler) : http(options, handler)
  server.maxConnections = 32
  return server
}

if (import.meta.main) {
  try {
    const config = settings(process.env)
    const server = createRelay(config)
    server.on('error', () => {
      console.error('启动失败，请检查监听地址、端口和证书。')
      process.exitCode = 1
    })
    server.listen(config.port, config.host)
  } catch {
    console.error('配置无效，请按 relay/README.md 核对环境变量和证书。')
    process.exitCode = 1
  }
}
