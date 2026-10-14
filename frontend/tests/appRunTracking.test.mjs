import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import vm from 'node:vm'
import { compileScript, parse } from 'vue/compiler-sfc'
import ts from 'typescript'
import * as vue from 'vue'
import * as tracking from '../src/api/runTracking.ts'
import * as errors from '../src/api/error.ts'

// Exercise the real App.vue setup logic with isolated API/browser dependencies.
// This does not create a real Run, call an LLM, or write user browser storage.
const { descriptor } = parse(readFileSync(new URL('../src/App.vue', import.meta.url), 'utf8'))
const script = compileScript(descriptor, { id: 'qa-run-tracking' })
const compiled = ts.transpileModule(script.content, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
}).outputText

function harness(t, {
  storage, storageGetter, streamThrows = false, eventSourceMissing = false, getRun, getRunSteps, getRunApprovals,
  runTask, approveAction, rejectAction, confirmRetry, createTask, getTasks, retryRun,
} = {}) {
  const messages = { error: [], warning: [], success: [], info: [] }
  const createdStreams = []
  const calls = { create: 0, run: 0, retry: 0, tasks: 0, getRun: 0, steps: 0, approvals: 0, approve: 0, reject: 0 }
  let mounted
  let unmounted
  const run = {
    runId: 17, taskId: 6, status: 'QUEUED', resultText: null,
    errorMessage: null, retryOfRunId: null,
  }
  const fakeWindow = { setTimeout, clearTimeout }
  Object.defineProperty(fakeWindow, 'localStorage', {
    get: storageGetter ?? (() => storage ?? { getItem: () => null, setItem() {}, removeItem() {} }),
  })
  class FakeEventSource {
    static OPEN = 1
    static CLOSED = 2
    readyState = 0
    listeners = new Map()
    constructor(runId) {
      if (streamThrows) throw new Error('EventSource unavailable')
      this.runId = runId
      createdStreams.push(this)
    }
    addEventListener(name, listener) { this.listeners.set(name, listener) }
    close() { this.readyState = FakeEventSource.CLOSED }
  }
  const modules = {
    vue: { ...vue, onMounted: (callback) => { mounted = callback }, onUnmounted: (callback) => { unmounted = callback } },
    'element-plus': {
      ElMessage: Object.fromEntries(Object.keys(messages).map((name) => [name, (text) => messages[name].push(text)])),
      ElMessageBox: { confirm: async () => confirmRetry?.() },
    },
    './api/error': errors,
    './api/runTracking': tracking,
    './api/task': {
      createTask: async (title) => { calls.create++; return createTask?.(title) },
      getTasks: async () => { calls.tasks++; return getTasks ? getTasks() : [{ id: 6, title: 'QA task', status: 'CREATED' }] },
      runTask: async (taskId) => { calls.run++; return runTask ? runTask(taskId) : run },
    },
    './api/run': {
      getRun: async (runId) => { calls.getRun++; return getRun ? getRun(runId) : { ...run, status: 'COMPLETED' } },
      getRunSteps: async (runId) => { calls.steps++; return getRunSteps ? getRunSteps(runId) : [] },
      retryRun: async (runId) => { calls.retry++; return retryRun ? retryRun(runId) : { ...run, retryOfRunId: 9 } },
      // Resolve the constructor inside the component's VM, including a truly absent global.
      openRunEventStream: (runId) => vm.runInContext(`new EventSource(${runId})`, context),
    },
    './api/approval': {
      approveAction: async (id) => { calls.approve++; return approveAction?.(id) },
      rejectAction: async (id, reason) => { calls.reject++; return rejectAction?.(id, reason) },
      getRunApprovals: async (runId) => { calls.approvals++; return getRunApprovals ? getRunApprovals(runId) : [] },
    },
    './api/knowledge': { uploadKnowledgeFile: async () => {} },
  }
  const exported = {}
  const context = vm.createContext({
    exports: exported, window: fakeWindow, MessageEvent,
    ...(eventSourceMissing ? {} : { EventSource: FakeEventSource }),
    require(name) { assert.ok(name in modules, `Unexpected setup dependency: ${name}`); return modules[name] },
  })
  vm.runInContext(compiled, context)
  const view = exported.default.setup({}, { expose() {} })
  t.after(() => unmounted())
  return {
    view, messages, createdStreams, calls, mounted, unmounted,
    hasEventSource: () => vm.runInContext('typeof EventSource !== "undefined"', context),
    restoreEventSource: () => { context.EventSource = FakeEventSource },
  }
}

