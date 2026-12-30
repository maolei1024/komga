export const worksApi = '/api/v1/works'

export interface Edition {
  editionId: string
  workId: string
  title: string
  authors: string
  pages: number
  bytes: number
  hash?: string
  bookId?: string
  completedAt?: Date | string | null
  sources?: string
  status: string
  preference?: string
}

export interface Job {
  id: string
  kind: string
  state: string
  done: number
  total: number
  failed: number
  errors?: {bookId: string, title: string, error: string}[]
}

export interface Skip {
  galleryId: number
  title?: string
  reason: string
  detail?: string
  revoked?: number
  target?: string
}

export interface Relation {
  first: string
  second: string
  leftBook?: string
  rightBook?: string
  leftTitle: string
  rightTitle: string
  leftPages: number
  rightPages: number
  matched: number
  evidence: string
  decision: string
}

export const skipLabel = (reason: string): string => ({
  HISTORY: '来源历史', QUEUED: '任务已存在', CONTENT: '正文重复', METADATA: '下载前相似',
  KNOWN: '已处理', CANCELLED: '已取消', FILTER: '条件不符', LIMIT: '达到上限未下载', GOAL: '达标未下载',
} as Record<string, string>)[reason] || reason

export function cleanupItems(selected: Edition[]) {
  return selected.map(({bookId, editionId, hash}) => {
    if (!bookId || !hash || !editionId) throw new Error('缺少文件身份')
    return {bookId, editionId, hash}
  })
}

export function formatSize(bytes: number) {
  const scale = bytes >= 1024 ** 3 ? 3 : bytes >= 1024 ** 2 ? 2 : 1
  return (bytes / 1024 ** scale).toFixed(1) + ' ' + ['B', 'KiB', 'MiB', 'GiB'][scale]
}

export function differences(row: Relation, left: boolean) {
  const evidence = JSON.parse(row.evidence)
  const pages = evidence.incoming === (left ? row.first : row.second) ? evidence.leftOnly : evidence.rightOnly
  return pages?.length ? '差异页 ' + pages.join('、') : ''
}
