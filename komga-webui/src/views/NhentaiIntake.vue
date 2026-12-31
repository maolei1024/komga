<template>
  <v-container fluid class="intake-page pa-3 pa-sm-6">
    <div class="d-flex align-center mb-3">
      <div>
        <h1 class="text-h5 font-weight-medium">外部补书</h1>
        <div class="text-caption muted">nhentai · {{ libraryName || '尚未选择书库' }}</div>
      </div>
      <v-spacer/>
      <v-btn outlined small @click="openSettings"><v-icon small left>mdi-cog-outline</v-icon>设置</v-btn>
    </div>
    <v-alert v-if="error" type="error" text dismissible @input="error = ''">{{ error }}</v-alert>
    <v-alert v-if="loaded && !configured" type="info" text>
      {{ settings.credentialsInvalid ? 'API Key 已失效，队列已暂停。' : '请配置 API Key 和目标书库。' }}
      <v-btn text small color="primary" @click="openSettings">前往设置</v-btn>
    </v-alert>
    <div v-if="settings.libraryId" class="overview mb-3">
      <div><span>在库</span><strong>{{ overview ? overview.total.toLocaleString() : '—' }}</strong></div>
      <div><span>未读可推荐</span><strong>{{ overview ? overview.unread.toLocaleString() : '—' }}</strong></div>
      <div><span>今日新增可推荐</span><strong>{{ overview ? overview.today.toLocaleString() : '—' }}</strong></div>
      <router-link :to="{name: 'works'}" title="前往作品档案释放空间">
        <span>可释放 <v-icon small color="primary">mdi-arrow-top-right</v-icon></span>
        <strong>{{ overview ? formatSize(overview.cleanBytes) : '—' }}</strong>
      </router-link>
    </div>
    <div v-if="overviewError" class="text-caption">书库统计读取失败 <v-btn small text color="primary" @click="loadOverview">重试</v-btn></div>
    <v-tabs v-model="tab" class="mb-5">
      <v-tab>快速补书</v-tab>
      <v-tab>搜索作品</v-tab>
      <v-tab>补书任务 <v-chip v-if="activeCount" class="ml-2" x-small color="primary">{{ activeCount }}</v-chip></v-tab>
    </v-tabs>

    <div v-show="tab === 0" class="quick">
      <v-alert v-if="currentTask" color="primary" text dense>
        <div class="d-flex align-center flex-wrap actions">
          <div class="mr-auto">{{ batchProgress(currentTask) }} · {{ labels.describe(currentTask.query) }}</div>
          <v-btn small text color="primary" @click="tab = 2">查看任务<v-icon small right>mdi-arrow-right</v-icon></v-btn>
        </div>
      </v-alert>
      <nhentai-quick :key="settings.libraryId" ref="quick" :labels="labels" :configured="configured" :has-library="!!libraryName" :busy="busy" :sorts="sorts" :plans="plans" :loading="loadingPlans"
                     @preview="previewPlan" @start="submit" @save="savePlan" @run="runPlan" @remove="removePlan"/>
    </div>

    <section v-show="tab === 1">
      <form ref="searchBar" class="search-bar" @submit.prevent="prepareSearch(false)">
        <nhentai-query-input ref="terms" :value="query" label="搜索作品" :labels="labels" @input="updateQuery"/>
        <v-select v-model="sort" dense outlined hide-details aria-label="排序" :items="sorts" @change="prepareSearch(false)"/>
        <v-btn type="submit" aria-label="搜索" color="primary" depressed height="40" :disabled="!canSearch" :loading="searching">
          <v-icon small class="mr-sm-2">mdi-magnify</v-icon><span class="d-none d-sm-inline">搜索</span>
        </v-btn>
      </form>
      <nhentai-filters ref="filters" v-model="filters" class="mt-4" :labels="labels" :chinese="hasChinese(query)" @chinese="setChinese"/>
      <div class="d-flex flex-wrap align-center actions mt-3">
        <span class="text-caption muted mr-auto">候选新作已过滤来源历史，下载后还会核对正文。</span>
        <v-btn small text color="primary" :disabled="!canSearch || searching" @click="prepareSearch(true)">用这些条件按量补书</v-btn>
        <v-btn-toggle v-model="grid" mandatory dense color="primary">
          <v-btn small :value="true" aria-label="封面网格"><v-icon small>mdi-view-grid</v-icon></v-btn>
          <v-btn small :value="false" aria-label="详细列表"><v-icon small>mdi-view-list</v-icon></v-btn>
        </v-btn-toggle>
      </div>
      <div v-if="searching" class="mt-4">
        <v-progress-linear indeterminate rounded/>
        <div class="d-flex align-center mt-2">
          <div class="text-caption" role="status">
            <span v-if="retryAt">来源请求限流，将于 {{ time(retryAt) }} 继续筛选</span>
            <span v-else>正在筛选第 {{ targetPage }} 页候选新作</span>
            <span v-if="scanned"> · 已检查 {{ scanned }} 本</span>
          </div>
          <v-spacer/>
          <v-btn small text @click="stopSearch">停止筛选</v-btn>
        </div>
      </div>
      <div v-if="!searched && !searching" class="empty">
        <v-icon size="44" class="mb-3">mdi-book-search-outline</v-icon>
        <div class="text-body-1 font-weight-medium">查找还没下载过的作品</div>
        <p class="text-body-2 muted mt-2">输入中文或英文联想标签，点选后可继续添加。支持原站语法、作品 ID 和链接。</p>
        <v-chip v-for="example in examples" :key="example" outlined small class="ma-1" @click="updateQuery(example)">{{ labels.describe(example) }}</v-chip>
      </div>
      <template v-if="searched">
        <p v-if="dirtySearch" class="text-caption mt-3">当前结果和补书范围沿用上次搜索条件。点击搜索以更新。</p>
        <div class="d-flex align-center flex-wrap actions my-4">
          <v-checkbox class="mt-0 pt-0" hide-details dense label="本页全选" :input-value="allSelected"
                      :disabled="!results.length || searching" :indeterminate="someSelected && !allSelected" @change="togglePage"/>
          <span class="text-caption muted">本页 {{ results.length }} 本 · 累计跳过 {{ skipped }} 本<span v-if="totalPages"> · 共 {{ totalPages }} 页</span></span>
          <v-spacer/>
          <v-switch v-model="original" class="mt-0 pt-0" inset dense hide-details label="原文"/>
        </div>
        <v-sheet class="d-flex flex-wrap align-center actions mb-4 py-2 selection" :class="{fixed: selected.length}">
          <v-btn color="primary" depressed :disabled="!canCreate(false)" @click="create(false)">
            下载所选{{ selected.length ? ' (' + selected.length + ')' : '' }}
          </v-btn>
          <v-btn outlined color="primary" :disabled="!canCreate(true)" @click="create(true)">补齐全部新作</v-btn>
          <v-btn v-if="selected.length" small text @click="selected = []">清空选择</v-btn>
          <span v-if="selected.length" class="text-caption muted">只下载已选的 {{ selected.length }} 本。清空选择后可补齐全部新作。</span>
          <span v-else class="text-caption muted">全量补书会先统计候选，确认后再下载。</span>
        </v-sheet>
        <div v-if="!results.length && !searching" class="empty">
          <v-icon large class="mb-2">mdi-book-check-outline</v-icon>
          <p>{{ skipped ? '匹配的作品均已下载、正在处理或不符合筛选条件' : '没有找到匹配的候选新作' }}</p>
        </div>
        <div class="results" :class="{loading: searching, grid}">
          <nhentai-gallery v-for="item in results" :key="item.id" :gallery="item" :selected="selected.includes(item.id)"
                           :original="original" :grid="grid" @filter="addFilter" @toggle="toggle(item.id)" @open="showDetail(item)"/>
        </div>
        <div v-if="totalPages === null" class="d-flex justify-center align-center actions mt-5">
          <v-btn small outlined :disabled="searching || page === 1" @click="search(page - 1, false)">上一页</v-btn>
          <span class="text-body-2">第 {{ page }} 页</span>
          <v-btn small outlined color="primary" :disabled="searching" @click="search(page + 1, false)">下一页</v-btn>
        </div>
        <v-pagination v-else-if="totalPages > 1" class="mt-5" :value="page" :length="totalPages"
                      :total-visible="$vuetify.breakpoint.xs ? 4 : 7" :disabled="searching" @input="search($event, false)"/>
      </template>
    </section>

    <section v-if="tab === 2">
      <div class="d-flex align-center mb-3">
        <span class="text-caption muted">任务在服务器上运行，关闭页面不影响进度。暂停后会完成正在处理的文件。</span>
        <v-spacer/>
        <v-btn icon small aria-label="刷新任务" :loading="polling" @click="refresh(true)"><v-icon>mdi-refresh</v-icon></v-btn>
      </div>
      <div v-if="loaded && !batches.length" class="empty">暂无补书任务</div>
      <v-card v-for="batch in sortedBatches" :key="batch.id" outlined class="pa-4 mb-3">
        <div class="d-flex align-center flex-wrap actions">
          <div class="flex-grow-1 task-title">
            <div class="font-weight-medium">
              <v-chip small label outlined class="mr-2" :color="active(batch) ? 'primary' : undefined">{{ batch.goal ? '按量补书' : batch.allPages ? '全量补书' : '下载所选' }}</v-chip>
              {{ labels.describe(batch.query) }}
            </div>
            <div class="text-caption muted mt-1">{{ time(batch.createdAt) }} · {{ library(batch.libraryId) }} · {{ batch.sort === 'date' ? '最新' : '热门' }}</div>
          </div>
          <div class="text-body-2 font-weight-medium">{{ batchProgress(batch) }}</div>
          <v-btn v-if="!active(batch)" small text @click="toggleTask(batch.id)">
            {{ expanded.includes(batch.id) ? '收起' : '详情' }} <v-icon small right>{{ expanded.includes(batch.id) ? 'mdi-chevron-up' : 'mdi-chevron-down' }}</v-icon>
          </v-btn>
        </div>
        <template v-if="active(batch) || expanded.includes(batch.id)">
          <div v-if="preview(batch)" class="d-flex flex-wrap actions text-body-2 mt-3">
            <span v-if="batch.totalPages && batch.state !== 'READY'">搜索进度 {{ batch.page }} / {{ batch.totalPages }} 页</span>
            <span>已检查 {{ (batch.total + batch.skipped).toLocaleString() }} 本</span>
            <span>已过滤 {{ batch.skipped.toLocaleString() }} 本</span>
            <span class="font-weight-medium">候选新作 {{ batch.total.toLocaleString() }} 本</span>
            <span v-if="batch.state === 'READY' && batch.total">候选新作共 {{ batch.pages.toLocaleString() }} 页</span>
          </div>
          <v-progress-linear v-if="processing(batch)" class="mt-3" rounded height="6"
                             :indeterminate="!batch.paused && batch.state === 'PREPARING' && !batch.totalPages" :value="progress(batch)"/>
          <div v-if="processing(batch)" class="d-flex flex-wrap actions text-body-2 mt-3">
            <span class="primary--text">{{ phaseText(batch) }}</span>
            <span v-if="batch.currentId">#{{ batch.currentId }}</span>
            <span v-if="eta(batch)" class="text-caption muted">{{ eta(batch) }}</span>
          </div>
          <div v-if="!preview(batch)" class="d-flex flex-wrap actions text-body-2 mt-3">
            <span>已检查 {{ (batch.total + batch.skipped).toLocaleString() }} 本</span>
            <span v-if="batch.verified">下载 {{ batch.downloads }}{{ batch.maxDownloads ? ' / ' + batch.maxDownloads : '' }} 次</span>
            <span>已入库 {{ batch.done }} 本<span v-if="batch.verified"> · {{ formatSize(batch.bytes) }}</span></span>
            <span v-if="batch.verified && batch.added">新增可推荐 {{ formatSize(batch.addedBytes) }}</span>
            <span v-if="batch.failed" class="error--text">失败 {{ batch.failed }} 本</span>
          </div>
          <div v-if="batch.skipCounts && Object.keys(batch.skipCounts).length" class="text-caption muted mt-2">
            {{ reasons(batch.skipCounts) }}
          </div>
          <div v-if="batch.state === 'PREPARING'" class="text-caption muted mt-2">统计完成后需确认，尚未开始下载。</div>
          <div v-if="batch.error" class="text-caption error--text mt-2">{{ batch.error }}</div>
          <div class="d-flex flex-wrap actions mt-3">
            <v-btn v-if="batch.state === 'READY' && batch.total" color="primary" small depressed :disabled="busy || !configured" @click="action(batch, 'confirm')">
              确认下载 {{ batch.total.toLocaleString() }} 本
            </v-btn>
            <v-btn v-if="processing(batch)" small outlined color="primary" :disabled="busy" @click="action(batch, batch.paused ? 'resume' : 'pause')">
              {{ batch.paused ? '继续' : '暂停' }}
            </v-btn>
            <v-btn v-if="batch.done || batch.failed || batch.skipped" small text color="primary" @click="openBooks(batch)">查看本批作品</v-btn>
            <v-btn v-if="retryable(batch)" small outlined color="primary" :disabled="busy" @click="action(batch, 'retry')">{{ batch.state === 'PREVIEW_FAILED' ? '继续搜索' : batch.goal ? '新任务重试失败项' : '重试失败项' }}</v-btn>
            <v-btn v-if="active(batch)" small text :disabled="busy" @click="action(batch, 'cancel')">
              {{ batch.state === 'READY' && !batch.total ? '关闭' : '取消任务' }}
            </v-btn>
          </div>
        </template>
      </v-card>
    </section>

    <v-dialog v-model="settingsOpen" max-width="490">
      <v-card>
        <v-card-title>补书设置</v-card-title>
        <v-card-text>
          <v-select v-model="draft.libraryId" :items="libraries" item-text="name" item-value="id" label="目标书库" outlined dense/>
          <v-text-field v-model="apiKey" type="password" label="API Key" autocomplete="new-password" outlined dense
                        :placeholder="settings.apiKeyConfigured ? '已保存，留空保持不变' : '输入 nhentai API Key'" persistent-placeholder :disabled="clearKey"/>
          <v-checkbox v-if="settings.apiKeyConfigured" v-model="clearKey" class="mt-0" dense label="移除已保存的 Key 并暂停下载"/>
          <v-text-field v-model.number="draft.intervalSeconds" type="number" label="下载签发间隔（秒）" outlined dense min="30" max="3600"
                        hint="默认 35 秒。遇到限流会按来源要求自动等待。" persistent-hint/>
          <p class="mt-4 mb-0">已下载过的作品即使被删除也会跳过。下载后会按正文指纹去重。</p>
          <v-alert v-if="settingsMessage" :type="testPassed ? 'success' : 'error'" dense text class="mt-3 mb-0">{{ settingsMessage }}</v-alert>
        </v-card-text>
        <v-card-actions>
          <v-btn text :disabled="busy || !settings.apiKeyConfigured || !!apiKey || clearKey" @click="test">测试连接</v-btn>
          <v-spacer/>
          <v-btn text @click="settingsOpen = false">关闭</v-btn>
          <v-btn color="primary" depressed :loading="busy" :disabled="(!draft.libraryId && !clearKey) || !draft.intervalSeconds" @click="save">保存</v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>

    <v-dialog v-model="detailOpen" max-width="800" scrollable>
      <v-card v-if="detail">
        <v-progress-linear v-if="detailLoading" indeterminate/>
        <v-card-text class="pa-3">
          <nhentai-gallery v-if="!detailLoading" :key="detail.id" :gallery="detail" :original="original" large @filter="addFilter"/>
          <v-skeleton-loader v-else type="image"/>
          <p v-if="detailError" class="error--text mt-2">{{ detailError }}</p>
        </v-card-text>
        <v-card-actions>
          <v-btn text @click="original = !original">{{ original ? '显示译名' : '查看原文' }}</v-btn>
          <v-spacer/>
          <v-btn text @click="detailOpen = false">关闭</v-btn>
          <v-btn color="primary" depressed @click="toggle(detail.id); detailOpen = false">
            {{ selected.includes(detail.id) ? '取消选择' : '选中' }}
          </v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
    <v-dialog v-model="booksOpen" max-width="660" scrollable>
      <v-card>
        <v-card-title>本批作品</v-card-title>
        <v-card-text>
          <details v-if="batchSkips.length" class="my-2">
            <summary>未入库 {{ batchSkips.length }} 本 · {{ skipSummary }}</summary>
            <p class="mt-2">前往 <router-link :to="{name: 'works'}">作品档案</router-link> 查看相似匹配、撤销或强制收录。</p>
            <div v-for="skip in batchSkips.slice((skipPage - 1) * 40, skipPage * 40)" :key="skip.galleryId" class="my-2">
              #{{ skip.galleryId }} · {{ skipLabel(skip.reason) }} · {{ skip.title || '' }} {{ skip.detail || '' }}
            </div>
            <v-pagination v-if="batchSkips.length > 40" v-model="skipPage" :length="Math.ceil(batchSkips.length / 40)" :total-visible="5"/>
          </details>
          <v-list>
            <v-list-item v-for="book in books.slice((bookPage - 1) * 40, bookPage * 40)" :key="book.id" :to="book.bookId ? {name: 'browse-book', params: {bookId: book.bookId}} : undefined">
              <v-list-item-content>
                <v-list-item-title>{{ book.title || '#' + book.id }}</v-list-item-title>
                <v-list-item-subtitle v-if="book.outcome">{{ outcomeLabel(book.outcome) }}</v-list-item-subtitle>
                <v-list-item-subtitle v-if="!book.bookId">{{ book.error || '已不在库中' }}</v-list-item-subtitle>
                <v-list-item-subtitle v-else-if="book.aiStatus === 'FAILED'" class="error--text">
                  AI 标题翻译失败{{ book.aiError ? ' · ' + book.aiError : '' }}
                </v-list-item-subtitle>
                <v-list-item-subtitle v-else-if="book.aiStatus === 'STALE'">尚无 AI 译名，可在元数据增强中单独重跑</v-list-item-subtitle>
                <v-list-item-subtitle v-else-if="book.aiStatus === 'WAITING' || book.aiStatus === 'RUNNING'">正在生成 AI 译名</v-list-item-subtitle>
              </v-list-item-content>
              <v-btn v-if="book.error && bookBatch && retryable(bookBatch)" small outlined color="primary" :disabled="busy" @click.stop.prevent="retryBook(book.id)">{{ bookBatch.goal ? '新任务重试这本' : '单本重试' }}</v-btn>
              <v-icon v-if="book.bookId">mdi-chevron-right</v-icon>
            </v-list-item>
          </v-list>
          <v-pagination v-if="books.length > 40" v-model="bookPage" :length="Math.ceil(books.length / 40)" :total-visible="5"/>
        </v-card-text>
        <v-card-actions><v-spacer/><v-btn text @click="booksOpen = false">关闭</v-btn></v-card-actions>
      </v-card>
    </v-dialog>
  </v-container>