test('storage write failure must not turn an accepted Run into an error or prevent SSE', async (t) => {
  const qa = harness(t, { storage: { getItem: () => null, setItem() { throw new Error('QuotaExceededError') }, removeItem() {} } })
  await qa.view.handleRunTask({ id: 6, title: 'QA task', status: 'CREATED' })
  assert.equal(qa.calls.run, 1)
  assert.equal(qa.view.traceRunId.value, 17)
  assert.equal(qa.createdStreams.length, 1)
  assert.equal(qa.messages.error.length, 0)
  assert.equal(qa.messages.warning.length, 1)
  assert.equal(qa.view.runningTaskId.value, null)
})

test('Retry continues tracking its new Run even when the storage getter is blocked', async (t) => {
  const qa = harness(t, { storageGetter() { throw new Error('SecurityError') } })
  qa.view.traceRunId.value = 9
  qa.view.traceRunStatus.value = 'FAILED'
  await qa.view.handleRetry()
  assert.equal(qa.calls.retry, 1)
  assert.equal(qa.view.traceRunId.value, 17)
  assert.equal(qa.view.traceRetryOfRunId.value, 9)
  assert.equal(qa.createdStreams.length, 1)
  assert.equal(qa.messages.error.length, 0)
  assert.equal(qa.messages.warning.length, 1)
  assert.equal(qa.view.retryingRun.value, false)
})

test('blocked storage does not reject mounting or hide the task list', async (t) => {
  const qa = harness(t, { storageGetter() { throw new Error('SecurityError') } })
  await assert.doesNotReject(qa.mounted())
  assert.equal(qa.calls.tasks, 1)
  assert.equal(qa.view.tasks.value.length, 1)
  assert.equal(qa.calls.getRun, 0)
})

test('failure to clear a missing saved Run does not escape restoration', async (t) => {
  const qa = harness(t, {
    storage: { getItem: () => '{"taskId":6,"runId":17}', setItem() {}, removeItem() { throw new Error('SecurityError') } },
    getRun: () => Promise.reject({ isAxiosError: true, response: { status: 404 } }),
  })
  await assert.doesNotReject(qa.mounted())
  assert.equal(qa.calls.getRun, 1)
})

test('an unavailable EventSource falls back to GET without resubmitting the accepted Run', async (t) => {
  const qa = harness(t, { streamThrows: true })
  await qa.view.handleRunTask({ id: 6, title: 'QA task', status: 'CREATED' })
  assert.equal(qa.calls.run, 1)
  assert.ok(qa.calls.getRun >= 1)
  assert.equal(qa.messages.error.length, 0)
})

for (const terminal of ['COMPLETED', 'FAILED']) {
  test(`missing EventSource global polls RUNNING then ${terminal} and stops`, async (t) => {
    t.mock.timers.enable({ apis: ['setTimeout'] })
    const qa = harness(t, {
      eventSourceMissing: true,
      getRun: () => ({
        runId: 17, taskId: 6, status: qa.calls.getRun === 1 ? 'RUNNING' : terminal,
        resultText: terminal === 'COMPLETED' ? 'Saved polling result' : null,
        errorMessage: terminal === 'FAILED' ? 'Saved failure' : null, retryOfRunId: null,
      }),
    })
    assert.equal(qa.hasEventSource(), false) // Not a throwing but otherwise present constructor.
    await qa.view.handleRunTask({ id: 6, title: 'QA absent transport', status: 'CREATED' })
    await new Promise(setImmediate)
    assert.equal(qa.createdStreams.length, 0)
    assert.equal(qa.view.traceRunStatus.value, 'RUNNING')
    assert.equal(qa.view.traceConnectionState.value, 'Polling fallback')
    t.mock.timers.tick(5000)
    await new Promise(setImmediate)
    assert.equal(qa.view.traceRunStatus.value, terminal)
    assert.equal(qa.view.runStatusByTaskId.value[6], terminal)
    assert.equal(qa.view.traceResultText.value, terminal === 'COMPLETED' ? 'Saved polling result' : null)
    assert.equal(qa.view.traceErrorMessage.value, terminal === 'FAILED' ? 'Saved failure' : null)
    assert.equal(qa.view.activeRunTaskIds.value.length, 0)
    assert.equal(qa.view.traceConnectionState.value, 'Closed')
    t.mock.timers.tick(30000)
    await new Promise(setImmediate)
    assert.equal(qa.calls.getRun, 2)
    assert.equal(qa.calls.run, 1)
    assert.equal(qa.messages.error.length, 0)
  })
}

