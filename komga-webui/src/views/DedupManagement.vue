<template>
  <v-container fluid class="dedup pa-3 pa-sm-6">
    <header class="line">
      <h1 class="text-h5 font-weight-medium">{{ $t('dedup.title') }}</h1>
      <v-spacer/>
      <v-btn outlined small :disabled="busy || !settings.libraryId" @click="preview">
        <v-icon left small>mdi-file-search-outline</v-icon>全库预演
      </v-btn>
      <v-btn icon aria-label="自动处理设置" @click="edit"><v-icon>mdi-cog-outline</v-icon></v-btn>
      <v-btn icon aria-label="刷新记录" :loading="loading" @click="refresh"><v-icon>mdi-refresh</v-icon></v-btn>
    </header>
    <div class="line mt-2 mb-5 text-body-2 text--secondary">
      <v-icon small :color="settings.enabled ? 'success' : 'grey'">mdi-circle</v-icon>
      {{ settings.enabled ? '自动记录已开启' : '自动处理暂停' }}
      <span>·</span>
      {{ settings.physical ? '复核通过后立即清理正文完全被覆盖的文件' : '物理清理已关闭' }}
      <v-spacer/>
      <v-btn small text :to="{name: 'works'}">作品档案<v-icon right small>mdi-arrow-right</v-icon></v-btn>
    </div>
    <v-alert v-if="error" dense type="error" text dismissible @input="error = ''">{{ error }}</v-alert>
    <v-alert v-if="notice" dense type="success" text dismissible @input="notice = ''">{{ notice }}</v-alert>
    <div class="summary mb-4">
      <div v-for="metric in metrics" :key="metric.label">
        <div class="text-caption text--secondary">{{ metric.label }}</div>
        <strong class="text-h6" :class="metric.alert ? 'error--text' : ''">{{ metric.value }}</strong>
      </div>
    </div>
    <v-tabs v-model="tab" show-arrows>
      <v-tab v-for="item in filters" :key="item.id">{{ item.label }}</v-tab>
    </v-tabs>
    <div class="line my-3 text-caption text--secondary">
      <span>共 {{ total }} 条</span>
      <span v-if="stats.pending">· 正在复核 {{ stats.pending }} 本</span>
      <v-spacer/>
      <span v-if="legacy">历史审核仅供查阅</span>
      <span v-else>按最近处理时间排列</span>
    </div>
    <v-progress-linear v-if="loading" indeterminate height="2"/>
    <section v-if="!total && !loading && !error" class="empty text-center text--secondary">
      <v-icon size="36">mdi-check-circle-outline</v-icon>
      <p class="mt-3">{{ filter === 'ERROR' ? '没有执行异常' : '暂无此类记录' }}</p>
    </section>
    <template v-if="legacy">
      <article v-for="item in history" :key="item.id" class="record">
        <div class="line text-caption">{{ date(item.completed || item.created) }} · {{ $t('dedup.mode.' + item.mode) }}</div>
        <dedup-resolution-result :resolution="item"/>
      </article>
    </template>
    <template v-else>
      <article v-for="item in rows" :key="item.id" class="record">
        <div class="line text-caption text--secondary">
          <v-chip small label outlined :color="color(item)">{{ states[item.state] || item.state }}</v-chip>
          <span>{{ reasons[item.reason] || item.reason }}</span>
          <span v-if="item.galleryId">#{{ item.galleryId }}</span>
          <v-spacer/>
          <time>{{ date(item.updatedAt) }}</time>
        </div>
        <div class="comparison my-3">
          <div v-for="side in sides(item)" :key="side.label" class="book">
            <div class="text-caption text--secondary">{{ side.label }}</div>
            <div class="font-weight-medium book-title">{{ side.title }}</div>
            <template v-if="item.matched">
              <div class="line text-caption mt-2">
                <v-progress-linear :value="percent(item.matched, side.pages)" rounded height="5"/>
                <span>{{ item.matched }}/{{ side.pages }} 页 · {{ percent(item.matched, side.pages) }}%</span>
              </div>
            </template>
          </div>
        </div>
        <div v-if="item.error" class="error--text text-body-2 mb-2">{{ item.error }}</div>
        <div class="line text-caption text--secondary">
          <span v-if="item.matched">精确匹配 {{ item.exact }} 页 · 画面匹配 {{ item.matched - item.exact }} 页</span>
          <span v-else>{{ item.reason === 'METADATA' ? '原题、作者、页数与封面匹配' : '已确认同一作品' }}</span>
          <span v-if="item.bytes">· {{ formatSize(item.bytes) }}</span>
          <v-spacer/>
          <v-btn v-if="['QUEUED','ERROR','FILTERED','SKIPPED'].includes(item.state)" small text color="primary" :disabled="busy" @click="keep(item)">
            {{ item.state === 'SKIPPED' ? '撤销跳过' : '撤销并保留' }}
          </v-btn>
          <v-btn v-if="item.state === 'ERROR' && settings.physical" small text :disabled="busy" @click="retry = item">重新评估</v-btn>
          <v-btn v-if="item.galleryId && ['DELETED','SKIPPED'].includes(item.state)" small outlined :disabled="busy" @click="forceId = item.galleryId">强制重新收录</v-btn>
        </div>
      </article>
    </template>
    <v-pagination v-if="total > size" v-model="page" class="my-4" :length="Math.ceil(total / size)" :total-visible="6" @input="load"/>
    <v-dialog v-model="editing" max-width="460">
      <v-card>
        <v-card-title>自动处理设置</v-card-title>
        <v-card-text>
          <v-select v-if="!settings.libraryId" v-model="draft.libraryId" label="书库" :items="$store.getters.getLibraries" item-text="name" item-value="id"/>
          <v-switch v-model="draft.enabled" label="自动评估并记录重复内容" hide-details/>
          <v-switch v-model="draft.physical" :disabled="!draft.enabled" label="立即清理完全重复的文件"/>
          <p>推荐与采集始终按正文过滤。关闭自动处理会停止后台记录和文件清理。</p>
          <v-alert v-if="draft.physical && draft.enabled" type="warning" dense text>保存后将立即执行。至少 5 页有效正文由同一在库版本 100% 覆盖时，允许画面匹配。物理删除不可撤销。</v-alert>
        </v-card-text>
        <v-card-actions><v-spacer/><v-btn text @click="editing = false">取消</v-btn>
          <v-btn text :color="draft.enabled && draft.physical ? 'error' : 'primary'" :disabled="!draft.libraryId" :loading="busy" @click="save">
            {{ draft.enabled && draft.physical ? '保存并启用清理' : '保存' }}
          </v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
    <v-dialog :value="!!previewData" max-width="480" @input="previewData = null">
      <v-card v-if="previewData">
        <v-card-title>全库预演</v-card-title>
        <v-card-text>
          <p>将过滤 {{ previewData.filtered }} 本，其中 {{ previewData.candidates }} 本符合清理条件，预计释放 {{ formatSize(previewData.bytes) }}。</p>
          <p>预演不会改动书库。{{ settings.physical ? '正式执行会复核并立即删除符合条件的文件。' : '当前已关闭物理清理。' }}</p>
        </v-card-text>
        <v-card-actions><v-spacer/><v-btn text @click="previewData = null">关闭</v-btn>
          <v-btn v-if="settings.enabled" text :color="settings.physical ? 'error' : 'primary'" :loading="busy" @click="run">{{ settings.physical ? '复核并立即清理' : '更新记录' }}</v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
    <v-dialog :value="!!forceId || !!retry" max-width="440" @input="cancel">
      <v-card>
        <v-card-title>{{ retry ? '重新评估异常记录？' : '强制重新收录 #' + forceId + '？' }}</v-card-title>
        <v-card-text>{{ retry ? '重新检查当前文件和保护状态，复核通过会立即删除重复文件。' : '重新下载并保护新文件。已删除的原文件无法撤销删除。' }}</v-card-text>
        <v-card-actions><v-spacer/><v-btn text @click="cancel">取消</v-btn>
          <v-btn text :color="retry ? 'error' : 'primary'" :loading="busy" @click="confirm">{{ retry ? '复核并清理' : '确认收录' }}</v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
  </v-container>
