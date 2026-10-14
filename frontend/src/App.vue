<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { uploadKnowledgeFile } from './api/knowledge'
import { apiErrorMessage, isMissingResource } from './api/error'
import { clearStoredRun, readStoredRun, saveStoredRun, startRunPolling } from './api/runTracking'
import { createTask, getTasks, runTask } from './api/task'
import { getRun, getRunSteps, openRunEventStream, retryRun } from './api/run'
import { approveAction, getRunApprovals, rejectAction } from './api/approval'
import type { AgentApproval, AgentApprovalStatus } from './types/approval'
import type { AgentTask, AgentTaskStatus } from './types/task'
import type { AgentRunStatus } from './types/run'
import type { AgentStep, AgentStepStatus } from './types/step'
import type { ResultEvent, RunSnapshot, RunStatusEvent } from './types/events'

const tasks = ref<AgentTask[]>([])
const title = ref('')
const loading = ref(false)
const creating = ref(false)
const runningTaskId = ref<number | null>(null)
const runStreams = new Map<number, EventSource>()
// Standard readyState values; fallback must not require an EventSource global.
const STREAM_OPEN = 1
const STREAM_CLOSED = 2
const fallbackTimers = new Map<number, () => void>()
const runSessions = new Map<number, symbol>()
const recoveredStreams = new WeakSet<EventSource>()
let componentDisposed = false
let taskListReadRevision = 0
let traceSelectionRevision = 0
let approvalReadRevision = 0
let approvalRetryTimer: number | undefined
const reconnectTimers = new Map<number, number>()
const runStatusByTaskId = ref<Record<number, AgentRunStatus>>({})
const activeRunTaskIds = ref<number[]>([])
const traceRunId = ref<number | null>(null)
const traceSteps = ref<AgentStep[]>([])
const traceRunStatus = ref<AgentRunStatus | null>(null)
const traceResultText = ref<string | null>(null)
const traceErrorMessage = ref<string | null>(null)
const traceRetryOfRunId = ref<number | null>(null)
const traceConnectionState = ref<'Connected' | 'Reconnecting' | 'Polling fallback' | 'Closed'>('Closed')
const retryingRun = ref(false)
const traceApprovals = ref<AgentApproval[]>([])
const decisionReason = ref('')
const decidingApproval = ref(false)
const uploadingKnowledge = ref(false)
const knowledgeUploadMessage = ref('')
const runStorage = () => window.localStorage
const taskCounts = computed(() => ({
  total: tasks.value.length,
  created: tasks.value.filter((task) => task.status === 'CREATED').length,
  completed: tasks.value.filter((task) => task.status === 'COMPLETED').length,
  failed: tasks.value.filter((task) => task.status === 'FAILED').length,
}))

function isTerminalStatus(status: AgentRunStatus) {
  return status === 'COMPLETED' || status === 'FAILED'
}

function rememberActiveRun(taskId: number, runId: number) {
  if (!saveStoredRun(runStorage, { taskId, runId })) {
    ElMessage.warning(`Run #${runId} 已创建，但本地记录无法保存。当前页面会继续跟踪，刷新后无法自动恢复此 Run。`)
  }
}

function pendingApproval(): AgentApproval | undefined {
  return traceApprovals.value.find((approval) => approval.status === 'PENDING')
}

function approvedApproval(): AgentApproval | undefined {
  return traceApprovals.value.find((approval) => approval.status === 'APPROVED')
}

function cancelApprovalReads() {
  approvalReadRevision++
  if (approvalRetryTimer !== undefined) window.clearTimeout(approvalRetryTimer)
  approvalRetryTimer = undefined
}

function applyApprovalStatuses(updates: RunSnapshot['approvals']) {
  const statuses = new Map<number, AgentApprovalStatus>()
  for (const update of updates) {
    if (update.runId === traceRunId.value
      && (update.status === 'PENDING' || update.status === 'APPROVED' || update.status === 'REJECTED')) {
      statuses.set(update.approvalId, update.status)
    }
  }
  traceApprovals.value = traceApprovals.value.map((approval) => {
    const status = statuses.get(approval.id)
    return status ? { ...approval, status } : approval
  })
}

function reloadApprovalDetails(runId: number) {
  if (componentDisposed || traceRunId.value !== runId) return
  cancelApprovalReads()
  const revision = approvalReadRevision
  const isCurrentRead = () => !componentDisposed && traceRunId.value === runId && revision === approvalReadRevision
  void getRunApprovals(runId).then((approvals) => {
    if (isCurrentRead()) traceApprovals.value = approvals
  }).catch(() => {
    if (!isCurrentRead() || traceRunStatus.value === null || isTerminalStatus(traceRunStatus.value)) return
    // A healthy SSE stream does not resend its snapshot just because this payload GET failed.
    // Retry only the read; never approve/reject or start another Run automatically.
    approvalRetryTimer = window.setTimeout(() => {
      approvalRetryTimer = undefined
      if (isCurrentRead()) reloadApprovalDetails(runId)
    }, 5000)
  })
}

