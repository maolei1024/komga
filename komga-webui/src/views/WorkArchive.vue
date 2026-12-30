<template>
  <v-container fluid class="archive pa-3 pa-sm-6">
    <header class="line">
      <h1 class="text-h5 font-weight-medium">作品档案</h1>
      <v-spacer/>
      <v-btn text small @click="showJobs = !showJobs"><v-icon small left>mdi-progress-clock</v-icon>任务记录</v-btn>
      <v-btn icon aria-label="刷新" @click="refresh"><v-icon>mdi-refresh</v-icon></v-btn>
    </header>
    <v-alert v-if="error" dense type="error" text dismissible @input="error = ''">{{ error }}</v-alert>
    <v-alert v-if="notice" dense text type="success" dismissible @input="notice = ''">{{ notice }}</v-alert>
    <section v-if="showJobs" class="jobs">
      <div class="line mb-2">
        <v-btn small outlined :disabled="busy || indexing" @click="startIndex(false)">补齐缺失指纹</v-btn>
        <v-btn small text :disabled="busy || indexing" @click="confirmRebuild = true">全库重新校验</v-btn>
      </div>
      <div v-for="job in jobs" :key="job.id" class="line py-1">
        <strong>{{ job.kind === 'CLEANUP' ? '释放空间' : job.kind === 'INDEX' ? '补齐指纹' : '重新校验' }}</strong>
        <span>{{ jobLabel[job.state] }} · {{ job.done }} / {{ job.total }}</span>
        <v-spacer/>
        <v-btn v-if="job.failed" text small color="error" @click="showErrors(job)">失败 {{ job.failed }}</v-btn>
        <v-btn v-if="job.state === 'FAILED'" text small @click="change(job, 'retry')">重试未完成项</v-btn>
        <v-btn v-else-if="job.state === 'PAUSED'" text small @click="change(job, 'resume')">继续</v-btn>
        <v-btn v-else-if="job.kind !== 'CLEANUP' && job.state === 'RUNNING'" text small @click="change(job, 'pause')">暂停</v-btn>
      </div>
    </section>
    <v-tabs v-model="tab" show-arrows class="mt-2">
      <v-tab>释放空间</v-tab><v-tab>历史作品</v-tab><v-tab>补书跳过记录</v-tab>
    </v-tabs>
    <div v-if="tab !== 2" class="line my-4">
      <v-text-field v-model="search" dense outlined hide-details clearable prepend-inner-icon="mdi-magnify"
                    label="搜索标题、作者或来源 ID" @keyup.enter="find" @click:clear="clearSearch"/>
      <v-btn depressed color="primary" :disabled="loading" @click="find">搜索</v-btn>
      <v-select v-model="sort" class="sort" dense outlined hide-details :items="sorts" label="排序" @change="find"/>
    </div>
    <div v-if="!tab" class="line">
      <strong>可清理 {{ total }} 本 · {{ formatSize(bytes) }}</strong>
      <v-spacer/>
      <v-btn small text :disabled="!rows.length" @click="selectPage">全选本页</v-btn>
      <v-btn small text :disabled="!selected.length" @click="selected = []">取消选择</v-btn>
    </div>
    <v-progress-linear v-if="loading" indeterminate class="my-2"/>
    <p v-else-if="!total" class="text--secondary my-10 text-center">{{ empty }}</p>
    <template v-if="tab !== 2">
      <article v-for="row in rows" :key="row.editionId" class="entry">
        <v-checkbox v-if="!tab" v-model="selected" :value="row" :aria-label="'选择 ' + row.title"
                    :value-comparator="same" hide-details class="ma-0 pa-0" :disabled="busy"/>
        <img v-if="row.bookId" :src="bookThumbnailUrl(row.bookId)" loading="lazy" alt=""/>
        <v-icon v-else class="absent">mdi-book-outline</v-icon>
        <div class="entry-main">
          <button type="button" class="text-left font-weight-medium" @click="open(row)">{{ row.title }}</button>
          <v-icon v-if="row.preference === 'LIKE'" small color="pink" title="喜欢">mdi-heart</v-icon>
          <span v-if="row.preference === 'DISLIKE'" class="text-caption"> · 不感兴趣</span>
          <div class="text-caption text--secondary">{{ author(row) }} · {{ row.pages }} 页 · {{ row.completedAt ? '已读 ' + date(row.completedAt) : '未读' }}</div>
          <div v-if="tab" class="text-caption">{{ row.sources ? '#' + row.sources : '无来源 ID' }} · {{ status(row) }}</div>
        </div>
        <span class="text-body-2" v-if="row.bookId">{{ formatSize(row.bytes) }}</span>
        <v-btn icon :aria-label="'查看 ' + row.title" @click="open(row)"><v-icon>mdi-chevron-right</v-icon></v-btn>
      </article>
    </template>
    <template v-else>
      <article v-for="skip in skips" :key="skip.galleryId" class="line entry">
        <div class="entry-main">
          <strong>{{ skip.title || '#' + skip.galleryId }}</strong>
          <div class="text-caption">{{ skipLabel(skip.reason) }} · {{ skip.detail }} · #{{ skip.galleryId }}</div>
          <div class="text-caption text--secondary">匹配《{{ skip.target }}》</div>
        </div>
        <v-btn text small :disabled="busy || !!skip.revoked" @click="revoke(skip)">{{ skip.revoked ? '已撤销' : '撤销跳过' }}</v-btn>
        <v-btn outlined small :disabled="busy" @click="forceId = skip.galleryId">强制收录</v-btn>
      </article>
    </template>
    <v-pagination v-if="total > 40" v-model="page" :length="Math.ceil(total / 40)" :total-visible="6" class="my-4" @input="load"/>
    <footer v-if="!tab && selected.length" class="line elevation-3">
      <strong>已选 {{ selected.length }} 本 · {{ formatSize(selectedBytes) }}</strong>
      <v-spacer/>
      <v-btn depressed color="error" :disabled="busy || deleting" @click="confirmDelete = true">删除所选</v-btn>
    </footer>
    <v-dialog v-model="confirmDelete" max-width="430">
      <v-card>
        <v-card-title>删除所选的 {{ selected.length }} 本漫画？</v-card-title>
        <v-card-text>将永久删除 CBZ，预计释放 {{ formatSize(selectedBytes) }}。保留作品指纹、来源和已读记录。
          <p v-if="liked" class="mt-2 error--text">所选包含 {{ liked }} 本喜欢的漫画。</p>
        </v-card-text>
        <v-card-actions><v-spacer/><v-btn text @click="confirmDelete = false">取消</v-btn>
          <v-btn depressed color="error" :loading="busy" @click="remove">确认删除</v-btn></v-card-actions>
      </v-card>
    </v-dialog>
    <v-dialog :value="!!detail" max-width="720" scrollable @input="detail = undefined">
      <v-card v-if="detail">
        <v-card-title>作品详情</v-card-title>
        <v-card-text>
          <div class="my-3" v-for="version in versions" :key="version.editionId">
            <strong>{{ version.title }}</strong>
            <p>{{ version.pages }} 页 · {{ version.bookId ? '在库' : '不在库' }} · {{ version.sources || '无来源 ID' }}</p>
            <v-btn v-if="version.bookId" small text color="primary" :to="{name: 'browse-book', params: {bookId: version.bookId}}">打开书籍</v-btn>
            <template v-else-if="version.sources">
              <v-btn v-for="id in version.sources.split(',')" :key="id" small text color="primary" @click="forceId = Number(id)">重新收录 #{{ id }}</v-btn>
            </template>
          </div>
          <div v-for="s in relatedSkips" :key="s.galleryId">#{{ s.galleryId }} · {{ s.detail }} {{ s.revoked ? '（已撤销）' : '' }}</div>
          <content-relations :items="relations" @changed="reloadDetail"/>
        </v-card-text>
        <v-card-actions>
          <v-btn text color="primary" :disabled="busy" @click="read">{{ detail.completedAt ? '撤销已读记忆' : '记录为已读' }}</v-btn>
          <v-spacer/><v-btn text @click="detail = undefined">关闭</v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
    <v-dialog v-model="confirmRebuild" max-width="420">
      <v-card><v-card-title>重新读取全库 CBZ？</v-card-title><v-card-text>这会产生较多云盘读取，期间可以暂停。</v-card-text>
        <v-card-actions><v-spacer/><v-btn text @click="confirmRebuild = false">取消</v-btn><v-btn text color="primary" @click="startIndex(true)">开始</v-btn></v-card-actions></v-card>
    </v-dialog>
    <v-dialog :value="!!forceId" max-width="420" @input="forceId = 0">
      <v-card><v-card-title>强制收录 #{{ forceId }}？</v-card-title><v-card-text>本次下载会绕过重复判断，保留原文件和已有的阅读记忆。</v-card-text>
        <v-card-actions><v-spacer/><v-btn text @click="forceId = 0">取消</v-btn><v-btn text color="primary" :loading="busy" @click="force">确认收录</v-btn></v-card-actions></v-card>
    </v-dialog>
    <v-dialog :value="!!failedJob" max-width="620" scrollable @input="failedJob = undefined"><v-card v-if="failedJob">
      <v-card-title>未完成项</v-card-title><v-card-text><p v-for="item in failedJob.errors" :key="item.bookId">{{ item.title || item.bookId }} · {{ item.error }}</p></v-card-text>
      <v-card-actions><v-spacer/><v-btn text @click="failedJob = undefined">关闭</v-btn></v-card-actions></v-card></v-dialog>
  </v-container>
