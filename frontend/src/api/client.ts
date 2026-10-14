import axios from 'axios'

export const API_TIMEOUT_MS = 15_000
export const KNOWLEDGE_UPLOAD_TIMEOUT_MS = 300_000

export function createApiClient(baseURL: string) {
  return axios.create({
    baseURL,
    timeout: API_TIMEOUT_MS,
    transitional: { clarifyTimeoutError: true },
  })
}
