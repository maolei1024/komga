<template>
  <div>
    <v-card outlined class="pa-4 pa-sm-6">
      <form @submit.prevent>
        <div class="d-flex align-center mb-4">
          <h2 class="text-subtitle-1 font-weight-bold">{{ plan.id ? '编辑方案 · ' + plan.name : '按新增数量补书' }}</h2>
          <v-spacer/>
          <v-btn v-if="plan.id" small text @click="reset()">退出编辑</v-btn>
        </div>
        <div class="query-row">
          <nhentai-query-input ref="terms" :value="plan.query" label="搜索条件" :labels="labels" @input="updateQuery"/>
          <v-select v-model="plan.sort" dense outlined hide-details label="排序" :items="sorts"/>
        </div>
        <nhentai-filters ref="filters" v-model="plan.filters" class="mt-4" :labels="labels" :chinese="hasChinese(plan.query)" @chinese="setChinese"/>
        <v-divider class="my-5"/>
        <div class="amount">
          <span class="text-body-2 font-weight-medium">新增可推荐</span>
          <div class="choices">
            <v-btn v-for="n in [25, 50, 100, 200]" :key="n" :color="plan.goal === n ? 'primary' : undefined"
                   depressed :outlined="plan.goal !== n" :aria-pressed="plan.goal === n" @click="plan.goal = n">{{ n }}</v-btn>
          </div>
          <v-text-field v-model.number="plan.goal" type="number" dense outlined hide-details min="1" max="10000" suffix="本" label="自定义数量"/>
          <v-text-field :value="plan.maxDownloads || ''" type="number" dense outlined hide-details :min="plan.goal || 1" max="100000"
                        clearable label="最多下载次数" placeholder="不限" persistent-placeholder @input="plan.maxDownloads = Number($event) || 0"/>
        </div>
        <p v-if="!validAmount" class="text-caption error--text mt-2 mb-0">目标为 1 至 10,000 本。下载次数上限请留空或填写不小于目标的整数，最多 100,000 次。</p>
        <p class="text-body-2 muted mt-4 mb-5">去重和入库分析后才计数。跳过、失败和替换已有版本都不占名额，未达标会继续翻页，直到候选用完或达到下载次数上限。</p>
        <div class="d-flex flex-wrap align-center actions">
          <v-btn type="button" color="primary" depressed :disabled="!canSubmit || !configured" @click="prepare(start)"><v-icon left small>mdi-play</v-icon>开始补书</v-btn>
          <v-btn outlined :disabled="!canSubmit || !hasLibrary" @click="prepare(openSave)">{{ plan.id ? '保存修改' : '保存为方案' }}</v-btn>
          <v-btn text color="primary" :disabled="!canSearch" @click="prepare(preview)">预览候选并手选<v-icon small right>mdi-arrow-right</v-icon></v-btn>
        </div>
      </form>
    </v-card>

    <h2 class="text-subtitle-1 font-weight-bold mt-6 mb-2">我的方案</h2>
    <div v-if="loading" class="text-body-2 muted">正在读取方案…</div>
    <div v-else-if="!plans.length" class="text-body-2 muted">保存常用条件和目标数量，下次可在这里直接开始。</div>
    <div class="plan-list">
      <v-card v-for="item in plans" :key="item.id" outlined class="pa-4 d-flex flex-column">
        <div class="d-flex align-center">
          <strong class="mr-auto">{{ item.name }}</strong>
          <v-btn small icon aria-label="编辑方案" @click="edit(item)"><v-icon small>mdi-pencil-outline</v-icon></v-btn>
          <v-btn small icon aria-label="删除方案" @click="removing = item"><v-icon small>mdi-delete-outline</v-icon></v-btn>
        </div>
        <div class="text-body-2 mt-2" :title="item.query">{{ labels.describe(item.query) }}</div>
        <div class="text-caption muted mt-1 mb-4">{{ conditions(item) }}</div>
        <div class="d-flex flex-wrap align-center mt-auto actions">
          <div class="text-caption muted mr-auto">{{ item.lastRun ? '上次 ' + time(item.lastRun) + ' · 新增 ' + item.lastAdded + ' 本' : '尚未运行' }}</div>
          <v-btn small depressed color="primary" :disabled="!configured || busy" @click="$emit('run', item.id)">补 {{ item.goal }} 本</v-btn>
        </div>
      </v-card>
    </div>

    <v-dialog v-model="naming" max-width="420">
      <v-card>
        <v-card-title>{{ plan.id ? '保存修改' : '保存为方案' }}</v-card-title>
        <v-card-text>
          <v-text-field v-model="name" maxlength="64" label="方案名称" outlined dense hide-details @keydown.enter.prevent="save"/>
          <div class="text-body-2 mt-3">{{ labels.describe(effectiveQuery) }} · {{ conditions(plan) }} · 新增 {{ plan.goal }} 本</div>
        </v-card-text>
        <v-card-actions><v-spacer/><v-btn text @click="naming = false">取消</v-btn>
          <v-btn depressed color="primary" :disabled="!name || !name.trim() || busy" @click="save">保存</v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
    <v-dialog :value="!!removing" max-width="420" @input="removing = null">
      <v-card v-if="removing">
        <v-card-title>删除方案「{{ removing.name }}」？</v-card-title>
        <v-card-text>已创建的任务和入库作品会保留。</v-card-text>
        <v-card-actions><v-spacer/><v-btn text @click="removing = null">取消</v-btn>
          <v-btn text color="error" :disabled="busy" @click="remove">删除</v-btn></v-card-actions>
      </v-card>
    </v-dialog>
  </div>
