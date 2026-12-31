import Vue from 'vue'
import {shallowMount} from '@vue/test-utils'
import Input from '@/components/NhentaiQueryInput.vue'
import {intakeApi} from '@/services/nhentai'
import {append, completion, effectiveQuery, join, parts, syncChinese, TagLabels, toggleChinese} from '@/services/nhentai-query'

Vue.config.ignoredElements = [/^v-/]
const tag = (raw: string, label: string, type = 'tag') => ({type, raw, label, custom: false, bookCount: 0})
const glasses = tag('glasses', '眼镜')
const color = tag('full color', '全彩')
const chinese = tag('chinese', '中文', 'language')
const sample = [chinese, glasses, color, tag('sunglasses', '太阳镜'), tag('manga', '漫画'), tag('comic', '漫画')]
const get = jest.fn(async (_url, {params: {query, type}}) => ({data: sample.filter(t => (!type || t.type === type) && (t.raw.includes(query) || t.label.includes(query)))}))
const post = jest.fn(async (_url, body) => ({data: body.map((t: any) => sample.find(s => s.raw === t.raw) || {...t, label: t.raw})}))

function mount(value = '', exclude = false) {
  const wrapper = shallowMount(Input, {
    attachTo: document.body,
    propsData: {value, exclude, labels: new TagLabels(), label: '搜索条件'},
    mocks: {$http: {get, post}, $vuetify: {theme: {dark: false}}},
  })
  const vm = wrapper.vm as any
  const input = wrapper.find('input')
  const type = async (text: string) => {
    await input.setValue(text)
    await vm.lookup()
    await Vue.nextTick()
  }
  const key = async (key: string) => { await input.trigger('keydown', {key}); await Vue.nextTick() }
  return {wrapper, input, vm, type, key}
}