function approvalField(approval: AgentApproval, field: 'target' | 'content' | 'url' | 'value' | 'browserAction'): string {
  try {
    const payload = JSON.parse(approval.actionPayload) as Record<string, unknown>
    return typeof payload[field] === 'string' ? payload[field] : ''
  } catch {
    return ''
  }
}

function browserTarget(approval: AgentApproval): string {
  try {
    const payload = JSON.parse(approval.actionPayload) as { target?: { tag?: string; text?: string; ariaLabel?: string; ref?: string } }
    const target = payload.target
    return target ? [target.ref, target.tag, target.text || target.ariaLabel].filter(Boolean).join(' · ') : ''
  } catch {
    return ''
  }
}

function isTaskRunActive(taskId: number) {
  return activeRunTaskIds.value.includes(taskId)
}

function statusTagType(status: AgentTaskStatus): 'info' | 'warning' | 'success' | 'danger' {
  switch (status) {
    case 'CREATED':
      return 'info'
    case 'RUNNING':
      return 'warning'
    case 'COMPLETED':
      return 'success'
    case 'FAILED':
      return 'danger'
  }
}

function runStatusTagType(status: AgentRunStatus): 'info' | 'warning' | 'success' | 'danger' {
  switch (status) {
    case 'QUEUED':
      return 'info'
    case 'RUNNING':
      return 'warning'
    case 'WAITING_APPROVAL':
      return 'warning'
    case 'COMPLETED':
      return 'success'
    case 'FAILED':
      return 'danger'
  }
}

function stepStatusTagType(status: AgentStepStatus): 'info' | 'warning' | 'success' | 'danger' {
  switch (status) {
    case 'PENDING':
      return 'info'
    case 'RUNNING':
      return 'warning'
    case 'WAITING_APPROVAL':
      return 'warning'
    case 'COMPLETED':
      return 'success'
    case 'FAILED':
      return 'danger'
  }
}

function stepMarker(status: AgentStepStatus) {
  if (status === 'COMPLETED') {
    return '✓'
  }

  if (status === 'FAILED') {
    return '✕'
  }

  return '●'
}

async function loadTasks() {
  if (componentDisposed) return
  const revision = ++taskListReadRevision
  const isCurrentRead = () => !componentDisposed && revision === taskListReadRevision
  loading.value = true

  try {
    const latestTasks = await getTasks()
    if (isCurrentRead()) tasks.value = latestTasks
  } catch {
    if (isCurrentRead()) ElMessage.error('无法加载任务列表，请确认后端正在运行。')
  } finally {
    if (isCurrentRead()) loading.value = false
  }
}

function stopRunStream(taskId: number, runId: number) {
  runSessions.delete(runId)
  runStreams.get(runId)?.close()
  runStreams.delete(runId)
  const timer = fallbackTimers.get(runId)
  timer?.()
  fallbackTimers.delete(runId)
  const reconnectTimer = reconnectTimers.get(runId)
  if (reconnectTimer !== undefined) window.clearTimeout(reconnectTimer)
  reconnectTimers.delete(runId)
  activeRunTaskIds.value = activeRunTaskIds.value.filter((activeTaskId) => activeTaskId !== taskId)
  if (traceRunId.value === runId) {
    cancelApprovalReads()
    traceConnectionState.value = 'Closed'
  }
}

function stopAllRunStreams() {
  cancelApprovalReads()
  runSessions.clear()
  runStreams.forEach((source) => source.close())
  runStreams.clear()
  fallbackTimers.forEach((stop) => stop())
  fallbackTimers.clear()
  reconnectTimers.forEach((timer) => window.clearTimeout(timer))
  reconnectTimers.clear()
}