test('missing EventSource global recovers SSE with one stream and cancels fallback after snapshot', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const qa = harness(t, {
    eventSourceMissing: true,
    getRun: () => ({ runId: 17, taskId: 6, status: 'RUNNING', resultText: null, errorMessage: null, retryOfRunId: null }),
  })
  await qa.view.handleRunTask({ id: 6, title: 'QA transport recovery', status: 'CREATED' })
  await new Promise(setImmediate)
  assert.equal(qa.view.traceRunStatus.value, 'RUNNING')
  qa.restoreEventSource()
  t.mock.timers.tick(3000)
  await new Promise(setImmediate)
  assert.equal(qa.createdStreams.length, 1)
  snapshot(qa.createdStreams[0], { runStatus: 'RUNNING', approvals: [] })
  assert.equal(qa.view.traceConnectionState.value, 'Connected')
  t.mock.timers.tick(30000)
  await new Promise(setImmediate)
  assert.equal(qa.createdStreams.length, 1)
  assert.equal(qa.calls.getRun, 1)
  assert.equal(qa.calls.run, 1)
})

test('unmount while EventSource is missing cancels timers and ignores an outstanding GET', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const pending = deferred()
  const qa = harness(t, { eventSourceMissing: true, getRun: () => pending.promise })
  await qa.view.handleRunTask({ id: 6, title: 'QA absent transport cleanup', status: 'CREATED' })
  qa.unmounted()
  pending.resolve({ runId: 17, taskId: 6, status: 'COMPLETED', resultText: 'Too late', errorMessage: null, retryOfRunId: null })
  await new Promise(setImmediate)
  qa.restoreEventSource()
  t.mock.timers.tick(30000)
  await new Promise(setImmediate)
  assert.equal(qa.view.traceRunStatus.value, 'QUEUED')
  assert.equal(qa.view.traceResultText.value, null)
  assert.equal(qa.calls.getRun, 1)
  assert.equal(qa.createdStreams.length, 0)
})

test('Retry without EventSource ignores a late GET for the old Run', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const older = deferred()
  const newer = { runId: 18, taskId: 6, status: 'QUEUED', resultText: null, errorMessage: null, retryOfRunId: 17 }
  const qa = harness(t, {
    eventSourceMissing: true,
    retryRun: () => newer,
    getRun: (runId) => runId === 17 ? older.promise : { ...newer, status: 'RUNNING' },
  })
  await qa.view.handleRunTask({ id: 6, title: 'QA switched polling', status: 'CREATED' })
  qa.view.traceRunStatus.value = 'FAILED' // Model an explicit terminal selection before Retry.
  await qa.view.handleRetry()
  await new Promise(setImmediate)
  older.resolve({ runId: 17, taskId: 6, status: 'COMPLETED', resultText: 'Old result', errorMessage: null, retryOfRunId: null })
  await new Promise(setImmediate)
  assert.equal(qa.view.traceRunId.value, 18)
  assert.equal(qa.view.traceRunStatus.value, 'RUNNING')
  assert.equal(qa.view.traceResultText.value, null)
  assert.equal(qa.calls.retry, 1)
})

test('Retry closes the old SSE and ignores its late business events', async (t) => {
  const qa = harness(t, {
    retryRun: () => ({ runId: 18, taskId: 6, status: 'QUEUED', resultText: null, errorMessage: null, retryOfRunId: 17 }),
  })
  await qa.view.handleRunTask({ id: 6, title: 'QA switched stream', status: 'CREATED' })
  const older = qa.createdStreams[0]
  older.listeners.get('run-status')({ data: JSON.stringify({ runId: 17, status: 'FAILED' }) })
  await qa.view.handleRetry()
  assert.equal(older.readyState, 2)
  assert.equal(qa.createdStreams.length, 2)
  older.listeners.get('result-ready')({ data: JSON.stringify({ runId: 17, status: 'COMPLETED', resultText: 'Old result', errorMessage: null }) })
  assert.equal(qa.view.traceRunId.value, 18)
  assert.equal(qa.view.traceRunStatus.value, 'QUEUED')
  assert.equal(qa.view.traceResultText.value, null)
})

test('fallback survives a timed-out GET and stops when the Run becomes terminal', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let attempts = 0
  const qa = harness(t, {
    streamThrows: true,
    getRun: () => {
      attempts++
      if (attempts === 1) return Promise.reject({ isAxiosError: true, code: 'ETIMEDOUT' })
      return { runId: 17, taskId: 6, status: 'COMPLETED', resultText: 'QA answer', errorMessage: null, retryOfRunId: null }
    },
  })
  await qa.view.handleRunTask({ id: 6, title: 'QA task', status: 'CREATED' })
  await new Promise(setImmediate)
  assert.equal(qa.view.traceRunStatus.value, 'QUEUED')
  assert.equal(qa.view.traceConnectionState.value, 'Polling fallback')
  t.mock.timers.tick(5000)
  await new Promise(setImmediate)
  assert.equal(qa.view.traceRunStatus.value, 'COMPLETED')
  assert.equal(qa.view.traceResultText.value, 'QA answer')
  assert.equal(qa.view.traceConnectionState.value, 'Closed')
  assert.equal(qa.view.activeRunTaskIds.value.length, 0)
  t.mock.timers.tick(20000)
  assert.equal(attempts, 2)
  assert.equal(qa.calls.run, 1)
  assert.equal(qa.messages.error.length, 0)
})

