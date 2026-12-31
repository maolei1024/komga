<template>
  <div>
    <div class="filters">
      <v-checkbox dense hide-details class="mt-1 pt-0" label="仅中文" :input-value="chinese || value.chineseOnly" @change="$emit('chinese', !!$event)"/>
      <v-text-field v-for="field in fields" :key="field.key" dense hide-details outlined clearable type="number" min="0"
                    :label="field.label" :value="value[field.key] || ''" @input="update(field.key, Number($event) || 0)"/>
      <nhentai-query-input ref="excluded" class="exclude" exclude :labels="labels" label="排除标签" :value="value.excludeTags" @input="update('excludeTags', $event)"/>
    </div>
    <div v-if="!validFilters(value)" class="text-caption error--text mt-1">页数需在 0 到 10,000 之间，最高页数不能低于最低页数。收藏数请填非负整数。</div>
  </div>
</template>

<script lang="ts">
import Vue, {PropType} from 'vue'
import NhentaiQueryInput from '@/components/NhentaiQueryInput.vue'
import {TagLabels, TermEditor} from '@/services/nhentai-query'
import {IntakeFilters, validFilters} from '@/services/nhentai'

export default Vue.extend({
  name: 'NhentaiFilters',
  components: {NhentaiQueryInput},
  props: {
    value: {type: Object as PropType<IntakeFilters>, required: true},
    labels: {type: Object as PropType<TagLabels>, required: true},
    chinese: Boolean,
  },
  data: () => ({
    fields: [{key: 'minPages', label: '最低页数'}, {key: 'maxPages', label: '最高页数'}, {key: 'minFavorites', label: '最低收藏'}],
  }),
  methods: {
    validFilters,
    commit() { return (this.$refs.excluded as TermEditor).commit() },
    update(key: string, value: string | number | boolean) { this.$emit('input', {...this.value, [key]: value}) },
  },
})
</script>

<style scoped>
.filters { display: grid; align-items: center; grid-template-columns: auto repeat(3,minmax(108px,1fr)) minmax(212px,2fr); gap: 12px; }
@media (max-width: 1110px) {
  .filters { grid-template-columns: repeat(2, minmax(0,1fr)); }
  .exclude { grid-column: 1 / -1; }
}
</style>
