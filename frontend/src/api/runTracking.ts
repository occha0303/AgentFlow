export interface SavedRun {
  taskId: number
  runId: number
}

const ACTIVE_RUN_STORAGE_KEY = 'agentflow.activeRun'
type RunStorage = Pick<Storage, 'getItem' | 'setItem' | 'removeItem'>

// The getter itself can throw (e.g. disabled storage), not just getItem/setItem.
export function readStoredRun(storage: () => RunStorage): SavedRun | null {
  try {
    const value = storage().getItem(ACTIVE_RUN_STORAGE_KEY)
    if (value === null) return null
    const saved = readSavedRun(value)
    if (!saved) clearStoredRun(storage)
    return saved
  } catch {
    return null
  }
}

export function saveStoredRun(storage: () => RunStorage, run: SavedRun): boolean {
  try {
    storage().setItem(ACTIVE_RUN_STORAGE_KEY, JSON.stringify(run))
    return true
  } catch {
    // Do not silently restore the previous Run after a failed replacement.
    clearStoredRun(storage)
    return false
  }
}

export function clearStoredRun(storage: () => RunStorage): boolean {
  try {
    storage().removeItem(ACTIVE_RUN_STORAGE_KEY)
    return true
  } catch {
    return false
  }
}

export function readSavedRun(value: string | null): SavedRun | null {
  if (!value) return null
  try {
    const saved: unknown = JSON.parse(value)
    if (typeof saved !== 'object' || saved === null) return null
    const { taskId, runId } = saved as SavedRun
    if (!Number.isSafeInteger(taskId) || taskId <= 0 || !Number.isSafeInteger(runId) || runId <= 0) return null
    return { taskId, runId }
  } catch {
    return null
  }
}

// Schedule after each response: a slow GET must not start overlapping polling requests.
export function startRunPolling(refresh: () => Promise<void>, intervalMs = 5000): () => void {
  let stopped = false
  let timer: ReturnType<typeof setTimeout> | undefined
  async function poll() {
    if (stopped) return
    try {
      await refresh()
    } catch {
      // A transient network failure must not terminate recovery polling.
    } finally {
      if (!stopped) timer = setTimeout(() => void poll(), intervalMs)
    }
  }
  void poll()
  return () => {
    stopped = true
    if (timer !== undefined) clearTimeout(timer)
  }
}