test('a temporary restoration failure preserves the saved Run instead of deleting it', async (t) => {
  let removed = 0
  const qa = harness(t, {
    storage: { getItem: () => '{"taskId":6,"runId":17}', setItem() {}, removeItem() { removed++ } },
    getRun: () => Promise.reject({ isAxiosError: true, response: { status: 503 } }),
  })
  await assert.doesNotReject(qa.mounted())
  assert.equal(removed, 0)
  assert.equal(qa.messages.warning.length, 1)
  assert.equal(qa.calls.getRun, 1)
})

test('SSE can still finalize the accepted Run after a quota failure', async (t) => {
  const qa = harness(t, { storage: { getItem: () => null, setItem() { throw new Error('QuotaExceededError') }, removeItem() {} } })
  await qa.view.handleRunTask({ id: 6, title: 'QA task', status: 'CREATED' })
  const source = qa.createdStreams[0]
  source.listeners.get('snapshot')({ data: JSON.stringify({
    runId: 17, runStatus: 'COMPLETED', resultText: 'QA answer', errorMessage: null,
    retryOfRunId: null, steps: [], approvals: [],
  }) })
  assert.equal(qa.view.traceRunStatus.value, 'COMPLETED')
  assert.equal(qa.view.traceResultText.value, 'QA answer')
  assert.equal(qa.view.activeRunTaskIds.value.length, 0)
  assert.equal(source.readyState, 2)
  assert.equal(qa.messages.error.length, 0)
})