async function refreshRunFromDatabase(taskId: number, runId: number, session: symbol) {
  try {
    const run = await getRun(runId)
    if (runSessions.get(runId) !== session) return
    const recovered = runStreams.get(runId)
    if (recovered?.readyState === STREAM_OPEN && recoveredStreams.has(recovered)) return
    if (traceRunId.value !== runId) {
      // Background Runs need their row status, not the current trace's approval read/timer.
      runStatusByTaskId.value = { ...runStatusByTaskId.value, [taskId]: run.status }
      if (isTerminalStatus(run.status)) stopRunStream(taskId, runId)
      return
    }
    cancelApprovalReads()
    const approvalRevision = approvalReadRevision
    const [steps, approvals] = await Promise.allSettled([getRunSteps(runId), getRunApprovals(runId)])
    if (runSessions.get(runId) !== session) return
    const stream = runStreams.get(runId)
    if (stream?.readyState === STREAM_OPEN && recoveredStreams.has(stream)) return
    runStatusByTaskId.value = { ...runStatusByTaskId.value, [taskId]: run.status }

    if (traceRunId.value === runId) {
      if (steps.status === 'fulfilled') traceSteps.value = steps.value
      traceRunStatus.value = run.status
      traceResultText.value = run.resultText
      traceErrorMessage.value = run.errorMessage
      traceRetryOfRunId.value = run.retryOfRunId
      if (approvals.status === 'fulfilled' && approvalRevision === approvalReadRevision) {
        traceApprovals.value = approvals.value
      }
    }
    if (isTerminalStatus(run.status)) stopRunStream(taskId, runId)
  } catch {
    // A network error is not an AgentRun failure; EventSource keeps reconnecting.
  }
}

function startFallbackPolling(taskId: number, runId: number) {
  const session = runSessions.get(runId)
  if (!session) return
  if (traceRunId.value === runId) traceConnectionState.value = 'Polling fallback'
  if (fallbackTimers.has(runId)) return
  fallbackTimers.set(runId, startRunPolling(() => refreshRunFromDatabase(taskId, runId, session)))
}

function parseEvent<T>(event: Event): T | null {
  try {
    return JSON.parse((event as MessageEvent<string>).data) as T
  } catch {
    return null
  }
}

function scheduleStreamReconnect(taskId: number, runId: number, session: symbol) {
  if (reconnectTimers.has(runId)) return
  reconnectTimers.set(runId, window.setTimeout(() => {
    reconnectTimers.delete(runId)
    if (runSessions.get(runId) === session) openStream(taskId, runId)
  }, 3000))
}

function openStream(taskId: number, runId: number) {
  if (runStreams.has(runId)) return
  const session = runSessions.get(runId) ?? Symbol('run session')
  runSessions.set(runId, session)
  let source: EventSource
  try {
    source = openRunEventStream(runId)
  } catch {
    // The Run was already accepted; unavailable browser transport is not a run failure.
    startFallbackPolling(taskId, runId)
    scheduleStreamReconnect(taskId, runId, session)
    return
  }
  runStreams.set(runId, source)
  const isCurrentStream = () => runSessions.get(runId) === session && runStreams.get(runId) === source
  if (traceRunId.value === runId) traceConnectionState.value = 'Reconnecting'

  source.onopen = () => {
    if (!isCurrentStream()) return
    // Opening the socket does not guarantee state recovery: wait for snapshot.
    if (traceRunId.value === runId && !fallbackTimers.has(runId)) traceConnectionState.value = 'Reconnecting'
  }

  source.addEventListener('snapshot', (event) => {
    if (!isCurrentStream()) return
    const snapshot = parseEvent<RunSnapshot>(event)
    if (!snapshot || snapshot.runId !== runId || !Array.isArray(snapshot.steps) || !Array.isArray(snapshot.approvals)) return
    recoveredStreams.add(source)
    fallbackTimers.get(runId)?.()
    fallbackTimers.delete(runId)
    if (traceRunId.value === runId) traceConnectionState.value = 'Connected'
    runStatusByTaskId.value = { ...runStatusByTaskId.value, [taskId]: snapshot.runStatus }
    if (traceRunId.value === runId) {
      traceRunStatus.value = snapshot.runStatus
      traceResultText.value = snapshot.resultText
      traceErrorMessage.value = snapshot.errorMessage
      traceRetryOfRunId.value = snapshot.retryOfRunId
      traceSteps.value = snapshot.steps
      if (snapshot.approvals.length > 0) {
        applyApprovalStatuses(snapshot.approvals)
        reloadApprovalDetails(runId)
      } else {
        cancelApprovalReads()
        traceApprovals.value = []
      }
    }
    if (isTerminalStatus(snapshot.runStatus)) stopRunStream(taskId, runId)
  })

  source.addEventListener('run-status', (event) => {
    if (!isCurrentStream()) return
    const update = parseEvent<RunStatusEvent>(event)
    if (!update || update.runId !== runId) return
    runStatusByTaskId.value = { ...runStatusByTaskId.value, [taskId]: update.status }
    if (traceRunId.value === runId) traceRunStatus.value = update.status
  })

  source.addEventListener('step-update', (event) => {
    if (!isCurrentStream()) return
    const step = parseEvent<AgentStep>(event)
    if (!step || step.runId !== runId || traceRunId.value !== runId) return
    traceSteps.value = [...traceSteps.value.filter((old) => old.id !== step.id), step]
      .sort((left, right) => left.stepOrder - right.stepOrder)
  })

  source.addEventListener('approval-update', (event) => {
    if (!isCurrentStream()) return
    const update = parseEvent<{ approvalId: number; runId: number; status: string }>(event)
    if (!update || update.runId !== runId || traceRunId.value !== runId) return
    applyApprovalStatuses([update])
    // The SSE event intentionally excludes the browser action payload.
    reloadApprovalDetails(runId)
  })

  source.addEventListener('result-ready', (event) => {
    if (!isCurrentStream()) return
    const result = parseEvent<ResultEvent>(event)
    if (!result || result.runId !== runId) return
    runStatusByTaskId.value = { ...runStatusByTaskId.value, [taskId]: result.status }
    if (traceRunId.value === runId) {
      traceRunStatus.value = result.status
      traceResultText.value = result.resultText
      traceErrorMessage.value = result.errorMessage
    }
    stopRunStream(taskId, runId)
  })

  source.addEventListener('error', (event) => {
    if (event instanceof MessageEvent) {
      // Business error text is shown by result-ready; do not confuse it with a broken connection.
      return
    }
    if (!isCurrentStream()) return
    recoveredStreams.delete(source)
    if (traceRunId.value === runId) traceConnectionState.value = 'Reconnecting'
    startFallbackPolling(taskId, runId)
    if (source.readyState === STREAM_CLOSED) {
      runStreams.delete(runId)
      scheduleStreamReconnect(taskId, runId, session)
    }
  })
}

