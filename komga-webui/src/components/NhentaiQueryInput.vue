<template>
  <div class="term-field" :class="{excluding: exclude, 'is-open': open, 'theme--dark': $vuetify.theme.dark}">
    <div class="entry" @click.self="focus">
      <label :for="uid">{{ label }}</label>
      <div class="terms" @click.self="focus">
        <button v-for="(part, index) in chips" :key="index" type="button" class="term" :title="part.token"
                :aria-label="'移除 ' + labels.label(part)" @click="remove(index)">
          <span v-if="part.type && !exclude" class="kind">{{ fields[part.type] }}</span>
          <span>{{ labels.label(part) }}</span>
          <v-icon size="15" color="primary">mdi-close-circle</v-icon>
        </button>
        <input ref="editor" :id="uid" :value="draft" :placeholder="hint" :maxlength="500" type="text" autocomplete="off" spellcheck="false"
               role="combobox" aria-autocomplete="list" :aria-label="label" :aria-expanded="String(showList)" :aria-controls="uid + '-list'"
               :aria-activedescendant="showList && active >= 0 ? uid + '-' + active : null"
               @focus="show" @click="show" @blur="blur" @input="input" @keydown="keydown"
               @compositionstart="compositionStart" @compositionend="compositionEnd"/>
      </div>
      <button v-if="value" class="tool" type="button" aria-label="清空" @click="clear"><v-icon small>mdi-close</v-icon></button>
      <button class="tool" type="button" :aria-label="modeLabel" :title="modeLabel" :aria-pressed="String(rawMode)" @click="toggleMode">
        <v-icon small :color="rawMode ? 'primary' : undefined">{{ rawMode ? 'mdi-tag-multiple-outline' : 'mdi-code-tags' }}</v-icon>
      </button>
    </div>
    <div v-if="error" class="text-caption error--text mt-1" role="alert">{{ error }}</div>
    <div v-if="showList" class="suggestions elevation-5" @mousedown.prevent>
      <div v-if="waiting" class="note" role="status">正在查找本地词典…</div>
      <div v-else-if="failed" class="note" role="status">联想暂时不可用，可保留原文</div>
      <div v-else-if="ambiguous" class="note" role="status">同名候选，请选择原词或保留原文</div>
      <div :id="uid + '-list'" ref="list" role="listbox" aria-label="补全候选">
        <button v-for="(item, i) in options" :key="i" :id="uid + '-' + i" type="button" role="option" tabindex="-1"
                :aria-selected="String(active === i)" class="option" @click="select(item)" @mousemove="active = i">
          <span class="kind">{{ item.type ? fields[item.type] : '原文' }}</span>
          <span class="words">
            <span>{{ item.label }}</span>
            <span v-if="item.raw !== item.label" class="original">{{ item.raw }}</span>
          </span>
          <span v-if="item.custom" class="source">自定义</span>
          <span v-else-if="item.bookCount" class="source">库内 {{ item.bookCount.toLocaleString() }} 本</span>
          <v-icon small>{{ active === i ? 'mdi-keyboard-return' : item.prefix ? 'mdi-chevron-right' : 'mdi-plus' }}</v-icon>
        </button>
      </div>
    </div>
  </div>
</template>

<script lang="ts">
import Vue, {PropType} from 'vue'
import {intakeApi, IntakeTag} from '@/services/nhentai'
import {append, completion, fields, isExact, join, normalized, parts, QueryPart, Suggestion, TagLabels, termKey, toggleChinese} from '@/services/nhentai-query'

interface Option extends IntakeTag {
  prefix?: boolean
  custom?: boolean
  bookCount?: number
}

let serial = 0

