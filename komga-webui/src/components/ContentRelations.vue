<template>
  <div class="my-3">
    <article v-for="row in items" :key="row.first + row.second" class="pair">
      <div class="side" v-for="left in [true, false]" :key="String(left)">
        <router-link v-if="left ? row.leftBook : row.rightBook" :to="{name: 'browse-book', params: {bookId: left ? row.leftBook : row.rightBook}}">
          {{ left ? row.leftTitle : row.rightTitle }}
        </router-link>
        <span v-else>{{ left ? row.leftTitle : row.rightTitle }} · 不在库</span>
        <div class="text-caption">
          {{ row.matched }} / {{ left ? row.leftPages : row.rightPages }} 页匹配
          <strong v-if="left ? row.leftPages : row.rightPages">{{ percent(row, left) }}</strong>
        </div>
        <div class="text-caption text--secondary">{{ differences(row, left) }}</div>
      </div>
      <div class="actions">
        <span class="text-caption mr-3">{{ labels[row.decision] }}</span>
        <v-btn v-for="(label, code) in choices" :key="code" small text color="primary" :disabled="saving || code === row.decision" @click="choose(row, code)">{{ label }}</v-btn>
      </div>
    </article>
    <v-alert v-if="error" type="error" dense text>{{ error }}</v-alert>
  </div>
</template>

<script lang="ts">
import Vue, {PropType} from 'vue'
import {differences, Relation, worksApi} from '@/services/content'

const choices: Record<string, string> = {SAME: '同一作品', BOTH: '同作保留两版', PARTIAL: '部分重叠', DISTINCT: '不同作品'}

export default Vue.extend({
  props: {items: {type: Array as PropType<Relation[]>, required: true}},
  data: () => ({saving: false, error: '', choices, labels: {...choices, AUTO: '自动比对', PRESERVE: '人工保留'}}),
  methods: {
    differences,
    percent(row: Relation, left: boolean) {
      return (row.matched * 100 / (left ? row.leftPages : row.rightPages)).toFixed(1) + '%'
    },
    async choose(row: Relation, decision: string) {
      this.saving = true
      this.error = ''
      try {
        await this.$http.put(worksApi + '/relations', {first: row.first, second: row.second, decision})
        this.$emit('changed')
      } catch {
        this.error = '保存失败，请刷新后重试'
      } finally { this.saving = false }
    },
  },
})
</script>

<style scoped>
.pair { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; padding: 18px 0; border-bottom: 1px solid rgba(128,128,128,.25) }
.side { overflow-wrap: anywhere; max-height: 160px; overflow: auto }
.actions { grid-column: 1 / -1; display: flex; flex-wrap: wrap; align-items: center }
@media (max-width: 600px) { .pair { grid-template-columns: minmax(0, 1fr) } }
</style>
