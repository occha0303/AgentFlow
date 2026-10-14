import { apiClient } from './task'
import { KNOWLEDGE_UPLOAD_TIMEOUT_MS } from './client'
import type { KnowledgeUploadResult } from '../types/knowledge'

export async function uploadKnowledgeFile(file: File): Promise<KnowledgeUploadResult> {
  const formData = new FormData()
  formData.append('file', file)

  // Parsing and embedding are synchronous and may take longer than a status GET.
  const response = await apiClient.post<KnowledgeUploadResult>('/api/knowledge/files', formData, {
    timeout: KNOWLEDGE_UPLOAD_TIMEOUT_MS,
  })
  return response.data
}