for (const operation of ['Run', 'Retry']) {
  test(`accepted ${operation} keeps tracking the same QUEUED Run until dispatch without resubmitting`, async (t) => {
    t.mock.timers.enable({ apis: ['setTimeout'] })
    const saved = []
    const qa = harness(t, {
      storage: { getItem: () => null, setItem: (_key, value) => saved.push(value), removeItem() {} },
    })
    if (operation === 'Run') {
      await qa.view.handleRunTask({ id: 6, title: 'QA task', status: 'CREATED' })
    } else {
      qa.view.traceRunId.value = 9
      qa.view.traceRunStatus.value = 'FAILED'
      await qa.view.handleRetry()
    }

    const source = qa.createdStreams[0]
    source.readyState = 1
    source.onopen()
    source.listeners.get('snapshot')({ data: JSON.stringify({
      runId: 17, runStatus: 'QUEUED', resultText: null, errorMessage: null,
      retryOfRunId: operation === 'Retry' ? 9 : null, steps: [], approvals: [],
    }) })
    assert.equal(qa.view.traceRunId.value, 17)
    assert.equal(source.runId, 17)
    assert.equal(qa.view.traceRunStatus.value, 'QUEUED')
    assert.equal(qa.view.traceConnectionState.value, 'Connected')
    assert.equal(qa.view.activeRunTaskIds.value.includes(6), true)
    assert.equal(JSON.parse(saved[0]).runId, 17)
    assert.match(qa.messages.success[0], /已接收.*Run #17.*等待后台调度/)
    assert.doesNotMatch(qa.messages.success[0], /正在后台执行/)

    // A delayed MQ acknowledgement/delivery is not a reason to create another Run.
    t.mock.timers.tick(120000)
    assert.equal(qa.createdStreams.length, 1)
    assert.equal(qa.calls.run, operation === 'Run' ? 1 : 0)
    assert.equal(qa.calls.retry, operation === 'Retry' ? 1 : 0)
    assert.equal(qa.view.traceRunId.value, 17)
    assert.equal(qa.view.traceRunStatus.value, 'QUEUED')

    source.listeners.get('run-status')({ data: JSON.stringify({ runId: 17, status: 'RUNNING' }) })
    assert.equal(qa.view.traceRunStatus.value, 'RUNNING')
    assert.equal(qa.view.runStatusByTaskId.value[6], 'RUNNING')
    assert.equal(qa.view.activeRunTaskIds.value.includes(6), true)

    source.listeners.get('run-status')({ data: JSON.stringify({ runId: 17, status: 'COMPLETED' }) })
    source.listeners.get('result-ready')({ data: JSON.stringify({
      runId: 17, status: 'COMPLETED', resultText: 'QA dispatch completed', errorMessage: null,
    }) })
    assert.equal(qa.view.traceRunStatus.value, 'COMPLETED')
    assert.equal(qa.view.traceResultText.value, 'QA dispatch completed')
    assert.equal(qa.view.traceConnectionState.value, 'Closed')
    assert.equal(qa.view.activeRunTaskIds.value.length, 0)
    assert.equal(source.readyState, 2)
    assert.equal(qa.calls.run, operation === 'Run' ? 1 : 0)
    assert.equal(qa.calls.retry, operation === 'Retry' ? 1 : 0)
    assert.equal(qa.messages.error.length, 0)
  })
}

const qaApproval = {
  id: 4, runId: 17, stepId: 3, status: 'PENDING', actionType: 'PUBLISH',
  actionSummary: 'QA isolated approval', actionPayload: '{"target":"demo platform","content":"QA"}',
}

function snapshot(source, overrides = {}) {
  source.readyState = 1
  source.onopen()
  source.listeners.get('snapshot')({ data: JSON.stringify({
    runId: 17, runStatus: 'WAITING_APPROVAL', resultText: null, errorMessage: null,
    retryOfRunId: null, steps: [], approvals: [{ approvalId: 4, runId: 17, status: 'PENDING' }],
    ...overrides,
  }) })
}

function deferred() {
  let resolve
  let reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

test('failed approval details recover by GET while a healthy SSE connection keeps the Run waiting', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let attempts = 0
  const qa = harness(t, { getRunApprovals: () => {
    if (++attempts === 1) throw new Error('temporary detail failure')
    return [qaApproval]
  } })
  await qa.view.handleRunTask({ id: 6, title: 'QA task', status: 'CREATED' })
  snapshot(qa.createdStreams[0])
  await new Promise(setImmediate)
  assert.equal(qa.view.traceApprovals.value.length, 0)
  t.mock.timers.tick(5000)
  await new Promise(setImmediate)
  assert.equal(attempts, 2)
  assert.equal(qa.view.pendingApproval()?.id, 4)
  assert.equal(qa.view.traceRunStatus.value, 'WAITING_APPROVAL')
  assert.equal(qa.createdStreams[0].readyState, 1)
  assert.equal(qa.calls.run, 1)
  assert.equal(qa.calls.approve, 0)
  assert.equal(qa.calls.reject, 0)
})

test('older approval response cannot replace a newer SSE-approved decision', async (t) => {
  const older = deferred()
  const qa = harness(t, { getRunApprovals: () => qa.calls.approvals === 1
    ? older.promise : [{ ...qaApproval, status: 'APPROVED' }] })
  await qa.view.handleRunTask({ id: 6, title: 'QA task', status: 'CREATED' })
  const source = qa.createdStreams[0]
  snapshot(source)
  source.listeners.get('approval-update')({ data: JSON.stringify({ approvalId: 4, runId: 17, status: 'APPROVED' }) })
  await new Promise(setImmediate)
  assert.equal(qa.view.approvedApproval()?.id, 4)
  older.resolve([qaApproval])
  await new Promise(setImmediate)
  assert.equal(qa.view.pendingApproval(), undefined)
  assert.equal(qa.view.approvedApproval()?.id, 4)
})

test('older approval response cannot undo an explicit successful Approve response', async (t) => {
  const older = deferred()
  const qa = harness(t, {
    getRunApprovals: () => older.promise,
    approveAction: () => ({ ...qaApproval, status: 'APPROVED' }),
  })
  await qa.view.handleRunTask({ id: 6, title: 'QA task', status: 'CREATED' })
  qa.view.traceApprovals.value = [qaApproval]
  snapshot(qa.createdStreams[0])
  await qa.view.handleApprove(qaApproval)
  older.resolve([qaApproval])
  await new Promise(setImmediate)
  assert.equal(qa.view.approvedApproval()?.id, 4)
  assert.equal(qa.view.pendingApproval(), undefined)
  assert.equal(qa.calls.approve, 1)
})

test('slow restored Run lookup cannot replace a Run explicitly started meanwhile', async (t) => {
  const older = deferred()
  const qa = harness(t, {
    storage: { getItem: () => '{"taskId":6,"runId":9}', setItem() {}, removeItem() {} },
    getRun: () => older.promise,
  })
  const restoring = qa.mounted()
  await new Promise(setImmediate)
  await qa.view.handleRunTask({ id: 6, title: 'QA new run', status: 'CREATED' })
  older.resolve({ runId: 9, taskId: 6, status: 'COMPLETED', resultText: 'Older answer', errorMessage: null, retryOfRunId: null })
  await restoring
  assert.equal(qa.view.traceRunId.value, 17)
  assert.equal(qa.view.traceRunStatus.value, 'QUEUED')
  assert.equal(qa.view.traceResultText.value, null)
  assert.equal(qa.calls.run, 1)
})

test('active restoration starts SSE even when approval details would fail', async (t) => {
  const qa = harness(t, {
    storage: { getItem: () => '{"taskId":6,"runId":17}', setItem() {}, removeItem() {} },
    getRun: () => ({ runId: 17, taskId: 6, status: 'WAITING_APPROVAL', resultText: null, errorMessage: null, retryOfRunId: null }),
    getRunApprovals: () => { throw new Error('detail unavailable') },
  })
  await qa.mounted()
  assert.equal(qa.createdStreams.length, 1)
  assert.equal(qa.view.activeRunTaskIds.value.includes(6), true)
  assert.equal(qa.view.traceRunId.value, 17)
})

test('a secondary detail 404 must not erase an existing restored Run', async (t) => {
  let removed = 0
  const qa = harness(t, {
    storage: { getItem: () => '{"taskId":6,"runId":17}', setItem() {}, removeItem() { removed++ } },
    getRun: () => ({ runId: 17, taskId: 6, status: 'COMPLETED', resultText: 'Saved answer', errorMessage: null, retryOfRunId: null }),
    getRunSteps: () => { throw { isAxiosError: true, response: { status: 404 } } },
  })
  await qa.mounted()
  assert.equal(removed, 0)
  assert.equal(qa.view.traceResultText.value, 'Saved answer')
})

for (const stop of ['terminal', 'unmount', 'new Run']) {
  test(`approval GET retry stops on ${stop} without submitting a decision`, async (t) => {
    t.mock.timers.enable({ apis: ['setTimeout'] })
    const qa = harness(t, {
      getRunApprovals: () => { throw new Error('temporarily unavailable') },
      runTask: (taskId) => ({ runId: taskId === 6 ? 17 : 18, taskId, status: 'QUEUED', resultText: null, errorMessage: null, retryOfRunId: null }),
    })
    await qa.view.handleRunTask({ id: 6, title: 'QA run', status: 'CREATED' })
    snapshot(qa.createdStreams[0])
    await new Promise(setImmediate)
    if (stop === 'terminal') {
      qa.createdStreams[0].listeners.get('result-ready')({ data: JSON.stringify({
        runId: 17, status: 'COMPLETED', resultText: 'QA result', errorMessage: null,
      }) })
    } else if (stop === 'unmount') {
      qa.unmounted()
    } else {
      await qa.view.handleRunTask({ id: 8, title: 'QA newer run', status: 'CREATED' })
    }
    t.mock.timers.tick(30000)
    await new Promise(setImmediate)
    assert.equal(qa.calls.approvals, 1)
    assert.equal(qa.calls.approve, 0)
    assert.equal(qa.calls.reject, 0)
  })
}

test('late old restoration 404 cannot clear the newly saved accepted Run', async (t) => {
  const older = deferred()
  let stored = '{"taskId":6,"runId":9}'
  let removed = 0
  const qa = harness(t, {
    storage: { getItem: () => stored, setItem: (_key, value) => { stored = value }, removeItem() { removed++; stored = null } },
    getRun: () => older.promise,
  })
  const restoring = qa.mounted()
  await new Promise(setImmediate)
  await qa.view.handleRunTask({ id: 6, title: 'QA new run', status: 'CREATED' })
  older.reject({ isAxiosError: true, response: { status: 404 } })
  await restoring
  assert.equal(JSON.parse(stored).runId, 17)
  assert.equal(removed, 0)
  assert.equal(qa.view.traceRunId.value, 17)
})

for (const failingDetail of ['steps', 'approvals']) {
  test(`fallback still shows terminal result when ${failingDetail} GET fails`, async (t) => {
    t.mock.timers.enable({ apis: ['setTimeout'] })
    const unavailable = () => { throw { isAxiosError: true, response: { status: 404 } } }
    const qa = harness(t, {
      streamThrows: true,
      getRun: () => ({ runId: 17, taskId: 6, status: 'COMPLETED', resultText: 'Authoritative saved answer', errorMessage: null, retryOfRunId: null }),
      getRunSteps: failingDetail === 'steps' ? unavailable : undefined,
      getRunApprovals: failingDetail === 'approvals' ? unavailable : undefined,
    })
    await qa.view.handleRunTask({ id: 6, title: 'QA fallback', status: 'CREATED' })
    await new Promise(setImmediate)
    assert.equal(qa.view.traceRunStatus.value, 'COMPLETED')
    assert.equal(qa.view.traceResultText.value, 'Authoritative saved answer')
    assert.equal(qa.view.traceConnectionState.value, 'Closed')
    t.mock.timers.tick(30000)
    await new Promise(setImmediate)
    assert.equal(qa.calls.getRun, 1)
  })
}

test('another Run polling cannot cancel current trace approval recovery', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let detailAttempts = 0
  const qa = harness(t, {
    runTask: (taskId) => ({ runId: taskId === 6 ? 17 : 18, taskId, status: 'QUEUED', resultText: null, errorMessage: null, retryOfRunId: null }),
    getRun: (runId) => ({ runId, taskId: 6, status: 'RUNNING', resultText: null, errorMessage: null, retryOfRunId: null }),
    getRunApprovals: (runId) => {
      if (runId === 17) return []
      if (++detailAttempts === 1) throw new Error('temporary trace detail failure')
      return [{ ...qaApproval, id: 5, runId: 18 }]
    },
  })
  await qa.view.handleRunTask({ id: 6, title: 'QA older background task', status: 'CREATED' })
  await qa.view.handleRunTask({ id: 8, title: 'QA current task', status: 'CREATED' })
  snapshot(qa.createdStreams[1], { runId: 18, approvals: [{ approvalId: 5, runId: 18, status: 'PENDING' }] })
  await new Promise(setImmediate)
  qa.createdStreams[0].listeners.get('error')({})
  await new Promise(setImmediate)
  t.mock.timers.tick(5000)
  await new Promise(setImmediate)
  assert.equal(detailAttempts, 2)
  assert.equal(qa.view.pendingApproval()?.id, 5)
  assert.equal(qa.view.traceRunId.value, 18)
  assert.equal(qa.calls.approve, 0)
})