async function handleApprove(approval: AgentApproval) {
  if (decidingApproval.value) return
  decidingApproval.value = true
  try {
    const decided = await approveAction(approval.id)
    if (componentDisposed || traceRunId.value !== approval.runId) return
    cancelApprovalReads()
    traceApprovals.value = traceApprovals.value.map((item) => item.id === decided.id ? decided : item)
    ElMessage.success('已批准，后台将恢复执行。')
  } catch (error) {
    if (componentDisposed || traceRunId.value !== approval.runId) return
    ElMessage.error(apiErrorMessage(error, '无法确认恢复消息是否送达，请刷新审批状态后重试。'))
    reloadApprovalDetails(approval.runId)
  } finally {
    decidingApproval.value = false
  }
}

async function handleReject(approval: AgentApproval) {
  if (decidingApproval.value) return
  decidingApproval.value = true
  try {
    const decided = await rejectAction(approval.id, decisionReason.value.trim())
    if (componentDisposed || traceRunId.value !== approval.runId) return
    cancelApprovalReads()
    traceApprovals.value = traceApprovals.value.map((item) => item.id === decided.id ? decided : item)
    ElMessage.info('操作已拒绝。')
  } catch (error) {
    if (!componentDisposed && traceRunId.value === approval.runId) {
      ElMessage.error(apiErrorMessage(error, '拒绝失败；该审批可能已被处理。'))
      reloadApprovalDetails(approval.runId)
    }
  } finally {
    decidingApproval.value = false
  }
}

async function restoreActiveRun() {
  // Background restoration must never replace a Run the user explicitly selected meanwhile.
  if (traceSelectionRevision !== 0) return
  const selectionRevision = traceSelectionRevision
  const isCurrentRestore = () => !componentDisposed && traceSelectionRevision === selectionRevision
  const parsed = readStoredRun(runStorage)
  if (!parsed) return

  try {
    const { runId } = parsed
    const run = await getRun(runId)
    if (!isCurrentRestore()) return
    const taskId = run.taskId
    cancelApprovalReads()
    const approvalRevision = approvalReadRevision
    traceRunId.value = runId
    traceRunStatus.value = run.status
    traceResultText.value = run.resultText
    traceErrorMessage.value = run.errorMessage
    traceRetryOfRunId.value = run.retryOfRunId
    traceSteps.value = []
    traceApprovals.value = []
    runStatusByTaskId.value = { ...runStatusByTaskId.value, [taskId]: run.status }
    if (!isTerminalStatus(run.status)) {
      activeRunTaskIds.value = [...new Set([...activeRunTaskIds.value, taskId])]
      openStream(taskId, runId)
      return // Snapshot/GET fallback loads details; they cannot prevent live tracking from starting.
    }
    const [steps, approvals] = await Promise.allSettled([getRunSteps(runId), getRunApprovals(runId)])
    if (!isCurrentRestore() || traceRunId.value !== runId) return
    if (steps.status === 'fulfilled') traceSteps.value = steps.value
    if (approvals.status === 'fulfilled' && approvalRevision === approvalReadRevision) {
      traceApprovals.value = approvals.value
    }
    if (steps.status === 'rejected' || approvals.status === 'rejected') {
      ElMessage.warning('执行状态和结果已恢复，部分步骤或审批详情暂不可用，请稍后刷新。')
    }
  } catch (error: unknown) {
    if (!isCurrentRestore()) return
    if (isMissingResource(error)) {
      clearStoredRun(runStorage)
    } else {
      ElMessage.warning('暂时无法恢复执行记录，记录已保留，请在后端恢复后刷新页面。')
    }
  }
}

