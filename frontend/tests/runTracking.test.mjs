import assert from 'node:assert/strict'
import { test } from 'node:test'
import { clearStoredRun, readSavedRun, readStoredRun, saveStoredRun, startRunPolling } from '../src/api/runTracking.ts'
import { isMissingResource } from '../src/api/error.ts'

test('only HTTP 404 discards saved runs, not network or service failures', () => {
  assert.equal(isMissingResource({ isAxiosError: true, response: { status: 404 } }), true)
  assert.equal(isMissingResource({ isAxiosError: true, response: { status: 503 } }), false)
  assert.equal(isMissingResource({ isAxiosError: true, code: 'ERR_NETWORK' }), false)
  assert.equal(isMissingResource(new Error('temporary failure')), false)
})

test('saved run requires valid positive integer IDs', () => {
  assert.deepEqual(readSavedRun('{"taskId":6,"runId":7}'), { taskId: 6, runId: 7 })
  for (const value of [null, '{', 'null', '{}', '{"taskId":0,"runId":7}', '{"taskId":6,"runId":-1}', '{"taskId":"6","runId":7}']) {
    assert.equal(readSavedRun(value), null)
  }
})

test('stored runs can be saved, restored and cleared without changing their IDs', () => {
  const items = new Map()
  const storage = () => ({
    getItem: (key) => items.get(key) ?? null,
    setItem: (key, value) => items.set(key, value),
    removeItem: (key) => items.delete(key),
  })
  assert.equal(saveStoredRun(storage, { taskId: 6, runId: 17 }), true)
  assert.equal(items.size, 1)
  assert.deepEqual(readStoredRun(storage), { taskId: 6, runId: 17 })
  assert.equal(clearStoredRun(storage), true)
  assert.equal(readStoredRun(storage), null)
})

test('blocked storage getters and methods never escape Run tracking', () => {
  const blocked = () => { throw new Error('SecurityError') }
  assert.equal(readStoredRun(blocked), null)
  assert.equal(saveStoredRun(blocked, { taskId: 6, runId: 17 }), false)
  assert.equal(clearStoredRun(blocked), false)
  const methodsBlocked = () => ({
    getItem() { throw new Error('SecurityError') },
    setItem() { throw new Error('QuotaExceededError') },
    removeItem() { throw new Error('SecurityError') },
  })
  assert.equal(readStoredRun(methodsBlocked), null)
  assert.equal(saveStoredRun(methodsBlocked, { taskId: 6, runId: 17 }), false)
  assert.equal(clearStoredRun(methodsBlocked), false)
})

test('a failed replacement clears the stale ID when removal is still permitted', () => {
  let stored = '{"taskId":6,"runId":9}'
  const storage = () => ({
    getItem: () => stored,
    setItem() { throw new Error('QuotaExceededError') },
    removeItem() { stored = null },
  })
  assert.equal(saveStoredRun(storage, { taskId: 6, runId: 17 }), false)
  assert.equal(readStoredRun(storage), null)
})

test('invalid saved data is safely removed, even if removal itself is blocked', () => {
  let removed = 0
  const storage = () => ({
    getItem: () => '{bad json', setItem() {}, removeItem() { removed++ },
  })
  assert.equal(readStoredRun(storage), null)
  assert.equal(removed, 1)
  assert.equal(readStoredRun(() => ({ ...storage(), removeItem() { throw new Error('SecurityError') } })), null)
})

test('slow refreshes never overlap and stop cancels pending polling', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let calls = 0
  let resolve
  const stop = startRunPolling(() => {
    calls++
    return new Promise((done) => { resolve = done })
  }, 5000)
  t.mock.timers.tick(20000)
  assert.equal(calls, 1)
  resolve()
  await Promise.resolve()
  t.mock.timers.tick(5000)
  assert.equal(calls, 2)
  stop()
  resolve()
  await Promise.resolve()
  t.mock.timers.tick(20000)
  assert.equal(calls, 2)
})

test('transient refresh errors do not stop polling', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let calls = 0
  const stop = startRunPolling(async () => {
    calls++
    throw new Error('offline')
  }, 5000)
  await Promise.resolve()
  t.mock.timers.tick(5000)
  assert.equal(calls, 2)
  stop()
  await Promise.resolve()
  t.mock.timers.tick(20000)
  assert.equal(calls, 2)
})
