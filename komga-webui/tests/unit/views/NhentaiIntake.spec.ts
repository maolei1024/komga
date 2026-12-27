import {shallowMount} from '@vue/test-utils'
import Vue from 'vue'
import Intake from '@/views/NhentaiIntake.vue'
import GalleryCard from '@/components/NhentaiGallery.vue'
import AuthorSearch from '@/components/NhentaiAuthorSearch.vue'
import {artistQuery, intakeApi} from '@/services/nhentai'

Vue.config.ignoredElements = [/^v-/]

const flush = () => new Promise(resolve => setTimeout(resolve, 0))

const settings = {libraryId: 'local', apiKeyConfigured: true, intervalSeconds: 35, credentialsInvalid: false}
const library = {id: 'local', scanCbx: true, name: '书库'}

function mountIntake(get: jest.Mock, post = jest.fn()) {
  return shallowMount(Intake, {
    mocks: {$http: {get, post}, $route: {query: {}}, $store: {getters: {getLibraries: [library]}}, $vuetify: {breakpoint: {xs: false}}},
  })
}

describe('External intake', () => {
  it('keeps selection across pages and submits only the last executed query for all pages', async () => {
    const get = jest.fn(async (url: string, options?: any) => {
      if (url.endsWith('batches')) return {data: {batches: [], settings}}
      return {data: {page: options.params.page, results: [{id: options.params.page}], totalPages: 2, skipped: 3}}
    })
    const post = jest.fn()
    const wrapper = mountIntake(get, post)
    try {
      const vm = wrapper.vm as any
      await flush()
      vm.query = 'artist:"test"'
      await vm.search(1, true)
      const fillAll = wrapper.findAll('v-btn').filter(b => b.text() === '补齐全部新作').at(0)
      expect(fillAll.attributes('disabled')).toBeUndefined()
      await vm.create(false)
      expect(post).not.toHaveBeenCalled()
      vm.togglePage()
      await vm.search(2, false)
      expect(vm.someSelected).toBe(false)
      expect(fillAll.attributes('disabled')).toBeDefined()
      expect(wrapper.text()).toContain('只下载已选的 1 本')
      await vm.create(true)
      expect(post).not.toHaveBeenCalled()
      vm.togglePage()
      expect(vm.selected).toEqual([1, 2])
      await vm.create(false)
      expect(post).toHaveBeenCalledWith(intakeApi + '/batches', {ids: [1, 2], query: 'artist:"test"', sort: 'popular', allPages: false})
      expect(fillAll.attributes('disabled')).toBeUndefined()
      vm.query = 'edited but not searched'
      await vm.create(true)
      expect(post).toHaveBeenLastCalledWith(intakeApi + '/batches', {ids: [], query: 'artist:"test"', sort: 'popular', allPages: true})
      expect(post).toHaveBeenCalledTimes(2)
    } finally { wrapper.destroy() }
  })

  it('separates search pages and deduplicated book counts from selected downloads', async () => {
    const full = {
      id: 'a', query: 'art', libraryId: 'local', createdAt: 1798363080096, retryAt: 0, allPages: true,
      state: 'PREPARING', page: 159, totalPages: 296, total: 3086, skipped: 882, pages: 98765, done: 0, failed: 0,
    }
    const selected = {...full, id: 'b', allPages: false, state: 'COMPLETED', page: 0, totalPages: 0, total: 25, done: 25, skipped: 0}
    const get = jest.fn().mockResolvedValue({data: {batches: [full, selected], settings}})
    const wrapper = mountIntake(get)
    try {
      await flush()
      await wrapper.setData({tab: 1})
      await flush()
      const tasks = wrapper.findAll('section v-card')
      const preview = tasks.at(0)
      expect(preview.text()).toContain('全量补书')
      expect(preview.text()).toContain('正在统计新作')
      expect(preview.text()).toContain('搜索进度 159 / 296 页')
      expect(preview.text()).toContain('已检查 3,968 本')
      expect(preview.text()).toContain('已去重 882 本')
      expect(preview.text()).toContain('新作 3,086 本')
      expect(preview.text()).toContain('尚未开始下载')
      expect(preview.text()).not.toContain('确认下载')
      expect(preview.text()).toContain(new Date(full.createdAt).toLocaleString())
      expect(tasks.at(1).text()).toContain('下载所选')
      expect(tasks.at(1).text()).toContain('已入库 25 / 25 本')
      expect(tasks.at(1).text()).not.toContain('页')

      await wrapper.setData({batches: [{...full, state: 'READY'}]})
      expect(wrapper.text()).toContain('新作共 98,765 页')
      expect(wrapper.text()).toContain('确认下载 3,086 本')
      expect(wrapper.text()).not.toContain('搜索进度')

      await wrapper.setData({batches: [{...full, state: 'CANCELLED', total: 0, skipped: 3968}]})
      expect(wrapper.text()).toContain('已取消')
      expect(wrapper.text()).not.toContain('已去重')
      expect(wrapper.text()).not.toContain('已跳过')
    } finally { wrapper.destroy() }
  })

  it('continues screening the same page, then uses the filtered page and total returned by the server', async () => {
    const results = Array.from({length: 25}, (_, id) => ({id: id + 1}))
    const get = jest.fn()
      .mockResolvedValueOnce({data: {batches: [], settings}})
      .mockResolvedValueOnce({data: {scanning: true, scanned: 100, results: [], skipped: 99}})
      .mockResolvedValueOnce({data: {scanning: false, scanned: 125, results, page: 1, totalPages: null, skipped: 100}})
      .mockResolvedValueOnce({data: {scanning: false, scanned: 150, results, page: 1, totalPages: 1, skipped: 125}})
    const wrapper = mountIntake(get)
    try {
      const vm = wrapper.vm as any
      await flush()
      vm.query = 'art'
      await vm.search(1, true)
      expect(get.mock.calls.slice(1).map(call => call[1].params)).toEqual([
        {query: 'art', sort: 'popular', page: 1, refresh: true},
        {query: 'art', sort: 'popular', page: 1, refresh: false},
      ])
      expect(wrapper.text()).toContain('本页 25 本')
      expect(wrapper.text()).toContain('下一页')
      expect(wrapper.find('v-pagination').exists()).toBe(false)
      await vm.search(2, false)
      expect(vm.page).toBe(1)
      expect(vm.results).toHaveLength(25)
      expect(wrapper.text()).toContain('共 1 页')
      expect(wrapper.text()).not.toContain('下一页')
    } finally { wrapper.destroy() }
  })

  it('cancels the old scan when sorting changes and ignores late responses', async () => {
    let finish!: (response: any) => void
    const get = jest.fn()
      .mockResolvedValueOnce({data: {batches: [], settings}})
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce({data: {results: [], page: 1, totalPages: 0, skipped: 26, scanned: 26}})
    const wrapper = mountIntake(get)
    try {
      const vm = wrapper.vm as any
      await flush()
      vm.query = 'art'
      const slow = vm.search(1, true)
      vm.sort = 'date'
      await vm.search(1, true)
      expect(get.mock.calls[1][1].signal.aborted).toBe(true)
      finish({data: {scanning: true, scanned: 100}})
      await slow
      expect(get).toHaveBeenCalledTimes(3)
      expect(vm.currentSort).toBe('date')
      expect(wrapper.text()).toContain('匹配的作品均已下载或正在处理')
    } finally { wrapper.destroy() }
  })

  it('respects the rate limit and resumes without restarting the search', async () => {
    const get = jest.fn()
      .mockResolvedValueOnce({data: {batches: [], settings}})
      .mockRejectedValueOnce({response: {status: 429, data: {retryAt: Date.now() + 30000}}})
      .mockResolvedValueOnce({data: {results: [{id: 5}], page: 1, totalPages: 1, skipped: 0, scanned: 1}})
    const wrapper = mountIntake(get)
    try {
      const vm = wrapper.vm as any
      await flush()
      const afterRender = new Promise(resolve => setTimeout(resolve, 0))
      jest.useFakeTimers()
      vm.query = 'art'
      const search = vm.search(1, true)
      await afterRender
      expect(wrapper.text()).toContain('来源请求限流')
      jest.advanceTimersByTime(1000)
      expect(get).toHaveBeenCalledTimes(2)
      jest.advanceTimersByTime(30000)
      await search
      expect(get.mock.calls[2][1].params.refresh).toBe(false)
      expect(vm.results).toEqual([{id: 5}])
    } finally {
      jest.useRealTimers()
      wrapper.destroy()
    }
  })

  it('shows translated content tags, keeps the original keys, and distinguishes missing from zero', async () => {
    const gallery = {
      id: 5, title: 'Book', subtitle: 'Illustrations', pages: 16, favorites: 10, tagCount: null,
      tags: [{type: 'tag', raw: 'bird', label: '鸟'}, {type: 'artist', raw: 'writer', label: '作者'}],
    }
    const wrapper = shallowMount(GalleryCard, {propsData: {gallery}})
    expect(wrapper.text()).toContain('— 标签')
    expect(wrapper.findAll('.keyword').length).toBe(1)
    expect(wrapper.find('.keyword').text()).toBe('鸟')
    await wrapper.setProps({original: true})
    expect(wrapper.find('.keyword').text()).toBe('bird')
    wrapper.destroy()
  })

  it('distinguishes failed AI translation from an unsuccessful download', async () => {
    const get = jest.fn()
      .mockResolvedValueOnce({data: {batches: [], settings}})
      .mockResolvedValueOnce({data: {books: [{id: 55, title: 'Book', bookId: 'b', aiStatus: 'FAILED', aiError: 'HTTP 403'}]}})
    const wrapper = mountIntake(get)
    try {
      await flush()
      await (wrapper.vm as any).openBooks({id: 'batch'})
      expect(wrapper.text()).toContain('AI 标题翻译失败 · HTTP 403')
      expect(wrapper.text()).not.toContain('已不在库中')
    } finally { wrapper.destroy() }
  })

  it('uses the original artist and never fetches author data for non-admin readers', async () => {
    expect(artistQuery('raw name')).toBe('artist:"raw name"')
    const get = jest.fn()
    const wrapper = shallowMount(AuthorSearch, {propsData: {bookId: 'b'}, mocks: {$store: {getters: {meAdmin: false}}, $http: {get}}})
    await flush()
    expect(get).not.toHaveBeenCalled()
    wrapper.destroy()
  })
})