describe('Chinese tag completion', () => {
  beforeEach(() => jest.clearAllMocks())

  it('keeps the existing native grammar, quoted terms, direct IDs and URLs', () => {
    const native = 'pages:>20 "two words" -tag:"not this" artist:"a b" title tag:glasses'
    expect(join(parts(native))).toBe(native)
    expect(parts(native).filter(t => t.type).map(t => t.raw)).toEqual(['a b', 'glasses'])
    expect(join(append(parts(native), glasses))).toBe(native)
    expect(completion('language:"chinese" 标签：眼', false)).toMatchObject({head: 'language:"chinese"', type: 'tag', word: '眼'})
    expect(completion('tag:"full col', false)).toMatchObject({type: 'tag', word: 'full col'})
    for (const q of ['1256', 'https://nhentai.net/g/123/', 'pages:>20', '-tag:"full color"', '"quoted title"']) {
      expect(completion(q, false).native).toBe(true)
    }
  })

  it('supports group prefixes, keyboard completion and continuous tag entry', async () => {
    const {wrapper, input, vm, type, key} = mount()
    try {
      await input.trigger('focus')
      expect(wrapper.text()).toContain('语言：')
      await type('lang')
      await key('Tab')
      expect(vm.draft).toBe('语言：')
      await type('语言：中')
      await key('Enter')
      expect(vm.text).toBe('language:"chinese"')
      await type('标签：眼')
      await key('Tab')
      expect(vm.text).toBe('language:"chinese" tag:"glasses"')
      await type('tag:ful')
      await key('Enter')
      expect(vm.text).toBe('language:"chinese" tag:"glasses" tag:"full color"')
      await key('Backspace')
      expect(vm.text).toBe('language:"chinese" tag:"glasses"')
      await key('Escape')
      expect(input.attributes('aria-expanded')).toBe('false')
      expect(get.mock.calls.every(c => c[0] === intakeApi + '/suggestions')).toBe(true)
    } finally { wrapper.destroy() }
  })

  it('converts only a unique exact Chinese match on submit, before debounce expires', async () => {
    const {wrapper, input, vm} = mount()
    try {
      await input.setValue('全彩')
      expect(await vm.commit()).toBe(true)
      expect(vm.text).toBe('tag:"full color"')
      await input.setValue('标签：glasses')
      expect(await vm.commit()).toBe(true)
      expect(vm.text).toBe('tag:"full color" tag:"glasses"')
      vm.remove(1)
      await input.setValue('这是一个书名')
      expect(await vm.commit()).toBe(true)
      expect(vm.text).toBe('tag:"full color" 这是一个书名')
    } finally { wrapper.destroy() }
  })

  it('requires a choice for homonyms and permits an explicit original keyword', async () => {
    const {wrapper, vm, type, key} = mount()
    try {
      await type('漫画')
      expect(vm.active).toBe(-1)
      expect(await vm.commit()).toBe(false)
      expect(wrapper.text()).toContain('同名候选')
      await key('ArrowDown')
      await key('ArrowDown')
      await key('Enter')
      expect(vm.text).toBe('tag:"comic"')
      await type('全彩')
      await wrapper.findAll('.option').at(1).trigger('click')
      expect(vm.text).toBe('tag:"comic" 全彩')
      expect(await vm.commit()).toBe(true)
      expect(vm.text).toBe('tag:"comic" 全彩')
    } finally { wrapper.destroy() }
  })

  it('does not complete during IME composition or let a stale request win', async () => {
    const {wrapper, input, vm, key} = mount()
    try {
      await input.trigger('compositionstart')
      await input.setValue('yan')
      await key('Enter')
      expect(get).not.toHaveBeenCalled()
      expect(vm.text).toBe('')
      ;(input.element as HTMLInputElement).value = '眼镜'
      await input.trigger('compositionend')
      expect(vm.text).toBe('眼镜')
      let finish!: (data: any) => void
      get.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
      const first = vm.lookup()
      await input.setValue('全彩')
      await vm.lookup()
      finish({data: [glasses]})
      await first
      expect(get.mock.calls[0][1].signal.aborted).toBe(true)
      expect(vm.hits).toEqual([color])
    } finally { wrapper.destroy() }
  })

  it('preserves the rest of the query and resolves labels after restoring a plan', async () => {
    const {wrapper, vm, type, key} = mount('language:"chinese" tag:"full color"')
    try {
      await Vue.nextTick()
      expect(wrapper.text()).toContain('全彩')
      vm.toggleMode()
      expect(vm.draft).toBe('language:"chinese" tag:"full color"')
      vm.toggleMode()
      await type('pages:>20 tag:gla')
      await key('Enter')
      expect(vm.text).toBe('language:"chinese" tag:"full color" pages:>20 tag:"glasses"')
      await wrapper.setProps({value: 'artist:"writer"'})
      expect(vm.chips[0].raw).toBe('writer')
      expect(vm.draft).toBe('')
    } finally { wrapper.destroy() }
  })

  it('stores raw exclusion names without query prefixes', async () => {
    const {wrapper, vm, type, key} = mount('full color', true)
    try {
      await type('眼镜')
      expect(get.mock.calls[0][1].params.type).toBe('tag')
      await key('Enter')
      expect(vm.text).toBe('full color, glasses')
      vm.remove(0)
      expect(vm.text).toBe('glasses')
    } finally { wrapper.destroy() }
  })

  it('keeps the active text when Chinese-only is toggled before completion or pasting an ID', async () => {
    const {wrapper, input, vm} = mount()
    try {
      await input.setValue('全彩')
      vm.setChinese(true)
      expect(vm.draft).toBe('全彩')
      expect(await vm.commit()).toBe(true)
      expect(vm.text).toBe('language:"chinese" tag:"full color"')
      vm.setChinese(false)
      expect(vm.text).toBe('tag:"full color"')
      vm.clear()
      vm.setChinese(true)
      await input.setValue('https://nhentai.net/g/123/')
      expect(effectiveQuery(vm.text, true)).toBe('https://nhentai.net/g/123/')
      await input.setValue('1256')
      expect(effectiveQuery(vm.text, true)).toBe('1256')
      expect(effectiveQuery('language:"chinese" tag:"glasses"', true)).toBe('language:"chinese" tag:"glasses"')
    } finally { wrapper.destroy() }
  })

  it('links Chinese-only and primary language chips without changing direct links or other filters', () => {
    expect(toggleChinese('language:"japanese" tag:"full color"', true)).toBe('tag:"full color" language:"chinese"')
    expect(toggleChinese('https://nhentai.net/g/123/', true)).toBe('https://nhentai.net/g/123/')
    expect(toggleChinese('tag:"full color" language:chinese', false)).toBe('tag:"full color"')
    expect(syncChinese('', 'language:"chinese"', false)).toBe(true)
    expect(syncChinese('language:"chinese"', '', true)).toBe(false)
    expect(syncChinese('tag:"glasses"', 'language:japanese', true)).toBe(false)
  })
})