</template>

<script lang="ts">
import Vue, {PropType} from 'vue'
import {IntakePlan, newPlan, validFilters} from '@/services/nhentai'
import NhentaiFilters from '@/components/NhentaiFilters.vue'
import NhentaiQueryInput from '@/components/NhentaiQueryInput.vue'
import {effectiveQuery, hasChinese, SearchEditor, syncChinese, TagLabels, TermEditor} from '@/services/nhentai-query'

export default Vue.extend({
  name: 'NhentaiQuick',
  components: {NhentaiFilters, NhentaiQueryInput},
  props: {
    labels: {type: Object as PropType<TagLabels>, default: () => new TagLabels()},
    plans: {type: Array as PropType<IntakePlan[]>, required: true},
    configured: Boolean, hasLibrary: Boolean, loading: Boolean, busy: Boolean, sorts: Array,
  },
  data: () => ({plan: newPlan(), naming: false, name: '', removing: null as IntakePlan | null}),
  computed: {
    effectiveQuery(): string { return effectiveQuery(this.plan.query, this.plan.filters.chineseOnly) },
    canSearch(): boolean { return !this.busy && !!this.effectiveQuery && validFilters(this.plan.filters) },
    validAmount(): boolean {
      const {goal, maxDownloads} = this.plan
      return Number.isInteger(goal) && goal > 0 && goal <= 10000 && Number.isInteger(maxDownloads)
        && (!maxDownloads || (maxDownloads >= goal && maxDownloads <= 100000))
    },
    canSubmit(): boolean { return this.canSearch && this.validAmount },
  },
  methods: {
    hasChinese,
    updateQuery(value: string) {
      this.plan.filters.chineseOnly = syncChinese(this.plan.query, value, this.plan.filters.chineseOnly)
      this.plan.query = value
    },
    setChinese(on: boolean) {
      (this.$refs.terms as SearchEditor).setChinese(on)
      this.plan.filters.chineseOnly = on
    },
    async prepare(action: () => void) {
      if (!await (this.$refs.terms as TermEditor).commit() || !await (this.$refs.filters as TermEditor).commit()) return
      await this.$nextTick()
      if (this.canSearch) action()
    },
    time(at: number): string { return new Date(at).toLocaleString() },
    conditions({query, sort, filters: f, maxDownloads}: IntakePlan): string {
      return [sort === 'date' ? '最新' : '热门', f.chineseOnly && !hasChinese(query) && '中文', f.minPages && '至少 ' + f.minPages + ' 页',
        f.maxPages && '至多 ' + f.maxPages + ' 页', f.minFavorites && '收藏 ≥ ' + f.minFavorites, f.excludeTags && '排除 ' + this.labels.describe(f.excludeTags, true),
        maxDownloads && '最多下载 ' + maxDownloads + ' 次'].filter(Boolean).join(' · ')
    },
    edit(item: IntakePlan) {
      this.plan = {...item, filters: {...item.filters}}
      this.$el.scrollIntoView?.({block: 'start'})
    },
    reset(deletedId?: string) {
      if (!deletedId || this.plan.id === deletedId) this.plan = newPlan()
    },
    openSave() {
      this.name = this.plan.name || this.labels.describe(this.effectiveQuery).slice(0, 64)
      this.naming = true
    },
    save() {
      if (!this.name?.trim() || !this.canSubmit) return
      const {id, sort, filters, goal, maxDownloads} = this.plan
      this.$emit('save', {id, name: this.name.trim(), query: this.effectiveQuery, sort, filters, goal, maxDownloads})
      this.naming = false
    },
    remove() {
      if (!this.removing) return
      this.$emit('remove', this.removing.id)
      this.removing = null
    },
    preview() { this.$emit('preview', {...this.plan, query: this.effectiveQuery}) },
    start() {
      if (!this.canSubmit || !this.configured) return
      const {sort, filters, goal, maxDownloads} = this.plan
      this.$emit('start', {query: this.effectiveQuery, sort, filters, goal, maxDownloads})
    },
  },
})
</script>

<style scoped>
.query-row { display: grid; align-items: start; grid-template-columns: minmax(0,1fr) 120px; gap: 12px; }
.amount { display: grid; align-items: center; grid-template-columns: auto minmax(232px, 360px) minmax(118px,140px) minmax(150px,200px); justify-content: start; gap: 14px; }
.choices { display: flex; gap: 6px; }
.choices .v-btn { flex: 1; min-width: 46px; padding: 0 10px; }
.actions { gap: 10px; }
.plan-list { display: grid; grid-template-columns: repeat(auto-fill,minmax(min(100%,360px),1fr)); gap: 16px; overflow-wrap: anywhere; }
.muted { opacity: .73; }
@media (max-width: 1080px) {
  .amount { grid-template-columns: minmax(112px, 1fr) minmax(150px, 1fr); gap: 12px; }
  .amount > span, .choices { grid-column: 1 / -1; }
}
@media (max-width: 600px) {
  .query-row { grid-template-columns: minmax(0,1fr); gap: 14px; }
  .amount { grid-template-columns: minmax(0,1fr) minmax(0,1.3fr); gap: 12px 8px; }
}
</style>
