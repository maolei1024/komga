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
  limitedUntil: number
}

export interface IntakeFilters {
  minPages: number
  maxPages: number
  minFavorites: number
  chineseOnly: boolean
  excludeTags: string
}

export const emptyFilters = (): IntakeFilters => ({minPages: 0, maxPages: 0, minFavorites: 0, chineseOnly: false, excludeTags: ''})
export const hasFilters = (filters: IntakeFilters) => Object.values(filters).some(Boolean)
export const validFilters = (filters: IntakeFilters) => [filters.minPages, filters.maxPages, filters.minFavorites].every(x => Number.isInteger(x) && x >= 0)
  && (!filters.maxPages || filters.minPages <= filters.maxPages) && Math.max(filters.minPages, filters.maxPages) <= 10000

export interface IntakePlan {
  id?: string
  name: string
  query: string
  sort: string
  goal: number
  maxDownloads: number
  filters: IntakeFilters
  lastRun?: number
  lastAdded?: number
}

export const newPlan = (): IntakePlan => ({name: '', query: '', sort: 'date', goal: 25, maxDownloads: 0, filters: emptyFilters()})

export interface IntakeOverview {
  total: number
  unread: number
  today: number
  cleanBytes: number
}

export interface IntakeBatch {
  sort: string
  goal: number
  maxDownloads: number
  downloads: number
  paused: boolean
  phase?: string
  endReason?: string
  added: number
  bytes: number
  addedBytes: number
  skipCounts: Record<string, number>
  currentId?: number
  planId?: string
  verified: boolean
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
  outcome?: string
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
  if (batch.goal) {
    const status = batch.paused ? '已暂停' : batch.state === 'CANCELLED' ? '已取消' : batch.state === 'PREVIEW_FAILED' ? '搜索失败' :
      batch.state === 'COMPLETED' ? ({GOAL: '已达标', EXHAUSTED: '候选已用完', LIMIT: '达到下载次数上限', RETRY: '重试完成'} as Record<string, string>)[batch.endReason || ''] : ''
    return [status, `新增可推荐 ${batch.added.toLocaleString()} / ${batch.goal.toLocaleString()} 本`].filter(Boolean).join(' · ')
  }
  if (batch.paused) return '已暂停'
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
  if (batch.verified) parts.push(`新增可推荐 ${batch.added.toLocaleString()} 本`)
  if (batch.failed) parts.push(`失败 ${batch.failed.toLocaleString()} 本`)
  return parts.join(' · ')
}