async function handleCreateTask() {
  if (componentDisposed || creating.value) return
  const submittedTitle = title.value
  const taskTitle = submittedTitle.trim()

  if (!taskTitle) {
    ElMessage.warning('请输入任务标题。')
    return
  }
  if (Array.from(taskTitle).length > 255) {
    ElMessage.warning('任务标题不能超过 255 个字符。')
    return
  }

  creating.value = true

  try {
    await createTask(taskTitle)
    if (componentDisposed) return
    if (title.value === submittedTitle) title.value = ''
    ElMessage.success('任务已创建。')
    await loadTasks()
  } catch (error) {
    if (!componentDisposed) ElMessage.error(apiErrorMessage(error, '创建任务失败，请确认后端正在运行。'))
  } finally {
    creating.value = false
  }
}

async function handleKnowledgeFileChange(uploadFile: { raw?: File }) {
  if (!uploadFile.raw) {
    ElMessage.error('无法读取所选文件。')
    return
  }

  uploadingKnowledge.value = true
  knowledgeUploadMessage.value = ''

  try {
    const result = await uploadKnowledgeFile(uploadFile.raw)
    knowledgeUploadMessage.value = `Uploaded successfully · Indexed ${result.chunkCount} chunks`
    ElMessage.success(`${result.fileName} 已建立知识库索引。`)
  } catch (error: unknown) {
    knowledgeUploadMessage.value = ''
    ElMessage.error(apiErrorMessage(error, '文件上传或建立索引失败，请检查文件、PGvector 和 Embedding 配置。'))
  } finally {
    uploadingKnowledge.value = false
  }
}

async function handleRunTask(task: AgentTask) {
  if (componentDisposed || runningTaskId.value !== null || retryingRun.value || isTaskRunActive(task.id)) return
  traceSelectionRevision++
  runningTaskId.value = task.id

  try {
    const run = await runTask(task.id)
    if (componentDisposed) return
    cancelApprovalReads()
    runStatusByTaskId.value = { ...runStatusByTaskId.value, [task.id]: run.status }
    activeRunTaskIds.value = [...activeRunTaskIds.value, task.id]
    traceRunId.value = run.runId
    traceSteps.value = []
    traceRunStatus.value = run.status
    traceResultText.value = run.resultText
    traceErrorMessage.value = run.errorMessage
    traceRetryOfRunId.value = run.retryOfRunId
    traceApprovals.value = []
    decisionReason.value = ''
    rememberActiveRun(task.id, run.runId)
    ElMessage.success(`已接收 Run #${run.runId}，等待后台调度，页面会持续跟踪状态。`)
    openStream(task.id, run.runId)
  } catch (error: unknown) {
    if (!componentDisposed) ElMessage.error(apiErrorMessage(error, '任务执行失败，请确认后端和 AI 配置。'))
  } finally {
    runningTaskId.value = null
  }
}

async function handleRetry() {
  if (componentDisposed || runningTaskId.value !== null || traceRunId.value === null
    || traceRunStatus.value !== 'FAILED' || retryingRun.value) return
  const oldRunId = traceRunId.value
  const selectionRevision = traceSelectionRevision
  retryingRun.value = true
  try {
    await ElMessageBox.confirm(
      '上一次浏览器或发布操作可能已经在外部成功。请先核对目标系统，再决定是否重新执行。新 Run 会重新请求审批。',
      '确认手动 Retry',
      { confirmButtonText: '继续 Retry', cancelButtonText: '取消', type: 'warning' },
    )
    if (componentDisposed || traceRunId.value !== oldRunId || traceSelectionRevision !== selectionRevision) return
    traceSelectionRevision++
    const run = await retryRun(oldRunId)
    if (componentDisposed) return
    cancelApprovalReads()
    stopRunStream(run.taskId, oldRunId)
    traceRunId.value = run.runId
    traceSteps.value = []
    traceRunStatus.value = run.status
    traceResultText.value = run.resultText
    traceErrorMessage.value = run.errorMessage
    traceRetryOfRunId.value = run.retryOfRunId
    traceApprovals.value = []
    decisionReason.value = ''
    runStatusByTaskId.value = { ...runStatusByTaskId.value, [run.taskId]: run.status }
    activeRunTaskIds.value = [...new Set([...activeRunTaskIds.value, run.taskId])]
    rememberActiveRun(run.taskId, run.runId)
    openStream(run.taskId, run.runId)
    ElMessage.success(`已接收新的 Run #${run.runId}，等待后台调度，页面会持续跟踪状态。`)
  } catch (error) {
    if (!componentDisposed && error !== 'cancel' && error !== 'close') {
      ElMessage.error(apiErrorMessage(error, 'Retry 失败；请确认旧 Run 仍为 FAILED，且尚未被重试。'))
    }
  } finally {
    retryingRun.value = false
  }
}

