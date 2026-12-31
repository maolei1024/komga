import Vue from 'vue'
import {AxiosInstance} from 'axios'
import {intakeApi, IntakeTag} from './nhentai'

export const fields: Record<string, string> = {
  tag: '标签', artist: '作者', parody: '原作', character: '角色', group: '社团', language: '语言', category: '分类',
}

export type TermEditor = Vue & {commit(): Promise<boolean>}
export type SearchEditor = TermEditor & {setChinese(on: boolean): void}

export interface Term {
  type: string
  raw: string
}

export interface Suggestion extends IntakeTag {
  bookCount: number
  custom: boolean
}

export interface QueryPart extends Term {
  token: string
}

export const normalized = (s: string) => s.normalize('NFKC').trim().toLowerCase()
export const termKey = (t: Term) => t.type + ':' + normalized(t.raw)
export const token = (t: Term) => t.type + ':"' + t.raw.replace(/["\\]/g, ' ').trim() + '"'
export const isExact = (t: IntakeTag, word: string) => [normalized(t.raw), normalized(t.label)].includes(normalized(word))
const plain = (s: string) => ({type: '', raw: s, token: s})
const types = Object.keys(fields)

function queryWords(query: string): string[] {
  const words: string[] = []
  let quoted = false
  let start = 0
  for (let i = 0; i < query.length; i++) {
    if (query[i] === '\\') i++
    else if (query[i] === '"') quoted = !quoted
    else if (!quoted && /\s/.test(query[i])) {
      if (i > start) words.push(query.slice(start, i))
      start = i + 1
    }
  }
  if (start < query.length) words.push(query.slice(start))
  return words
}

// Preserve native expressions, quoted phrases, operators and unknown fields verbatim.
export function parts(query: string, exclude = false): QueryPart[] {
  if (exclude) return query.split(/[,，]/).map(s => s.trim()).filter(Boolean).map(raw => ({type: 'tag', raw, token: raw}))
  return queryWords(query).map(s => {
    const m = s.match(/^([a-z]+):(?:"([^"\\]+)"|([^\s"\\()]+))$/i)
    if (!m || !types.includes(m[1].toLowerCase())) return plain(s)
    return {type: m[1].toLowerCase(), raw: m[2] || m[3], token: s}
  })
}

export const join = (items: QueryPart[], exclude = false) => items.map(p => p.token).join(exclude ? ', ' : ' ')
const primaryLanguage = (p: Term) => p.type === 'language' && !['translated', 'rewrite', 'textless'].includes(normalized(p.raw))
const chinese = (p: Term) => termKey(p) === 'language:chinese'
export const hasChinese = (query: string) => parts(query).some(chinese)
export const direct = (text: string) => /^(?:\d+|https?:\/\/\S+|(?:www\.)?nhentai\.net\/g\/\S+)$/i.test(text.trim())

export function append(items: QueryPart[], term: Term, exclude = false): QueryPart[] {
  if (items.some(item => termKey(item) === termKey(term))) return items
  const keep = primaryLanguage(term) ? items.filter(p => !primaryLanguage(p)) : items
  return [...keep, {...term, token: exclude ? term.raw : token(term)}]
}

export function toggleChinese(query: string, checked: boolean): string {
  if (direct(query)) return query
  const items = parts(query)
  return join(checked ? append(items, {type: 'language', raw: 'chinese'}) : items.filter(p => !chinese(p)))
}

// ID and URL lookups bypass the source query parser. The local language
// filter still applies when the user checked it before pasting an ID.
export function effectiveQuery(value: string, chineseOnly: boolean): string {
  const query = value?.trim() || ''
  if (!query) return chineseOnly ? 'language:chinese' : ''
  if (chineseOnly && hasChinese(query)) {
    const rest = toggleChinese(query, false)
    if (direct(rest)) return rest
  }
  return query
}

export function syncChinese(before: string, after: string, checked: boolean): boolean {
  const terms = parts(after)
  if (terms.some(primaryLanguage)) return terms.some(chinese)
  return checked && !hasChinese(before)
}

// Complete only the final fragment. Never send a complete URL, ID or native operator for suggestions.
export function completion(draft: string, exclude: boolean) {
  const words = exclude ? draft.split(/[,，]/) : queryWords(draft)
  const last = words.pop()?.trim() || ''
  const head = words.join(exclude ? ', ' : ' ')
  const match = last.match(/^([^:：]+)[:：](.*)$/)
  const scope = match && types.find(k => k === normalized(match[1]) || fields[k] === match[1])
  const word = scope ? match![2].replace(/^"/, '').replace(/"$/, '') : last
  const native = (!exclude && (direct(draft) || /^[-+"(]/.test(last))) || (!!match && !scope)
  return {head, last, word, type: exclude ? 'tag' : scope || '', scope, native}
}

// One label cache per page, including saved plans, restored searches and completed tasks.
export class TagLabels {
  names: Record<string, string> = Vue.observable({})
  private pending = new Set<string>()

  remember(t: IntakeTag) {
    Vue.set(this.names, termKey(t), t.label)
  }

  label(t: Term): string { return this.names[termKey(t)] || t.raw }

  describe(query: string, exclude = false): string {
    return parts(query, exclude).map(t => t.type && !exclude ? fields[t.type] + ' · ' + this.label(t) : this.label(t)).join(exclude ? '、' : '　')
  }

  async load(http: AxiosInstance, terms: Term[]) {
    const todo = terms.filter(t => {
      const key = termKey(t)
      if (!t.type || this.names[key] || this.pending.has(key)) return false
      this.pending.add(key)
      return true
    })
    for (let i = 0; i < todo.length; i += 200) {
      const group = todo.slice(i, i + 200).map(({type, raw}) => ({type, raw}))
      try {
        const {data} = await http.post<IntakeTag[]>(intakeApi + '/labels', group)
        data.forEach(item => this.remember(item))
      } catch {
        // Original terms remain usable even when the dictionary is unavailable.
      } finally {
        group.forEach(t => this.pending.delete(termKey(t)))
      }
    }
  }
}
