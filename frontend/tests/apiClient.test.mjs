import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { once } from 'node:events'
import { test } from 'node:test'
import { createApiClient, API_TIMEOUT_MS, KNOWLEDGE_UPLOAD_TIMEOUT_MS } from '../src/api/client.ts'
import { apiErrorMessage, isMissingResource } from '../src/api/error.ts'
import { startRunPolling } from '../src/api/runTracking.ts'

async function httpFixture(t, handle) {
  const server = createServer(handle)
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(async () => {
    server.closeAllConnections()
    await new Promise((resolve) => server.close(resolve))
  })
  return `http://127.0.0.1:${server.address().port}`
}

test('normal REST requests have a finite deadline, separate from slower knowledge indexing', () => {
  const client = createApiClient('http://127.0.0.1:8080')
  assert.equal(client.defaults.timeout, 15_000)
  assert.equal(API_TIMEOUT_MS, 15_000)
  assert.equal(KNOWLEDGE_UPLOAD_TIMEOUT_MS, 300_000)
  assert.ok(KNOWLEDGE_UPLOAD_TIMEOUT_MS > API_TIMEOUT_MS)
})

test('a real stalled GET reaches the production deadline and polling resumes', { timeout: 30_000 }, async (t) => {
  let requests = 0
  const url = await httpFixture(t, (_request, response) => {
    requests++
    if (requests === 1) return // Leave the first connection open without headers.
    response.writeHead(200, { 'Content-Type': 'application/json' })
    response.end('{"status":"COMPLETED"}')
  })
  const client = createApiClient(url)
  const failures = []
  let result
  let refreshed
  const done = new Promise((resolve) => { refreshed = resolve })
  const started = performance.now()
  const stop = startRunPolling(async () => {
    try {
      result = (await client.get('/api/runs/17', { proxy: false })).data.status
      refreshed()
    } catch (error) {
      failures.push(error)
      throw error
    }
  }, 5)
  t.after(stop)
  await done
  stop()
  assert.equal(result, 'COMPLETED')
  assert.equal(requests, 2)
  assert.equal(failures.length, 1)
  assert.equal(failures[0].code, 'ETIMEDOUT')
  assert.equal(isMissingResource(failures[0]), false)
  assert.match(apiErrorMessage(failures[0], 'fallback'), /超时/)
  assert.ok(performance.now() - started >= API_TIMEOUT_MS - 100)
})

test('an accepted POST with no response times out without being automatically resubmitted', async (t) => {
  let requests = 0
  const url = await httpFixture(t, (request) => { requests++; request.resume() })
  const client = createApiClient(url)
  client.defaults.timeout = 100 // Same adapter path with a shorter test-only deadline.
  await assert.rejects(client.post('/api/tasks/6/run', {}, { proxy: false }), (error) => {
    assert.equal(error.code, 'ETIMEDOUT')
    assert.match(apiErrorMessage(error, 'execution failed'), /无法确认服务器是否已完成操作/)
    assert.match(apiErrorMessage(error, 'execution failed'), /不要立即重复提交/)
    assert.equal(isMissingResource(error), false)
    return true
  })
  assert.equal(requests, 1)
})

test('lost mutation responses are uncertain, while actual API errors keep their diagnosis', () => {
  for (const method of ['post', 'put', 'patch', 'delete']) {
    const error = { isAxiosError: true, code: 'ERR_NETWORK', config: { method } }
    assert.match(apiErrorMessage(error, 'fallback'), /无法确认/)
  }
  const readTimeout = { isAxiosError: true, code: 'ECONNABORTED', config: { method: 'GET' } }
  assert.match(apiErrorMessage(readTimeout, 'fallback'), /读取请求超时/)
  assert.equal(apiErrorMessage({ isAxiosError: true, response: { status: 503, data: { detail: 'AI_API_KEY is missing' } } }, 'fallback'), 'AI_API_KEY is missing')
  assert.equal(apiErrorMessage(new Error('QuotaExceededError'), 'fallback'), 'fallback')
})