</template>

<script lang="ts">
import Vue from 'vue'
import {formatSize} from '@/services/content'
import {intakeApi} from '@/services/nhentai'
import {DedupResolutionDto} from '@/types/komga-dedup'
import DedupResolutionResult from '@/components/dedup/DedupResolutionResult.vue'

const api = '/api/v1/dedup/automation'
interface Entry {
  id: string, title: string, targetTitle: string, reason: string, state: string, updatedAt: Date | string, error?: string,
  matched: number, pages: number, targetPages: number, exact: number, galleryId?: number, bytes: number,
}
interface Preview { filtered: number, candidates: number, bytes: number }
const empty = () => ({libraryId: '', enabled: false, physical: false})
const filters = [
  {id: 'ALL', label: '全部记录'}, {id: 'FILTERED', label: '推荐已过滤'}, {id: 'SKIPPED', label: '采集已跳过'},
  {id: 'DELETED', label: '已自动删除'}, {id: 'KEPT', label: '人工保留'}, {id: 'ERROR', label: '执行异常'}, {id: 'LEGACY', label: '历史审核'},
]

export default Vue.extend({
  name: 'DedupManagement',
  components: {DedupResolutionResult},
  data: () => ({
    settings: empty(), draft: empty(), editing: false, tab: 0, page: 1, size: 40, total: 0, timer: 0, token: 0,
    error: '', notice: '', loading: false, busy: false, filters, rows: [] as Entry[], history: [] as DedupResolutionDto[],
    previewData: null as Preview | null, retry: null as Entry | null, forceId: 0,
    stats: {filtered: 0, skipped: 0, deleted: 0, bytes: 0, pending: 0, errors: 0},
    states: {FILTERED: '推荐已过滤', QUEUED: '待复核', DELETING: '清理中', DELETED: '已自动删除', SKIPPED: '采集已跳过',
      KEPT: '人工保留', RELEASED: '已失效', ABSENT: '待同步', ERROR: '执行异常', UNCERTAIN: '删除结果待核对'} as Record<string, string>,
    reasons: {IDENTICAL: '文件相同', HISTORY_CONTAINS: '包含已读或不感兴趣的短篇', READ: '与已读内容重合', DISLIKE: '不感兴趣',
      WORK: '同一作品', OVERLAP: '与保留版本重合', METADATA: '下载前识别'} as Record<string, string>,
  }),
  computed: {
    filter(): string { return filters[this.tab]?.id || 'ALL' },
    legacy(): boolean { return this.filter === 'LEGACY' },
    metrics(): {label: string, value: number | string, alert?: boolean}[] {
      const s = this.stats
      return [{label: '累计过滤', value: s.filtered}, {label: '跳过入库', value: s.skipped}, {label: '已自动删除', value: s.deleted},
        {label: '释放空间', value: formatSize(s.bytes)}, {label: '执行异常', value: s.errors, alert: s.errors > 0}]
    },
  },
  watch: {tab() { this.page = 1; this.load() }},
  mounted() { this.refresh() },
  beforeDestroy() { this.token++; window.clearTimeout(this.timer) },
  methods: {
    formatSize,
    percent(n: number, total: number) { return total ? Math.floor(n * 1000 / total) / 10 : 0 },
    color(item: Entry) { return item.error ? 'error' : item.state === 'KEPT' ? 'success' : item.state === 'DELETED' ? 'warning' : 'primary' },
    date(value?: Date | string | null) {
      if (!value) return ''
      return (value instanceof Date ? value : new Date(value)).toLocaleString()
    },
    sides(item: Entry) {
      return [{label: '候选版本', title: item.title, pages: item.pages}, {label: '对照版本', title: item.targetTitle, pages: item.targetPages}]
    },
    cancel() { this.forceId = 0; this.retry = null },
    refresh() {
      this.$http.get(api + '/settings').then(({data}) => { this.settings = data }).catch(() => { this.error = '无法加载自动处理设置' })
      this.load()
    },
    async load() {
      const token = ++this.token
      window.clearTimeout(this.timer)
      this.loading = true
      try {
        const {page, size, filter} = this
        if (this.legacy) {
          const result = await this.$komgaDedup.getResolutions(page - 1, size)
          if (token !== this.token) return
          this.history = result.content
          this.total = result.totalElements
        } else {
          const {data} = await this.$http.get(api + '/records', {params: {filter, page: page - 1, size}})
          if (token !== this.token) return
          this.rows = data.items
          this.total = data.total
          this.stats = data.stats
          if (!this.rows.length && page > 1) { this.page = 1; this.load(); return }
          if (this.stats.pending) this.timer = window.setTimeout(this.refresh, 4000)
        }
      } catch { this.error = '无法获取处理记录' } finally { if (token === this.token) this.loading = false }
    },
    async perform(action: () => Promise<void>) {
      if (this.busy) return
      this.error = ''; this.notice = ''; this.busy = true
      try { await action() } catch (e: any) { this.error = e?.response?.data?.message || '操作失败，请刷新后重试' }
      finally { this.busy = false }
    },
    edit() { this.draft = {...this.settings}; this.editing = true },
    save() { return this.perform(async () => {
      await this.$http.put(api + '/settings', {...this.draft, physical: this.draft.enabled && this.draft.physical})
      this.editing = false; this.refresh()
    }) },
    preview() { return this.perform(async () => {
      this.previewData = (await this.$http.post(api + '/runs', {libraryId: this.settings.libraryId, dryRun: true})).data
    }) },
    run() { return this.perform(async () => {
      await this.$http.post(api + '/runs', {libraryId: this.settings.libraryId, dryRun: false})
      this.previewData = null; this.refresh()
    }) },
    keep(item: Entry) { return this.perform(async () => {
      await this.$http.post(api + '/records/' + item.id + '/keep')
      this.notice = item.state === 'SKIPPED' ? '已撤销跳过，可以重新收录' : '已保护此版本'
      this.refresh()
    }) },
    confirm() { return this.perform(async () => {
      if (this.retry) await this.$http.post(api + '/records/' + this.retry.id + '/retry')
      else {
        await this.$http.post(intakeApi + '/batches', {query: String(this.forceId), ids: [this.forceId], force: true})
        this.notice = '已提交强制收录任务'
      }
      this.cancel(); this.refresh()
    }) },
  },
})
</script>

<style scoped>
.dedup { max-width: 1180px; }
.line { display:flex; flex-wrap:wrap; align-items:center; gap:8px; }
.summary { display:grid; grid-template-columns:repeat(5, 1fr); gap:12px; }
.summary > div { background:rgba(127,127,127,.08); border-radius:8px; padding:12px 16px; }
.record { padding:18px 0; border-top:1px solid rgba(127,127,127,.24); }
.comparison { display:grid; grid-template-columns:1fr 1fr; gap:24px; }
.book { min-width:0; }
.book-title { overflow-wrap:anywhere; }
.comparison .v-progress-linear { flex:1; min-width:36px; }
.empty { padding:84px 12px; }
@media(max-width:640px) {
  .summary { grid-template-columns:repeat(3, 1fr); gap:6px; }
  .summary > div { padding:8px; }
  .comparison { grid-template-columns:1fr; gap:10px; }
  header.line { gap:3px; }
  header .text-h5 { font-size:1.15rem !important; }
}
</style>