test('old approval read cannot restore PENDING after a successful Reject', async (t) => {
  const older = deferred()
  const qa = harness(t, {
    getRunApprovals: () => older.promise,
    rejectAction: () => ({ ...qaApproval, status: 'REJECTED' }),
  })
  await qa.view.handleRunTask({ id: 6, title: 'QA task', status: 'CREATED' })
  qa.view.traceApprovals.value = [qaApproval]
  snapshot(qa.createdStreams[0])
  await qa.view.handleReject(qaApproval)
  older.resolve([qaApproval])
  await new Promise(setImmediate)
  assert.equal(qa.view.traceApprovals.value[0].status, 'REJECTED')
  assert.equal(qa.view.pendingApproval(), undefined)
  assert.equal(qa.calls.reject, 1)
})

test('Retry confirmation never submits against a different Run selected meanwhile', async (t) => {
  const confirmation = deferred()
  const qa = harness(t, { confirmRetry: () => confirmation.promise })
  qa.view.traceRunId.value = 9
  qa.view.traceRunStatus.value = 'FAILED'
  const retrying = qa.view.handleRetry()
  await new Promise(setImmediate)
  // Model a selection change, not an extra Start Run request while a confirmation is busy.
  qa.view.traceRunId.value = 18
  qa.view.traceRunStatus.value = 'QUEUED'
  confirmation.resolve()
  await retrying
  assert.equal(qa.calls.retry, 0)
  assert.equal(qa.view.traceRunId.value, 18)
})

