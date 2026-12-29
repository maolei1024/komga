import {shallowMount} from '@vue/test-utils'
import Vue from 'vue'
import Dedup from '@/views/DedupManagement.vue'
import {handleDates} from '@/plugins/http.plugin'
import {intakeApi} from '@/services/nhentai'

Vue.config.ignoredElements = [/^v-/]
const api = '/api/v1/dedup/automation'
const flush = () => new Promise(resolve => setTimeout(resolve, 0))

function setup(state: string) {
  const post = jest.fn().mockResolvedValue({data: {filtered: 5, candidates: 1, bytes: 9000}})
  const settings = {libraryId: 'lib', enabled: true, physical: true}
  const item = {id: 'item', title: 'short', targetTitle: 'full', galleryId: 456, state, matched: 10, pages: 10, targetPages: 40, exact: 3, updatedAt: '2026-12-29T09:39:39Z'}
  const data = {items: [item], total: 1, stats: {filtered: 3, skipped: 2, deleted: 1, errors: 0, bytes: 9000}}
  handleDates(data)
  const get = jest.fn(async (url: string) => ({data: url.endsWith('settings') ? settings : data}))
  const wrapper = shallowMount(Dedup, {
    mocks: {$http: {get, post}, $t: (key: string) => key, $store: {getters: {getLibraries: []}}},
  })
  return {wrapper, post, get, vm: wrapper.vm as any}
}

describe('Automatic content records', () => {
  it('previews without activating cleanup and distinguishes both coverage directions', async () => {
    const {wrapper, vm, post, get} = setup('FILTERED')
    try {
      await flush()
      expect(wrapper.find('time').text()).toBe(new Date('2026-12-29T09:39:39Z').toLocaleString())
      expect(wrapper.text()).toContain('10/10 页 · 100%')
      expect(wrapper.text()).toContain('10/40 页 · 25%')
      expect(wrapper.text()).toContain('画面匹配 7 页')
      expect(post).not.toHaveBeenCalled()
      await vm.preview()
      expect(post).toHaveBeenCalledWith(api + '/runs', {libraryId: 'lib', dryRun: true})
      expect(post).toHaveBeenCalledTimes(1)
      await vm.keep(vm.rows[0])
      expect(post).toHaveBeenLastCalledWith(api + '/records/item/keep')
      await wrapper.setData({tab: 3})
      await flush()
      expect(get).toHaveBeenLastCalledWith(api + '/records', {params: {filter: 'DELETED', page: 0, size: 40}})
    } finally { wrapper.destroy() }
  })

  it('offers re-intake instead of pretending an unlinked file is undoable', async () => {
    const {wrapper, vm, post} = setup('DELETED')
    try {
      await flush()
      expect(wrapper.text()).not.toContain('撤销并保留')
      expect(wrapper.text()).toContain('强制重新收录')
      vm.forceId = 456
      await vm.confirm()
      expect(post).toHaveBeenCalledWith(intakeApi + '/batches', {query: '456', ids: [456], force: true})
    } finally { wrapper.destroy() }
  })
})