</template>

<script lang="ts">
import Vue from 'vue'
import {formatSize, Skip, skipLabel} from '@/services/content'
import NhentaiGallery from '@/components/NhentaiGallery.vue'
import NhentaiFilters from '@/components/NhentaiFilters.vue'
import NhentaiQuick from '@/components/NhentaiQuick.vue'
import NhentaiQueryInput from '@/components/NhentaiQueryInput.vue'
import {append, effectiveQuery, hasChinese, join, parts, SearchEditor, syncChinese, TagLabels, TermEditor} from '@/services/nhentai-query'
import {batchProgress, emptyFilters, Gallery, GalleryPage, hasFilters, intakeApi, IntakeBatch, IntakeBook,
  IntakeFilters, IntakeOverview, IntakePlan, IntakeSettings, IntakeTag, newPlan, validFilters} from '@/services/nhentai'
import {LibraryDto} from '@/types/komga-libraries'

const message = (e: any) => e.response?.data?.message || '请求失败，请稍后重试'
const defaults = (): IntakeSettings => ({libraryId: '', intervalSeconds: 35, apiKeyConfigured: false, credentialsInvalid: false, nextDownloadAt: 0, limitedUntil: 0})

function waitForRetry(until: number, signal: AbortSignal) {
  return new Promise<void>(resolve => {
    function finish() {
      window.clearTimeout(timer)
      signal.removeEventListener('abort', finish)
      resolve()
    }
    const timer = window.setTimeout(finish, Math.max(until - Date.now(), 1000))
    signal.addEventListener('abort', finish)
  })
}