test('rapid repeated Create/Enter submits the task only once while the POST is pending', async (t) => {
  const pending = deferred()
  const qa = harness(t, { createTask: () => pending.promise })
  qa.view.title.value = 'QA duplicate Enter'
  const first = qa.view.handleCreateTask()
  const repeated = qa.view.handleCreateTask()
  assert.equal(qa.calls.create, 1)
  pending.resolve()
  await Promise.all([first, repeated])
  assert.equal(qa.view.creating.value, false)
})

test('accepted task creation does not erase a new title typed while the POST was pending', async (t) => {
  const pending = deferred()
  const qa = harness(t, { createTask: () => pending.promise })
  qa.view.title.value = 'QA submitted title'
  const creating = qa.view.handleCreateTask()
  qa.view.title.value = 'QA next draft title'
  pending.resolve()
  await creating
  assert.equal(qa.view.title.value, 'QA next draft title')
  assert.equal(qa.calls.create, 1)
})

test('older task list response cannot replace a newer refreshed list', async (t) => {
  const older = deferred()
  const newer = deferred()
  const qa = harness(t, { getTasks: () => qa.calls.tasks === 1 ? older.promise : newer.promise })
  const oldRead = qa.view.loadTasks()
  const newRead = qa.view.loadTasks()
  newer.resolve([{ id: 8, title: 'QA newly created task', status: 'CREATED' }])
  await newRead
  older.resolve([{ id: 6, title: 'QA old task', status: 'CREATED' }])
  await oldRead
  assert.equal(qa.view.tasks.value[0].id, 8)
})

test('older list completion cannot clear the loading flag of a newer pending read', async (t) => {
  const older = deferred()
  const newer = deferred()
  const qa = harness(t, { getTasks: () => qa.calls.tasks === 1 ? older.promise : newer.promise })
  const oldRead = qa.view.loadTasks()
  const newRead = qa.view.loadTasks()
  older.resolve([])
  await oldRead
  assert.equal(qa.view.loading.value, true)
  newer.resolve([])
  await newRead
  assert.equal(qa.view.loading.value, false)
})