export default Vue.extend({
  name: 'NhentaiQueryInput',
  props: {
    value: {type: String, default: ''},
    labels: {type: Object as PropType<TagLabels>, required: true},
    label: {type: String, required: true},
    exclude: Boolean,
  },
  data: () => ({
    uid: 'nh-query-' + ++serial, fields, draft: '', chips: [] as QueryPart[], rawMode: false,
    active: -1, open: false, composing: false, waiting: false, failed: false, error: '',
    hits: [] as Suggestion[], timer: 0, request: null as AbortController | null, resolved: null as string | null,
  }),
  computed: {
    fragment(): ReturnType<typeof completion> { return completion(this.draft, this.exclude) },
    text(): string {
      if (this.rawMode) return this.draft
      return [join(this.chips, this.exclude), this.draft].filter(Boolean).join(this.exclude ? ', ' : ' ')
    },
    modeLabel(): string { return this.rawMode ? '返回中文补全' : '查看或编辑原文' },
    hint(): string {
      if (this.rawMode) return '原文模式'
      if (this.chips.length) return '继续添加'
      return this.exclude ? '输入中文或英文' : '中文标签、关键词、作品 ID 或链接'
    },
    exact(): Suggestion[] { return this.hits.filter(t => isExact(t, this.fragment.word)) },
    ambiguous(): boolean { return !!this.fragment.word && this.exact.length > 1 },
    options(): Option[] {
      const {word, type, native, last} = this.fragment
      if (native || this.rawMode) return []
      const q = normalized(word)
      const opts: Option[] = []
      if (!type) {
        Object.keys(fields).filter(key => key.startsWith(q) || fields[key].startsWith(q)).forEach(key => {
          opts.push({type: key, raw: key + ':', label: fields[key] + '：', prefix: true})
        })
      }
      const selected = new Set(this.chips.map(termKey))
      const results = this.hits.filter(t => !selected.has(termKey(t)) && !(this.exclude && /[,，]/.test(t.raw)))
      opts.push(...results.filter((t, i) => i < 10 || isExact(t, word)))
      if (last && word) opts.push({type: '', raw: last, label: this.exclude ? '保留原标签' : '保留关键词'})
      return opts
    },
    showList(): boolean {
      return this.open && !this.rawMode && !this.composing && (this.waiting || this.failed || this.options.length > 0)
    },
  },
  watch: {
    value: {
      immediate: true,
      handler(value: string) {
        if (value !== this.text) this.restore(value || '')
      },
    },
  },
  beforeDestroy() { this.cancel() },
  methods: {
    focus() { (this.$refs.editor as HTMLInputElement).focus() },
    restore(value: string) {
      this.close()
      this.error = ''
      const items = this.rawMode ? [] : parts(value, this.exclude)
      this.draft = this.rawMode || !items.some(t => !!t.type) ? value : ''
      this.chips = this.draft ? [] : items
      this.labels.load(this.$http, this.chips)
    },
    publish() {
      this.error = this.text.length > 500 ? '条件长度不能超过 500 个字符' : ''
      this.$emit('input', this.text)
    },
    setChinese(on: boolean) {
      // Keep unfinished input editable and eligible for completion on submit.
      if (this.rawMode || parts(this.draft).some(t => t.type === 'language')) {
        this.restore(toggleChinese(this.text, on))
      } else {
        this.chips = parts(toggleChinese(join(this.chips), on))
        this.labels.load(this.$http, this.chips)
      }
      this.publish()
    },
    toggleMode() {
      const text = this.text
      this.rawMode = !this.rawMode
      this.restore(text)
      this.focus()
    },
    clear() {
      this.chips = []
      this.draft = ''
      this.publish()
      this.focus()
      this.schedule()
    },
    remove(i: number) {
      this.chips.splice(i, 1)
      this.publish()
      this.focus()
      this.schedule()
    },
    input(event: Event) {
      if (this.composing || (event as InputEvent).isComposing) return
      this.draft = (event.target as HTMLInputElement).value
      this.publish()
      this.schedule()
    },
    compositionStart() {
      this.composing = true
      this.cancel()
    },
    compositionEnd(event: CompositionEvent) {
      this.composing = false
      this.input(event)
    },
    cancel() {
      window.clearTimeout(this.timer)
      this.request?.abort()
      this.request = null
      this.waiting = false
    },
    close() {
      this.cancel()
      this.open = false
      this.active = -1
    },
    blur() { this.close() },
    show() { if (!this.open) this.schedule() },
    schedule() {
      this.cancel()
      this.hits = []
      this.resolved = null
      this.failed = false
      this.active = -1
      this.open = !this.rawMode
      const {native, type, word} = this.fragment
      if (native || !this.open || (!type && !word)) return
      this.waiting = true
      this.timer = window.setTimeout(() => this.lookup(), 140)
    },
    async lookup(): Promise<boolean> {
      this.cancel()
      const request = new AbortController()
      this.request = request
      this.waiting = true
      this.failed = false
      const {type, word} = this.fragment
      try {
        const {data} = await this.$http.get<Suggestion[]>(intakeApi + '/suggestions', {params: {type, query: word}, signal: request.signal})
        if (request.signal.aborted) return false
        this.hits = data
        this.resolved = this.draft
        const first = this.options[0]
        if (word && !this.ambiguous && first?.type) {
          const index = this.options.findIndex(t => !!t.type && !t.prefix && isExact(t, word))
          this.active = Math.max(0, index)
        }
        return true
      } catch {
        if (!request.signal.aborted) this.failed = true
        return false
      } finally {
        if (!request.signal.aborted) {
          this.request = null
          this.waiting = false
        }
      }
    },
    select(item: Option, stay = true) {
      const {head, last} = this.fragment
      const extra = parts(head, this.exclude)
      if (item.prefix) {
        this.draft = [head, item.label].filter(Boolean).join(' ')
      } else {
        const previous = [...this.chips, ...extra]
        const next = item.type ? append(previous, item, this.exclude) : [...previous, {type: '', raw: last, token: last}]
        if (join(next, this.exclude).length > 500) {
          this.error = '条件长度不能超过 500 个字符'
          return
        }
        if (item.type) this.labels.remember(item)
        this.labels.load(this.$http, extra)
        this.chips = next
        this.draft = ''
      }
      this.publish()
      if (stay) this.focus()
      if (stay && item.prefix) this.schedule()
      else this.close()
    },
    // The form may be submitted before debounce expires. Only an unambiguous,
    // complete localized term may be converted without an explicit selection.
    async commit(): Promise<boolean> {
      if (this.composing || this.text.length > 500) return false
      const {word, scope, head, last, native} = this.fragment
      if (this.rawMode || native || !this.draft.trim()) return true
      if (scope && !word) {
        this.error = '请补全筛选条件'
        this.focus()
        return false
      }
      const localized = /[\u3400-\u9fff]/.test(word) || (scope && (last.includes('：') || last.startsWith(fields[scope] + ':')))
      if (!localized || (head && !scope && !this.exclude)) return true
      if (this.resolved !== this.draft && !await this.lookup()) {
        if (this.failed) this.error = '词典不可用，请选择保留原文或切换原文模式'
        return false
      }
      if (this.ambiguous || (scope && !this.exact.length)) {
        this.open = true
        this.active = -1
        this.focus()
        if (!this.ambiguous) this.error = '请选择候选词，或保留原文'
        return false
      }
      if (this.exact.length) this.select(this.exact[0], false)
      return !this.error
    },
    async keydown(event: KeyboardEvent) {
      if (this.composing || event.isComposing || event.keyCode === 229 || this.rawMode) return
      const key = event.key
      if (key === 'Escape') {
        event.preventDefault()
        this.close()
      } else if (key === 'Backspace' && !this.draft && this.chips.length) {
        event.preventDefault()
        this.remove(this.chips.length - 1)
      } else if (key === 'ArrowUp' || key === 'ArrowDown') {
        event.preventDefault()
        if (!this.open) this.schedule()
        if (this.waiting && !await this.lookup()) return
        const n = this.options.length
        if (!n) return
        const step = key === 'ArrowDown' ? 1 : -1
        this.active = this.active < 0 ? (step === 1 ? 0 : n - 1) : (this.active + n + step) % n
        this.$nextTick(() => document.getElementById(this.uid + '-' + this.active)?.scrollIntoView?.({block: 'nearest'}))
      } else if (this.showList && (key === 'Enter' || (key === 'Tab' && !event.shiftKey))) {
        if (this.waiting && this.fragment.word) {
          event.preventDefault()
          if (!await this.lookup()) return
        }
        if (this.active >= 0) {
          event.preventDefault()
          this.select(this.options[this.active])
        } else if (key === 'Enter' && this.ambiguous) event.preventDefault()
      }
    },
  },
})
</script>