export default Vue.extend({
  name: 'NhentaiIntake',
  components: {NhentaiGallery, NhentaiFilters, NhentaiQuick, NhentaiQueryInput},
  data: () => ({
    tab: 0, loaded: false, error: '', busy: false, polling: false, timer: 0, now: Date.now(), overviewRequest: 0, refreshRequest: 0,
    overview: null as IntakeOverview | null, overviewError: false, plans: [] as IntakePlan[], loadingPlans: false,
    filters: emptyFilters(), currentFilters: emptyFilters(), grid: true, searchScroll: 0, expanded: [] as string[],
    bookBatch: null as IntakeBatch | null, bookPage: 1,
    settings: defaults(), draft: defaults(), settingsOpen: false, apiKey: '', clearKey: false, settingsMessage: '', testPassed: false,
    labels: new TagLabels(), query: '', sort: 'popular', currentQuery: '', currentSort: '', page: 1, totalPages: null as number | null, skipped: 0, original: false,
    sorts: [{text: '热门', value: 'popular'}, {text: '最新', value: 'date'}],
    examples: ['language:chinese pages:>20', 'tag:"glasses"', 'tag:"full color"'],
    searchRequest: null as AbortController | null, targetPage: 1, scanned: 0, retryAt: 0,
    searched: false, results: [] as Gallery[], selected: [] as number[],
    detail: null as Gallery | null, detailOpen: false, detailLoading: false, detailError: '',
    batchSkips: [] as Skip[], skipPage: 1,
    batches: [] as IntakeBatch[], books: [] as IntakeBook[], booksOpen: false,
  }),
  computed: {
    skipSummary(): string {
      const counts: Record<string, number> = {}
      this.batchSkips.forEach(item => { counts[item.reason] = (counts[item.reason] || 0) + 1 })
      return Object.keys(counts).map(reason => skipLabel(reason) + ' ' + counts[reason]).join('，')
    },
    libraries(): LibraryDto[] { return this.$store.getters.getLibraries.filter((item: LibraryDto) => !item.unavailable && item.scanCbx) },
    libraryName(): string { return this.library(this.settings.libraryId) },
    configured(): boolean { return !!this.libraryName && this.settings.apiKeyConfigured && !this.settings.credentialsInvalid },
    searching(): boolean { return !!this.searchRequest },
    effectiveQuery(): string { return effectiveQuery(this.query, this.filters.chineseOnly) },
    canSearch(): boolean { return !!this.effectiveQuery && !this.busy && validFilters(this.filters) },
    dirtySearch(): boolean {
      return this.effectiveQuery !== this.currentQuery || this.sort !== this.currentSort || JSON.stringify(this.filters) !== JSON.stringify(this.currentFilters)
    },
    currentTask(): IntakeBatch | undefined { return this.batches.find(this.active) },
    sortedBatches(): IntakeBatch[] { return [...this.batches].sort((a, b) => Number(this.active(b)) - Number(this.active(a))) },
    cacheKey(): string { return 'nhentai-search-' + this.$store.state?.komgaUsers?.me?.id + '-' + this.settings.libraryId },
    allSelected(): boolean { return !!this.results.length && this.results.every(g => this.selected.includes(g.id)) },
    someSelected(): boolean { return this.results.some(g => this.selected.includes(g.id)) },
    activeCount(): number { return this.batches.filter(this.active).length },
  },
  watch: {
    settingsOpen(open: boolean) { if (!open) this.apiKey = '' },
    '$route.query.q'() { this.fromRoute() },
    tab(value: number, previous: number) {
      if (previous === 1) {
        this.searchScroll = window.scrollY
        this.stopSearch()
      }
      if (value === 1 && this.searched) this.restoreScroll()
      if (value === 2) this.refresh()
    },
  },
  async mounted() {
    let ticks = 0
    window.addEventListener('pagehide', this.rememberSearch)
    this.timer = window.setInterval(() => {
      if (document.hidden) return
      if (this.activeCount) this.now = Date.now()
      if (++ticks % 5 === 0 && (this.activeCount || this.tab === 2)) this.refresh()
    }, 1000)
    await this.refresh()
    this.labels.load(this.$http, this.examples.flatMap(s => parts(s)))
    this.restoreSearch()
    this.fromRoute()
  },
  beforeDestroy() {
    window.removeEventListener('pagehide', this.rememberSearch)
    this.rememberSearch()
    this.stopSearch()
    window.clearInterval(this.timer)
  },
  methods: {
    skipLabel,
    formatSize,
    batchProgress,
    time(value: number): string { return new Date(value).toLocaleString() },
    library(id: string): string { return this.libraries.find(x => x.id === id)?.name || '' },
    rememberSearch() {
      if (!this.searched) return
      const {query, sort, filters, currentQuery, currentSort, currentFilters, original, grid, page, totalPages, skipped, results, selected} = this
      try {
        sessionStorage.setItem(this.cacheKey, JSON.stringify({
          query, sort, filters, currentQuery, currentSort, currentFilters, original, grid, page, totalPages, skipped, results, selected,
          searchScroll: this.tab === 1 ? window.scrollY : this.searchScroll, returnToSearch: this.tab === 1,
        }))
      } catch { /* Session persistence is optional. */ }
    },
    restoreSearch() {
      try {
        const saved = JSON.parse(sessionStorage.getItem(this.cacheKey) || 'null')
        if (!saved || !Array.isArray(saved.results)) return
        const {query, sort, filters, currentQuery, currentSort, currentFilters, original, grid, page, totalPages, skipped, results, selected, searchScroll} = saved
        Object.assign(this, {query, sort, filters, currentQuery, currentSort, currentFilters, original, grid, page, totalPages, skipped, results, selected, searchScroll, searched: true})
        if (saved.returnToSearch) this.tab = 1
      } catch { /* Ignore unavailable session storage. */ }
    },
    restoreScroll() {
      if (this.searchScroll) this.$nextTick(() => window.requestAnimationFrame(() => {
        if (this.tab === 1) window.scrollTo(0, this.searchScroll)
      }))
    },
    fromRoute() {
      const q = this.$route.query.q
      if (typeof q === 'string' && q) {
        this.tab = 1
        if (this.searched && q === this.currentQuery) return
        this.filters = emptyFilters()
        this.query = q
        this.search(1, true)
      }
    },
    async refresh(force = false) {
      if (this.polling && !force) return
      const request = ++this.refreshRequest
      this.polling = true
      try {
        const {data} = await this.$http.get(intakeApi + '/batches')
        if (request !== this.refreshRequest) return
        const switched = this.settings.libraryId !== data.settings.libraryId
        const changed = !this.loaded || switched || data.batches.some((batch: IntakeBatch) => {
          const prev = this.batches.find(b => b.id === batch.id)
          return !prev || batch.added !== prev.added || batch.done !== prev.done || batch.state !== prev.state
        })
        this.settings = data.settings
        this.batches = data.batches
        if (changed) this.labels.load(this.$http, this.batches.flatMap(b => parts(b.query)))
        this.loaded = true
        if (switched) {
          this.stopSearch()
          this.searched = false
          this.selected = []
          this.plans = []
          this.overview = null
        }
        if ((changed || force) && this.settings.libraryId) {
          this.loadOverview()
          this.loadPlans()
        }
      } catch (e) { this.error = message(e) } finally { if (request === this.refreshRequest) this.polling = false }
    },
    async loadOverview() {
      const request = ++this.overviewRequest
      this.overviewError = false
      try {
        const {data} = await this.$http.get<IntakeOverview>(intakeApi + '/overview')
        if (request === this.overviewRequest) this.overview = data
      } catch { if (request === this.overviewRequest) this.overviewError = true }
    },
    async loadPlans() {
      const library = this.settings.libraryId
      this.loadingPlans = true
      try {
        const {data} = await this.$http.get<IntakePlan[]>(intakeApi + '/plans')
        if (library === this.settings.libraryId) {
          this.plans = data
          this.labels.load(this.$http, data.flatMap(p => [...parts(p.query), ...parts(p.filters.excludeTags, true)]))
        }
      } catch (e) { this.error = message(e) } finally { this.loadingPlans = false }
    },
    async changePlan(change: () => Promise<unknown>, deletedId?: string) {
      if (this.busy) return
      this.busy = true
      this.error = ''
      try {
        await change()
        await this.loadPlans()
        const quick = this.$refs.quick as Vue & {reset(deletedId?: string): void}
        quick.reset(deletedId)
      } catch (e) { this.error = message(e) } finally { this.busy = false }
    },
    savePlan(plan: IntakePlan) { return this.changePlan(() => this.$http.post(intakeApi + '/plans', plan)) },
    removePlan(id: string) { return this.changePlan(() => this.$http.delete(intakeApi + '/plans/' + id), id) },
    runPlan(id: string) { return this.submit(undefined, '/plans/' + id + '/run') },
    useSearch() {
      const quick = this.$refs.quick as Vue & {edit(item: IntakePlan): void}
      this.tab = 0
      this.$nextTick(() => quick.edit({...newPlan(), query: this.effectiveQuery, sort: this.sort, filters: this.filters}))
    },
    previewPlan(plan: IntakePlan) {
      this.query = plan.query
      this.sort = plan.sort
      this.filters = {...plan.filters}
      this.tab = 1
      this.search(1, true)
    },
    hasChinese,
    updateQuery(value: string) {
      this.filters.chineseOnly = syncChinese(this.query, value, this.filters.chineseOnly)
      this.query = value
    },
    setChinese(on: boolean) {
      (this.$refs.terms as SearchEditor).setChinese(on)
      this.filters.chineseOnly = on
    },
    async prepareSearch(transfer: boolean) {
      if (!this.canSearch) return
      if (!await (this.$refs.terms as TermEditor).commit() || !await (this.$refs.filters as TermEditor).commit()) return
      await this.$nextTick()
      if (transfer) this.useSearch()
      else this.search(1, true)
    },
    addFilter(tag: IntakeTag) {
      this.labels.remember(tag)
      this.updateQuery(join(append(parts(this.query), tag)))
      this.detailOpen = false
      this.$nextTick(() => (this.$refs.searchBar as HTMLElement | undefined)?.scrollIntoView?.({block: 'start'}))
    },
    openSettings() {
      this.draft = {...this.settings}
      this.apiKey = ''
      this.clearKey = false
      this.settingsMessage = ''
      this.settingsOpen = true
    },
    async save() {
      this.busy = true
      try {
        const {libraryId, intervalSeconds} = this.draft
        const {data} = await this.$http.put(intakeApi + '/settings', {libraryId, intervalSeconds, apiKey: this.apiKey || null, clearKey: this.clearKey})
        if (data.libraryId !== this.settings.libraryId) await this.refresh(true)
        else this.settings = data
        this.apiKey = ''
        this.clearKey = false
        this.testPassed = true
        this.settingsMessage = '已保存'
      } catch (e) {
        this.testPassed = false
        this.settingsMessage = message(e)
      } finally { this.busy = false }
    },
    async test() {
      this.busy = true
      try {
        await this.$http.post(intakeApi + '/test')
        this.testPassed = true
        this.settingsMessage = '连接成功'
      } catch (e) {
        this.testPassed = false
        this.settingsMessage = message(e)
      } finally {
        this.busy = false
        this.refresh()
      }
    },
    stopSearch() {
      this.searchRequest?.abort()
      this.searchRequest = null
    },
    async loadPage(query: string, sort: string, filters: IntakeFilters, page: number, fresh: boolean, signal: AbortSignal): Promise<GalleryPage | undefined> {
      let refresh = fresh
      while (!signal.aborted) {
        try {
          const {data} = await this.$http.get<GalleryPage>(intakeApi + '/search', {params: {query, sort, page, refresh, ...(hasFilters(filters) ? filters : {})}, signal})
          if (signal.aborted) return
          this.scanned = data.scanned
          if (!data.scanning) return data
        } catch (e) {
          const until = e.response?.data?.retryAt
          if (signal.aborted || e.response?.status !== 429 || !until) throw e
          this.retryAt = until
          await waitForRetry(until, signal)
          if (signal.aborted) return
          this.retryAt = 0
        }
        refresh = false
      }
    },
    async search(page: number, fresh: boolean) {
      if (fresh && !this.canSearch) return
      this.stopSearch()
      const query = fresh ? this.effectiveQuery : this.currentQuery
      const sort = fresh ? this.sort : this.currentSort
      const filters = {...(fresh ? this.filters : this.currentFilters)}
      this.searchRequest = new AbortController()
      const {signal} = this.searchRequest
      this.targetPage = page
      this.scanned = 0
      this.retryAt = 0
      this.error = ''
      if (!fresh && page !== this.page) (this.$refs.searchBar as HTMLElement | undefined)?.scrollIntoView?.({block: 'start'})
      try {
        const data = await this.loadPage(query, sort, filters, page, fresh, signal)
        if (!data || signal.aborted) return
        if (query !== this.currentQuery || sort !== this.currentSort || JSON.stringify(filters) !== JSON.stringify(this.currentFilters)) this.selected = []
        this.currentFilters = filters
        this.currentQuery = query
        this.currentSort = sort
        this.page = data.page
        this.results = data.results
        this.totalPages = data.totalPages ?? null
        this.skipped = data.skipped
        this.searched = true
      } catch (e) {
        if (signal.aborted) return
        this.error = message(e)
        if (fresh) this.searched = false
      } finally { if (!signal.aborted) this.searchRequest = null }
    },
    toggle(id: number) {
      this.selected = this.selected.includes(id) ? this.selected.filter(x => x !== id) : [...this.selected, id]
    },
    togglePage() {
      const ids = this.results.map(g => g.id)
      this.selected = this.allSelected ? this.selected.filter(id => !ids.includes(id)) : [...new Set([...this.selected, ...ids])]
    },
    async showDetail(item: Gallery) {
      this.detail = item
      this.detailOpen = true
      this.detailError = ''
      this.detailLoading = true
      try {
        const {data} = await this.$http.get<Gallery>(intakeApi + '/galleries/' + item.id)
        if (this.detail?.id === item.id) this.detail = data
      } catch (e) {
        if (this.detail?.id === item.id) this.detailError = message(e)
      } finally { if (this.detail?.id === item.id) this.detailLoading = false }
    },
    active(batch: IntakeBatch): boolean { return !['COMPLETED', 'CANCELLED'].includes(batch.state) },
    processing(batch: IntakeBatch): boolean { return ['RUNNING', 'PREPARING'].includes(batch.state) },
    preview(batch: IntakeBatch): boolean { return !batch.goal && ['PREPARING', 'PREVIEW_FAILED', 'READY'].includes(batch.state) },
    retryable(batch: IntakeBatch): boolean { return batch.state === 'PREVIEW_FAILED' || (!this.active(batch) && batch.failed > 0) },
    toggleTask(id: string) { this.expanded = this.expanded.includes(id) ? this.expanded.filter(x => x !== id) : [...this.expanded, id] },
    reasons(counts: Record<string, number>): string {
      return Object.keys(counts).map(reason => skipLabel(reason) + ' ' + counts[reason]).join(' · ')
    },
    outcomeLabel(status: string): string {
      return ({ADDED: '新增可推荐', UPGRADE: '替换已有版本', UNVERIFIED: '分析未完成，未计入', REMOVED: '已移除或被替换',
        HIDDEN: '未通过推荐过滤', VERIFYING: '等待分析与指纹'} as Record<string, string>)[status] || status
    },
    waiting(batch: IntakeBatch): number {
      if (!this.processing(batch) || !this.configured || batch.paused || batch.phase === 'VERIFYING') return 0
      const next = !batch.phase && batch.state === 'RUNNING' ? this.settings.nextDownloadAt : 0
      return Math.max(0, Math.ceil((Math.max(batch.retryAt || 0, this.settings.limitedUntil || 0, next || 0) - this.now) / 1000))
    },
    phaseText(batch: IntakeBatch): string {
      if (batch.paused) return '已暂停'
      if (!this.configured) return '等待有效的补书设置'
      const wait = this.waiting(batch)
      if (wait) return (this.settings.limitedUntil > this.now ? '来源限流' : batch.retryAt > this.now ? '等待重试' : '等待下载间隔') + ' · ' + wait + ' 秒'
      return ({SCANNING: '筛选候选', DETAIL: '检查作品详情', DOWNLOADING: '下载中', PACKING: '整理 CBZ', FINGERPRINT: '生成指纹',
        DEDUP: '正文去重', PUBLISHING: '写入书库', REGISTERING: '登记作品', VERIFYING: '核对分析和推荐资格'} as Record<string, string>)[batch.phase || ''] || '排队中'
    },
    eta(batch: IntakeBatch): string {
      if (batch.state !== 'RUNNING' || batch.paused || !this.configured) return ''
      const remaining = batch.goal ? batch.goal - batch.added : batch.total - batch.done - batch.failed
      if (remaining <= 0) return ''
      const seconds = this.waiting(batch) + Math.max(0, remaining - 1) * this.settings.intervalSeconds
      return seconds > 0 ? '按下载间隔估算还需约 ' + Math.ceil(seconds / 60) + ' 分钟，去重和排队会影响耗时' : ''
    },
    progress(batch: IntakeBatch): number {
      if (batch.goal) return 100 * batch.added / batch.goal
      return batch.state === 'PREPARING' ? 100 * batch.page / Math.max(batch.totalPages, 1) : 100 * (batch.done + batch.failed) / Math.max(batch.total, 1)
    },
    canCreate(allPages: boolean): boolean {
      return this.configured && !this.busy && !this.searching && (allPages ? this.selected.length === 0 : this.selected.length > 0)
    },
    async create(allPages: boolean) {
      if (!this.canCreate(allPages)) return
      const filters = hasFilters(this.currentFilters) ? {filters: this.currentFilters} : {}
      const ok = await this.submit({query: this.currentQuery, sort: this.currentSort, ids: this.selected, allPages, ...filters})
      if (ok) this.selected = []
    },
    async submit(body?: object, endpoint = '/batches'): Promise<boolean> {
      if (this.busy || !this.configured) return false
      this.busy = true
      this.error = ''
      try {
        await this.$http.post(intakeApi + endpoint, body)
        this.tab = 2
        await this.refresh(true)
        return true
      } catch (e) { this.error = message(e); return false } finally { this.busy = false }
    },
    async action(batch: IntakeBatch, command: string) {
      this.busy = true
      this.error = ''
      try {
        await this.$http.post(intakeApi + '/batches/' + batch.id + '/' + command)
        await this.refresh(true)
      } catch (e) { this.error = message(e) } finally { this.busy = false }
    },
    retryBook(id: number) {
      if (!this.bookBatch) return
      this.booksOpen = false
      return this.action(this.bookBatch, 'retry?galleryId=' + id)
    },
    async openBooks(batch: IntakeBatch) {
      try {
        const {data} = await this.$http.get(intakeApi + '/batches/' + batch.id)
        this.batchSkips = data.skipped || []
        this.skipPage = 1
        this.bookPage = 1
        this.bookBatch = data.batch || batch
        this.books = data.books
        this.booksOpen = true
      } catch (e) { this.error = message(e) }
    },
  },
})
</script>

