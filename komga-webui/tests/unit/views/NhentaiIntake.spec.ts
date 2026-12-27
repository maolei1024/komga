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

describe('External intake', () => {
  it('keeps selection across pages and submits only the last executed query for all pages', async () => {
    const get = jest.fn(async (url: string, options?: any) => {
      if (url.endsWith('batches')) return {data: {batches: [], settings}}
      return {data: {results: [{id: options.params.page}], totalPages: 2, skipped: 3}}
    })
    const post = jest.fn()
    const wrapper = shallowMount(Intake, {
      mocks: {$http: {get, post}, $route: {query: {}}, $store: {getters: {getLibraries: [library]}}, $vuetify: {breakpoint: {xs: false}}},
    })
    try {
      const vm = wrapper.vm as any
      await flush()
      vm.query = 'artist:"test"'
      await vm.search(1, true)
      vm.togglePage()
      await vm.search(2, false)
      vm.togglePage()
      expect(vm.selected).toEqual([1, 2])
      await vm.create(false)
      expect(post).toHaveBeenCalledWith(intakeApi + '/batches', {ids: [1, 2], query: 'artist:"test"', sort: 'popular', allPages: false})
      vm.query = 'edited but not searched'
      await vm.create(true)
      expect(post).toHaveBeenLastCalledWith(intakeApi + '/batches', {ids: [], query: 'artist:"test"', sort: 'popular', allPages: true})
      expect(post).toHaveBeenCalledTimes(2)
    } finally { wrapper.destroy() }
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

  it('uses the original artist and never fetches author data for non-admin readers', async () => {
    expect(artistQuery('raw name')).toBe('artist:"raw name"')
    const get = jest.fn()
    const wrapper = shallowMount(AuthorSearch, {propsData: {bookId: 'b'}, mocks: {$store: {getters: {meAdmin: false}}, $http: {get}}})
    await flush()
    expect(get).not.toHaveBeenCalled()
    wrapper.destroy()
  })
})