<style scoped>
.term-field { position: relative; min-width: 0; color: rgba(0,0,0,.87); --paper: white; --line: rgba(0,0,0,.4); --label: #60636a; --hint: #666b73; --blue: var(--v-primary-base, #1264cb); --tint: #eaf3ff; }
.term-field.theme--dark { color: #eee; --paper: #1e1e1e; --line: rgba(255,255,255,.5); --label: #ccc; --hint: #bfbfbf; --blue: #90caf9; --tint: #223b59; }
.entry { position: relative; display: flex; align-items: center; border: 1px solid var(--line); border-radius: 4px; min-height: 40px; padding: 3px 4px 3px 10px; cursor: text; }
.entry:focus-within { border-color: var(--blue); box-shadow: inset 0 0 0 1px var(--blue); }
.entry label { position: absolute; top: -9px; left: 8px; padding: 0 4px; color: var(--label); font-size: 12px; line-height: 16px; background: var(--paper); }
.entry:focus-within label { color: var(--blue); }
.terms { display: flex; flex-wrap: wrap; flex: 1; align-items: center; min-width: 0; gap: 5px; padding: 3px 0; }
.terms input { flex: 1 1 106px; min-width: 0; line-height: 24px; font-size: 16px; color: inherit; outline: none; }
.terms input::placeholder { color: var(--hint); font-size: 14px; }
.tool { display: grid; place-items: center; width: 30px; height: 30px; flex: none; border-radius: 50%; }
.term { display: inline-flex; gap: 6px; align-items: center; max-width: 100%; overflow-wrap: anywhere; padding: 3px 7px 3px 10px; background: var(--tint); color: var(--blue); font-size: 14px; line-height: 20px; border-radius: 14px; }
.term .kind { font-size: 11px; flex: none; }
.term-field button:focus-visible { outline: 2px solid var(--blue); }
.suggestions { position: absolute; left: 0; top: calc(100% + 5px); z-index: 7; width: 100%; background: var(--paper); border-radius: 6px; padding: 4px 0; overflow-y: auto; max-height: min(390px, 52vh); }
.excluding .suggestions { left: auto; right: 0; width: max(100%, 320px); max-width: calc(100vw - 60px); }
.option { display: flex; align-items: center; width: 100%; gap: 10px; min-height: 42px; padding: 6px 12px; text-align: left; }
.option .kind { background: rgba(128,128,128,.12); padding: 2px 6px; border-radius: 4px; font-size: 12px; color: var(--label); flex: none; }
.tool:hover, .option[aria-selected="true"], .option:hover { background: var(--tint); }
.option[aria-selected="true"] .kind { background: var(--blue); color: var(--paper); }
.words { flex: 1; min-width: 0; display: flex; align-items: baseline; gap: 0 10px; flex-wrap: wrap; overflow-wrap: anywhere; font-size: 15px; }
.original { font-size: 13px; color: var(--hint); }
.source, .note { font-size: 12px; color: var(--hint); }
.note { padding: 7px 12px; }
@media (max-width: 600px) {
  .option { min-height: 46px; gap: 7px; padding: 7px 9px; }
  .tool { width: 34px; }
  .terms input { flex-basis: 76px; }
  .term { min-height: 32px; border-radius: 16px; }
  .excluding .suggestions { width: 100%; max-width: none; }
}
</style>