<style scoped>
.intake-page { max-width: 1540px; }
.overview { display: grid; grid-template-columns: repeat(4, minmax(0,1fr)); gap: 12px; padding: 14px 0; font-variant-numeric: tabular-nums; }
.overview > * { display: flex; flex-direction: column; padding: 0 16px; border-left: 1px solid rgba(128,128,128,.25); text-decoration: none; }
.overview > :first-child { padding-left: 0; border: 0; }
.overview span { font-size: 13px; opacity: .8; }
.overview strong { font-size: 22px; font-weight: 500; }
.quick { scroll-margin-top: 88px; overflow-wrap: anywhere; }
.selection.fixed { position: sticky; top: 72px; z-index: 3; box-shadow: 0 5px 5px -5px rgba(0,0,0,.24); }
.results.grid { grid-template-columns: repeat(auto-fill,minmax(min(100%,178px),1fr)); gap: 12px; }
.search-bar { display: grid; align-items: start; grid-template-columns: minmax(0, 1fr) 120px auto; gap: 12px; scroll-margin-top: 80px; }
.actions { gap: 10px 16px; }
.results { display: grid; grid-template-columns: repeat(auto-fill, minmax(min(100%, 410px), 1fr)); gap: 16px; }
.loading { opacity: .55; pointer-events: none; }
.empty { padding: 64px 10px; text-align: center; }
.muted { opacity: .72; }
.task-title { min-width: 0; overflow-wrap: anywhere; }
@media (max-width: 600px) {
  .overview { grid-template-columns: 1fr 1fr; }
  .overview > :nth-child(odd) { padding-left: 0; border: 0; }
  .overview strong { font-size: 19px; }
  .selection.fixed { top: 56px; }
  .selection.fixed .text-caption { display: none; }
  .results.grid { grid-template-columns: repeat(2,minmax(0,1fr)); gap: 8px; }
  .search-bar { grid-template-columns: minmax(0, 1fr) auto; gap: 10px; }
  .search-bar > :nth-child(2) { grid-row: 2; grid-column: 1 / -1; }
  .search-bar button[type="submit"] { grid-row: 1; grid-column: 2; min-width: 44px; padding: 0 10px; }
  .actions { gap: 8px; }
  .results { gap: 10px; }
  .empty { padding: 36px 0; }
}
</style>
