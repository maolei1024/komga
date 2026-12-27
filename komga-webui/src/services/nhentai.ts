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
  allPages: boolean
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
  if (batch.state === 'PREPARING') return '正在统计新作'
  if (batch.state === 'PREVIEW_FAILED') return '统计失败'
  if (batch.state === 'READY') return batch.total ? '待确认下载' : '没有新作'
  const parts: string[] = []
  if (batch.state === 'CANCELLED') {
    parts.push('已取消')
    if (batch.done) parts.push(`已入库 ${batch.done.toLocaleString()} 本`)
  } else {
    if (batch.total) parts.push(`已入库 ${batch.done.toLocaleString()} / ${batch.total.toLocaleString()} 本`)
    if (batch.skipped) parts.push(`已跳过 ${batch.skipped.toLocaleString()} 本`)
  }
  if (batch.failed) parts.push(`失败 ${batch.failed.toLocaleString()} 本`)
  return parts.join(' · ')
}
