import urls from '@/functions/urls'

export const intakeApi = '/api/v1/nhentai'

export interface IntakeTag {
  type: string
  raw: string
  label: string
}

export interface Gallery {
  id: number
  title: string
  subtitle: string
  pages: number
  favorites: number
  tags: IntakeTag[]
  tagCount: number | null
  scanlator: string
  uploadedAt: number
}

export interface GalleryPage {
  results: Gallery[]
  page: number
  totalPages: number | null
  scanned: number
  skipped: number
  scanning: boolean
}

export interface IntakeSettings {
  libraryId: string
  intervalSeconds: number
  apiKeyConfigured: boolean
  credentialsInvalid: boolean
  nextDownloadAt: number
}

export interface IntakeBatch {
  id: string
  libraryId: string
  query: string
  state: 'PREPARING' | 'PREVIEW_FAILED' | 'READY' | 'RUNNING' | 'COMPLETED' | 'CANCELLED'
  page: number
  totalPages: number
  done: number
  total: number
  pages: number
  skipped: number
  failed: number
  error?: string
  retryAt: number
  createdAt: number
}

export interface IntakeBook {
  id: number
  title: string
  bookId?: string
  error?: string
  aiStatus?: string
  aiError?: string
}

export function coverUrl(id: number, large = false): string {
  return `${urls.originNoSlash}${intakeApi}/galleries/${id}/cover?large=${large}`
}

export function artistQuery(raw: string): string {
  return `artist:"${raw.replace(/["\\]/g, ' ').trim()}"`
}

export function batchProgress(batch: IntakeBatch): string {
  if (batch.state === 'PREPARING') return batch.page ? `正在统计第 ${batch.page} / ${batch.totalPages} 页` : '正在统计新作'
  if (batch.state === 'PREVIEW_FAILED') return '统计失败'
  if (batch.state === 'READY') return `待确认 · ${batch.total} 本 · 共 ${batch.pages.toLocaleString()} 页`
  const prefix = batch.state === 'CANCELLED' ? '已取消 · ' : ''
  return `${prefix}已入库 ${batch.done} / ${batch.total}` + (batch.failed ? ` · 失败 ${batch.failed}` : '')
}