</template>

<script lang="ts">
import Vue from 'vue'
import {format, isValid, parseISO} from 'date-fns'
import {bookThumbnailUrl} from '@/functions/urls'
import {cleanupItems, Edition, formatSize, Job, Relation, Skip, skipLabel, worksApi} from '@/services/content'
import {intakeApi} from '@/services/nhentai'
import ContentRelations from '@/components/ContentRelations.vue'

export default Vue.extend({
  components: {ContentRelations},
  data: () => ({
    tab: 0, page: 1, total: 0, bytes: 0, search: '', query: '', sort: 'date', token: 0, timer: 0,
    sorts: [{text: '最近读完', value: 'date'}, {text: '最早读完', value: 'oldest'}, {text: '文件大小', value: 'size'}],
    jobLabel: {RUNNING: '运行中', DONE: '完成', PAUSED: '暂停', FAILED: '未完成'} as Record<string, string>,
    rows: [] as Edition[], selected: [] as Edition[], skips: [] as Skip[], jobs: [] as Job[],
    detail: undefined as Edition | undefined, versions: [] as Edition[], relations: [] as Relation[], relatedSkips: [] as Skip[],
    error: '', notice: '', busy: false, loading: false, showJobs: false, failedJob: undefined as Job | undefined,
    forceId: 0, confirmDelete: false, confirmRebuild: false,
  }),
  computed: {
    selectedBytes(): number { return this.selected.reduce((sum, item) => sum + item.bytes, 0) },
    liked(): number { return this.selected.filter(item => item.preference === 'LIKE').length },
    indexing(): boolean { return this.jobs.some(j => j.kind !== 'CLEANUP' && ['RUNNING', 'PAUSED'].includes(j.state)) },
    deleting(): boolean { return this.jobs.some(j => j.kind === 'CLEANUP' && j.state === 'RUNNING') },
    empty(): string {
      if (this.query && this.tab !== 2) return '未找到匹配的作品'
      return ['暂无可清理的已读文件，指纹完整的已读漫画会显示在这里。', '暂无作品，可在任务记录中补齐指纹。', '暂无相似作品跳过记录。'][this.tab]
    },
  },
  watch: {
    tab() { this.selected = []; this.clearSearch() },
  },
  mounted() { this.refresh() },
  beforeDestroy() { window.clearTimeout(this.timer); this.token++ },
  methods: {
    bookThumbnailUrl, formatSize, skipLabel,
    same(a: Edition, b: Edition) { return a?.bookId === b?.bookId && a?.hash === b?.hash },
    selectPage() { this.selected.push(...this.rows.filter(row => !this.selected.some(s => this.same(s, row)))) },
    date(value: Date | string) {
      const completed = typeof value === 'string' ? parseISO(value) : value
      return isValid(completed) ? format(completed, 'yyyy-MM-dd') : '日期未知'
    },
    author(row: Edition) { return (JSON.parse(row.authors) as string[]).join('、') || '未知作者' },
    status(row: Edition) {
      if (!row.bookId) return '不在库'
      return ({READY: '在库', FAILED: '指纹失败', PENDING: '生成中'} as Record<string, string>)[row.status] || '待生成'
    },
    clearSearch() { this.search = ''; this.find() },
    find() { this.page = 1; this.query = (this.search || '').trim(); this.selected = []; this.load() },
    refresh() { this.load(); this.loadJobs() },
    async load() {
      const request = ++this.token
      this.loading = true
      this.rows = []
      const params = {query: this.query, page: this.page - 1, sort: this.sort}
      try {
        const {data} = await this.$http.get(worksApi + ['/cleanup', '', '/decisions'][this.tab], {params})
        if (request !== this.token) return
        this.total = data.total
        this.bytes = data.bytes
        if (this.tab === 2) this.skips = data.items
        else this.rows = data.items
        if (this.page > 1 && !data.items.length) { this.page = 1; this.load() }
      } catch { this.error = '无法加载作品档案' } finally { if (request === this.token) this.loading = false }
    },
    async loadJobs() {
      window.clearTimeout(this.timer)
      try {
        const {data} = await this.$http.get(worksApi + '/jobs')
        const running = this.jobs.some(j => j.state === 'RUNNING')
        this.jobs = data
        if (this.jobs.some(j => j.state === 'RUNNING')) this.timer = window.setTimeout(this.loadJobs, 3500)
        else if (running) this.load()
      } catch { this.error = '无法刷新任务状态' }
    },
    async perform(action: () => Promise<void>) {
      if (this.busy) return
      this.busy = true
      this.error = this.notice = ''
      try { await action() } catch (e: any) { this.error = e.response?.data?.message || '操作失败，请刷新后重试' }
      finally { this.busy = false }
    },
    async open(row: Edition) {
      await this.perform(async () => {
        const {data} = await this.$http.get(worksApi + '/' + row.workId)
        this.versions = data.versions
        this.relations = data.relations
        this.relatedSkips = data.skips
        this.detail = row
      })
    },
    reloadDetail() { this.detail = undefined; this.load() },
    read() { this.perform(async () => {
      await this.$http.put(worksApi + '/' + this.detail!.workId + '/state', {completed: !this.detail!.completedAt})
      this.reloadDetail()
    }) },
    startIndex(rebuild: boolean) { this.perform(async () => {
      this.confirmRebuild = false
      await this.$http.post(worksApi + '/index-jobs', {rebuild})
      await this.loadJobs()
    }) },
    change(job: Job, action: string) { this.perform(async () => {
      await this.$http.post(worksApi + (job.kind === 'CLEANUP' ? '/cleanup/' : '/index-jobs/') + job.id + '/' + action)
      await this.loadJobs()
    }) },
    showErrors(job: Job) { this.perform(async () => {
      this.failedJob = (await this.$http.get(worksApi + (job.kind === 'CLEANUP' ? '/cleanup/' : '/index-jobs/') + job.id)).data
    }) },
    remove() { this.perform(async () => {
      await this.$http.post(worksApi + '/cleanup', {items: cleanupItems(this.selected)})
      this.selected = []
      this.confirmDelete = false
      this.showJobs = true
      await this.loadJobs()
      await this.load()
    }) },
    revoke(skip: Skip) { this.perform(async () => {
      await this.$http.post(worksApi + '/decisions/' + skip.galleryId + '/revoke')
      await this.load()
    }) },
    force() { this.perform(async () => {
      await this.$http.post(intakeApi + '/batches', {query: String(this.forceId), ids: [this.forceId], force: true})
      this.forceId = 0
      this.detail = undefined
      this.notice = '已提交，请在外部补书中查看进度。'
    }) },
  },
})
</script>

<style scoped>
.archive { max-width: 1180px; padding-bottom: 80px !important }
.line, .entry { display: flex; align-items: center; gap: 12px }
.line { flex-wrap: wrap }
.sort { max-width: 150px }
.jobs, .entry { padding: 14px 0; border-bottom: 1px solid rgba(128,128,128,.25) }
.entry-main { min-width: 0; flex: 1 1 130px; overflow-wrap: anywhere }
.entry img, .absent { width: 42px; height: 58px; object-fit: cover; border-radius: 3px }
footer { position: sticky; bottom: 10px; padding: 14px; margin-top: 12px; background: var(--v-background-base, #fff); border-radius: 5px }
.theme--dark footer { background: #272727 }
@media (max-width: 600px) {
  .entry { gap: 6px }
  .entry img, .absent { width: 32px; height: 46px }
  .sort { max-width: none }
  footer { padding: 10px; gap: 4px }
}
</style>
