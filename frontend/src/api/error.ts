import axios from 'axios'

export function isMissingResource(error: unknown): boolean {
  return axios.isAxiosError(error) && error.response?.status === 404
}

export function apiErrorMessage(error: unknown, fallback: string): string {
  if (!axios.isAxiosError(error)) return fallback
  const timedOut = error.code === 'ETIMEDOUT' || error.code === 'ECONNABORTED'
  const method = error.config?.method?.toUpperCase()
  const mutation = method !== undefined && !['GET', 'HEAD', 'OPTIONS'].includes(method)
  if (!error.response && (timedOut || error.code === 'ERR_NETWORK')) {
    if (mutation) {
      return '请求超时或网络中断，无法确认服务器是否已完成操作。请先核对执行记录，不要立即重复提交。'
    }
    if (timedOut) return '读取请求超时，请检查后端与网络连接后重试。'
  }
  const data: unknown = error.response?.data
  if (typeof data !== 'object' || data === null) return fallback
  const problem = data as { detail?: unknown; message?: unknown }
  const message = problem.detail ?? problem.message
  return typeof message === 'string' && message.trim() ? message.slice(0, 500) : fallback
}
