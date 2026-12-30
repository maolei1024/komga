import {shallowMount} from '@vue/test-utils'
import Vue from 'vue'
import {handleDates} from '@/plugins/http.plugin'
import {worksApi} from '@/services/content'
import WorkArchive from '@/views/WorkArchive.vue'

Vue.config.ignoredElements = [/^v-/]
const flush = () => new Promise(resolve => setTimeout(resolve, 0))

describe('Work archive', () => {
  it('renders completed works on both tabs after the HTTP interceptor converts dates', async () => {
    const read = {
      title: 'Read book', authors: '["Author"]', editionId: 'read', bookId: 'book', pages: 12, bytes: 3369424233,
      completedAt: new Date(2026, 11, 27, 12, 20, 21, 264).toISOString(),
    }
    const unread = {...read, editionId: 'other', bookId: 'other', title: 'Unread book', completedAt: null}
    const get = jest.fn(async (url: string) => {
      if (url === worksApi + '/jobs') return {data: []}
      const items = url === worksApi ? [{...read}, unread] : [{...read}]
      const data = {items, total: items.length, bytes: read.bytes}
      handleDates(data)
      return {data}
    })
    const wrapper = shallowMount(WorkArchive, {mocks: {$http: {get}}})
    try {
      await flush()
      expect(wrapper.findAll('article.entry')).toHaveLength(1)
      expect(wrapper.text()).toContain('可清理 1 本 · 3.1 GiB')
      expect(wrapper.text()).toContain('已读 2026-12-27')
      expect(wrapper.find('v-progress-linear').exists()).toBe(false)

      await wrapper.setData({tab: 1})
      await flush()
      expect(wrapper.findAll('article.entry')).toHaveLength(2)
      expect(wrapper.text()).toContain('已读 2026-12-27')
      expect(wrapper.text()).toContain('未读')
      expect(wrapper.find('v-progress-linear').exists()).toBe(false)
    } finally { wrapper.destroy() }
  })
})