test('stale task list error cannot show a failure after the newer list succeeded', async (t) => {
  const older = deferred()
  const qa = harness(t, { getTasks: () => qa.calls.tasks === 1 ? older.promise : [] })
  const oldRead = qa.view.loadTasks()
  await qa.view.loadTasks()
  older.reject(new Error('old request failed after newer success'))
  await oldRead
  assert.equal(qa.messages.error.length, 0)
})

test('pending list read does not update tasks after leaving the page', async (t) => {
  const pending = deferred()
  const qa = harness(t, { getTasks: () => pending.promise })
  const reading = qa.view.loadTasks()
  qa.unmounted()
  pending.resolve([{ id: 8, title: 'QA invisible result', status: 'CREATED' }])
  await reading
  assert.equal(qa.view.tasks.value.length, 0)
  assert.equal(qa.messages.error.length, 0)
})

test('rapid repeated Start Run handler calls submit only one pending POST', async (t) => {
  const pending = deferred()
  const qa = harness(t, { runTask: () => pending.promise })
  const task = { id: 6, title: 'QA one pending Run', status: 'CREATED' }
  const first = qa.view.handleRunTask(task)
  const repeated = qa.view.handleRunTask(task)
  assert.equal(qa.calls.run, 1)
  pending.resolve({ runId: 17, taskId: 6, status: 'QUEUED', resultText: null, errorMessage: null, retryOfRunId: null })
  await Promise.all([first, repeated])
  assert.equal(qa.createdStreams.length, 1)
})

test('an already tracked active task cannot submit another Run through the handler', async (t) => {
  const qa = harness(t)
  const task = { id: 6, title: 'QA active task', status: 'CREATED' }
  await qa.view.handleRunTask(task)
  await qa.view.handleRunTask(task)
  assert.equal(qa.calls.run, 1)
})

test('pending Start Run prevents Retry from creating a competing Run', async (t) => {
  const pending = deferred()
  const qa = harness(t, { runTask: () => pending.promise })
  qa.view.traceRunId.value = 9
  qa.view.traceRunStatus.value = 'FAILED'
  const starting = qa.view.handleRunTask({ id: 6, title: 'QA Start pending', status: 'CREATED' })
  await qa.view.handleRetry()
  assert.equal(qa.calls.retry, 0)
  pending.resolve({ runId: 18, taskId: 6, status: 'QUEUED', resultText: null, errorMessage: null, retryOfRunId: null })
  await starting
  assert.equal(qa.view.traceRunId.value, 18)
})

test('pending Retry prevents Start Run from creating a competing Run', async (t) => {
  const pending = deferred()
  const qa = harness(t, { retryRun: () => pending.promise })
  qa.view.traceRunId.value = 9
  qa.view.traceRunStatus.value = 'FAILED'
  const retrying = qa.view.handleRetry()
  await new Promise(setImmediate)
  await qa.view.handleRunTask({ id: 8, title: 'QA competing Start', status: 'CREATED' })
  assert.equal(qa.calls.run, 0)
  pending.resolve({ runId: 17, taskId: 6, status: 'QUEUED', resultText: null, errorMessage: null, retryOfRunId: 9 })
  await retrying
  assert.equal(qa.calls.retry, 1)
  assert.equal(qa.view.traceRunId.value, 17)
})

test('a finished task can still create a distinct new Run normally', async (t) => {
  const qa = harness(t, { runTask: () => ({
    runId: qa.calls.run === 1 ? 17 : 18, taskId: 6, status: 'QUEUED',
    resultText: null, errorMessage: null, retryOfRunId: null,
  }) })
  const task = { id: 6, title: 'QA sequential Runs', status: 'CREATED' }
  await qa.view.handleRunTask(task)
  snapshot(qa.createdStreams[0], { runStatus: 'COMPLETED', resultText: 'QA first answer', approvals: [] })
  await qa.view.handleRunTask(task)
  assert.equal(qa.calls.run, 2)
  assert.equal(qa.view.traceRunId.value, 18)
  assert.equal(qa.view.traceRunStatus.value, 'QUEUED')
})

test('a failed creation releases the guard for a later explicit request, without auto-resubmitting', async (t) => {
  const qa = harness(t, { createTask: () => { if (qa.calls.create === 1) throw new Error('not accepted') } })
  qa.view.title.value = 'QA manual second attempt'
  await qa.view.handleCreateTask()
  assert.equal(qa.calls.create, 1)
  assert.equal(qa.view.creating.value, false)
  await qa.view.handleCreateTask()
  assert.equal(qa.calls.create, 2)
  assert.equal(qa.view.creating.value, false)
})