onMounted(async () => {
  await loadTasks()
  await restoreActiveRun()
})
onUnmounted(() => {
  componentDisposed = true
  stopAllRunStreams()
})
</script>

<template>
  <div class="app-shell">
    <aside class="app-sidebar">
      <a class="brand" href="#overview" aria-label="AgentFlow overview">
        <span class="brand-mark" aria-hidden="true">
          <svg viewBox="0 0 40 40" fill="none">
            <path d="M10 28V13l10-6 10 6v14l-10 6-10-5Z" stroke="currentColor" stroke-width="2.2" stroke-linejoin="round" />
            <path d="m10 13 10 6 10-6M20 19v14" stroke="currentColor" stroke-width="2.2" stroke-linejoin="round" />
            <circle cx="20" cy="19" r="3" fill="currentColor" />
          </svg>
        </span>
        <span class="brand-copy"><strong>AgentFlow</strong><small>AGENT WORKSPACE</small></span>
      </a>

      <div class="sidebar-group-label">WORKSPACE</div>
      <nav class="sidebar-nav" aria-label="Workspace navigation">
        <a class="nav-link nav-link-active" href="#overview">
          <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><rect x="3" y="3" width="7" height="7" rx="1.5" /><rect x="14" y="3" width="7" height="7" rx="1.5" /><rect x="3" y="14" width="7" height="7" rx="1.5" /><rect x="14" y="14" width="7" height="7" rx="1.5" /></svg>
          <span>Overview</span>
        </a>
        <a class="nav-link" href="#tasks">
          <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><rect x="4" y="3" width="16" height="18" rx="2" /><path d="M8 9h8M8 13h8M8 17h5" /></svg>
          <span>Tasks</span>
        </a>
        <a class="nav-link" href="#knowledge-base">
          <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M4 5.5A2.5 2.5 0 0 1 6.5 3H20v17H6.5A2.5 2.5 0 0 1 4 17.5v-12ZM4 17.5A2.5 2.5 0 0 1 6.5 15H20M8 8h8M8 11h6" /></svg>
          <span>Knowledge Base</span>
        </a>
        <a v-if="traceRunId !== null" class="nav-link" href="#execution">
          <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M4 18V6m0 6h5l3-5 3 9 2-4h3" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <span>Execution</span>
        </a>
      </nav>

      <div class="sidebar-footer">
        <div class="footer-symbol">AF</div>
        <div><strong>Agent workspace</strong><span>Observe every step.</span></div>
      </div>
    </aside>

    <div class="workspace-column">
      <header class="topbar">
        <div class="breadcrumb"><span>Workspace</span><span class="breadcrumb-divider">/</span><strong>Overview</strong></div>
        <div class="topbar-meta"><span class="workspace-indicator"><i></i> Local workspace</span><span class="topbar-avatar">AF</span></div>
      </header>

      <main id="overview" class="workspace-main">
        <section class="hero-panel" aria-labelledby="hero-title">
          <div class="hero-content">
            <span class="hero-eyebrow"><span></span> AGENT OPERATIONS</span>
            <h1 id="hero-title">Build with clarity.<br /><em>Run with confidence.</em></h1>
            <p>Turn an idea into a task, launch an agent run, and follow the execution from first step to final result.</p>
            <a class="hero-action" href="#create-task">Create a task <span aria-hidden="true">↗</span></a>
          </div>
          <div class="hero-diagram" aria-hidden="true">
            <div class="diagram-track"></div>
            <div class="diagram-step"><span class="diagram-number">01</span><span><strong>Define</strong><small>Capture the objective</small></span><b>✓</b></div>
            <div class="diagram-step"><span class="diagram-number">02</span><span><strong>Execute</strong><small>Follow the workflow</small></span><b>↗</b></div>
            <div class="diagram-step"><span class="diagram-number">03</span><span><strong>Review</strong><small>Inspect every result</small></span><b>✓</b></div>
          </div>
        </section>

        <section class="metrics-grid" aria-label="Task record summary">
          <div class="metric-card metric-total"><div class="metric-label">Total tasks <span class="metric-glyph">▣</span></div><strong>{{ loading ? '—' : taskCounts.total }}</strong><span class="metric-caption">Records in this workspace</span></div>
          <div class="metric-card"><div class="metric-label">Created <span class="metric-glyph">＋</span></div><strong>{{ loading ? '—' : taskCounts.created }}</strong><span class="metric-caption">Ready for a run</span></div>
          <div class="metric-card"><div class="metric-label">Completed <span class="metric-glyph">✓</span></div><strong>{{ loading ? '—' : taskCounts.completed }}</strong><span class="metric-caption">Task status: completed</span></div>
          <div class="metric-card"><div class="metric-label">Failed <span class="metric-glyph">!</span></div><strong>{{ loading ? '—' : taskCounts.failed }}</strong><span class="metric-caption">Task status: failed</span></div>
        </section>

        <section class="action-grid" aria-label="Workspace actions">
          <article id="create-task" class="surface-card action-card">
            <div class="card-heading"><div><span class="section-eyebrow">TASK MANAGEMENT</span><h2>Create a task</h2><p>Give your agent a clear objective to work on.</p></div><span class="card-icon card-icon-blue" aria-hidden="true">＋</span></div>
            <label class="field-label" for="task-title">Task title</label>
            <div class="create-task-form">
              <el-input id="task-title" v-model="title" aria-label="Task Title" placeholder="e.g. Research the latest Spring AI news" @keyup.enter="handleCreateTask" />
              <el-button type="primary" :loading="creating" @click="handleCreateTask">Create task <span aria-hidden="true">↗</span></el-button>
            </div>
            <p class="field-note">Task records are saved in MySQL. Start a run when you are ready.</p>
          </article>

          <article id="knowledge-base" class="surface-card knowledge-card">
            <div class="card-heading"><div><span class="section-eyebrow">REFERENCE MATERIAL</span><h2>Knowledge Base</h2><p>Add context your agent can search.</p></div><span class="card-icon card-icon-violet" aria-hidden="true">◇</span></div>
            <div class="upload-area">
              <span class="upload-symbol" aria-hidden="true">↑</span>
              <div><strong>Bring your own context</strong><span>Upload a document to create a searchable index.</span></div>
              <el-upload accept=".pdf,.docx,.txt,.md,.markdown" :auto-upload="false" :show-file-list="false" :disabled="uploadingKnowledge" :on-change="handleKnowledgeFileChange">
                <el-button class="upload-button" :loading="uploadingKnowledge">Choose file</el-button>
              </el-upload>
            </div>
            <p class="knowledge-hint">PDF, DOCX, TXT or Markdown · up to 10 MB · extracted text up to 2M characters / 1,000 chunks</p>
            <p v-if="knowledgeUploadMessage" class="knowledge-result">{{ knowledgeUploadMessage }}</p>
          </article>
        </section>

        <section id="tasks" class="surface-card tasks-panel">
          <div class="table-heading"><div><span class="section-eyebrow">YOUR WORKSPACE</span><h2>Tasks</h2><p>Manage task records and launch agent runs.</p></div><span class="record-count">{{ taskCounts.total }} records</span></div>
          <div class="table-scroll">
            <el-table v-loading="loading" :data="tasks" stripe class="task-table">
              <el-table-column label="ID" width="100"><template #default="scope"><span class="task-id">#{{ scope.row.id }}</span></template></el-table-column>
              <el-table-column label="Task title" min-width="300" show-overflow-tooltip><template #default="scope"><span class="task-title">{{ scope.row.title }}</span></template></el-table-column>
              <el-table-column label="Task status" width="155"><template #default="scope"><el-tag class="status-tag" :type="statusTagType(scope.row.status)">{{ scope.row.status }}</el-tag></template></el-table-column>
              <el-table-column label="Run in view" width="170"><template #default="scope"><el-tag v-if="runStatusByTaskId[scope.row.id]" class="status-tag" :type="runStatusTagType(runStatusByTaskId[scope.row.id])">{{ runStatusByTaskId[scope.row.id] }}</el-tag><span v-else class="run-unselected">Not selected</span></template></el-table-column>
              <el-table-column label="Action" width="145" align="right"><template #default="scope"><el-button class="run-button" type="primary" plain size="small" :disabled="runningTaskId !== null || retryingRun || isTaskRunActive(scope.row.id)" :loading="runningTaskId === scope.row.id" @click="handleRunTask(scope.row)">Start run <span aria-hidden="true">↗</span></el-button></template></el-table-column>
              <template #empty><div class="table-empty"><strong>No tasks yet</strong><span>Create your first task to get started.</span></div></template>
            </el-table>
          </div>
          <div class="table-footer"><span class="footer-dot"></span> Task status is stored in MySQL. Run in view shows the execution opened in this browser.</div>
        </section>

        <el-card v-if="traceRunId !== null" id="execution" class="trace-panel" shadow="never">
          <template #header>
            <div class="trace-heading"><div><span class="section-eyebrow">EXECUTION DETAIL</span><h2>Run #{{ traceRunId }}</h2></div><el-tag v-if="traceRunStatus" class="status-tag" :type="runStatusTagType(traceRunStatus)">{{ traceRunStatus }}</el-tag></div>
          </template>

      <p v-if="traceRetryOfRunId !== null" class="trace-empty">Retry of Run #{{ traceRetryOfRunId }}</p>
      <p class="trace-empty">Live updates: {{ traceConnectionState }}</p>

      <p v-if="traceSteps.length === 0" class="trace-empty">等待 Consumer 创建执行步骤…</p>
      <ul v-else class="trace-list">
        <li v-for="step in traceSteps" :key="step.id" class="trace-item">
          <span class="trace-marker">{{ stepMarker(step.status) }}</span>
          <strong>{{ step.stepOrder }}. {{ step.stepType }}</strong>
          <el-tag :type="stepStatusTagType(step.status)" size="small">{{ step.status }}</el-tag>
          <div v-if="step.stepType === 'BROWSER'" class="browser-trace">
            <strong>BrowserTool</strong>
            <p>Visited URL: {{ step.inputSummary }}</p>
            <p v-if="step.outputSummary" class="trace-summary">{{ step.outputSummary }}</p>
          </div>
          <div v-else-if="step.stepType === 'BROWSER_ACTION'" class="browser-trace">
            <strong>Approved Browser Action</strong>
            <p>{{ step.inputSummary }}</p>
            <p v-if="step.outputSummary" class="trace-summary">{{ step.outputSummary }}</p>
          </div>
          <p v-else-if="step.outputSummary" class="trace-summary">{{ step.outputSummary }}</p>
          <p v-if="step.errorMessage" class="trace-error">Error: {{ step.errorMessage }}</p>
        </li>
      </ul>

      <section v-if="traceRunStatus === 'WAITING_APPROVAL' && pendingApproval()" class="approval-section">
        <h3>Pending Approval</h3>
        <p><strong>Action:</strong> {{ pendingApproval()!.actionSummary }}</p>
        <template v-if="pendingApproval()!.actionType.startsWith('BROWSER_')">
          <p><strong>Browser action:</strong> {{ approvalField(pendingApproval()!, 'browserAction') }}</p>
          <p><strong>Page URL:</strong> {{ approvalField(pendingApproval()!, 'url') }}</p>
          <p><strong>Target:</strong> {{ browserTarget(pendingApproval()!) }}</p>
          <p v-if="pendingApproval()!.actionType === 'BROWSER_TYPE'"><strong>Text:</strong> {{ approvalField(pendingApproval()!, 'value') }}</p>
        </template>
        <template v-else>
          <p><strong>Target:</strong> {{ approvalField(pendingApproval()!, 'target') }}</p>
          <p><strong>Content:</strong> {{ approvalField(pendingApproval()!, 'content') }}</p>
        </template>
        <el-input v-model="decisionReason" aria-label="Reject reason" placeholder="Reject reason (optional)" />
        <div class="approval-actions">
          <el-button type="primary" :loading="decidingApproval" @click="handleApprove(pendingApproval()!)">Approve</el-button>
          <el-button type="danger" :disabled="decidingApproval" @click="handleReject(pendingApproval()!)">Reject</el-button>
        </div>
      </section>
      <section v-else-if="traceRunStatus === 'WAITING_APPROVAL' && approvedApproval()" class="approval-section">
        <p class="trace-empty">已批准，等待后台恢复。消息投递失败或长时间未恢复时，可重新投递；不会重新批准或创建新的 Run。</p>
        <el-button :loading="decidingApproval" @click="handleApprove(approvedApproval()!)">重新投递恢复消息</el-button>
      </section>

      <section class="result-section">
        <h3>Result</h3>
        <p v-if="traceRunStatus === 'QUEUED' || traceRunStatus === 'RUNNING'" class="trace-empty">
          Agent is working...
        </p>
        <p v-else-if="traceRunStatus === 'WAITING_APPROVAL'" class="trace-empty">Waiting for user approval...</p>
        <p v-else-if="traceRunStatus === 'COMPLETED'" class="result-text">
          {{ traceResultText || 'LLM returned no content.' }}
        </p>
        <p v-else-if="traceRunStatus === 'FAILED'" class="trace-error">
          {{ traceErrorMessage?.startsWith('Execution interrupted or timed out')
            ? 'Execution interrupted or timed out.' : (traceErrorMessage || 'LLM request failed.') }}
        </p>
        <el-button v-if="traceRunStatus === 'FAILED'" type="primary" :disabled="runningTaskId !== null" :loading="retryingRun" @click="handleRetry">
          Retry
        </el-button>
      </section>
        </el-card>
      </main>
    </div>
  </div>
</template>
