<template>
  <div>
    <div class="filters">
      <v-checkbox dense hide-details class="mt-1 pt-0" label="仅中文" :input-value="value.chineseOnly" @change="update('chineseOnly', !!$event)"/>
      <v-text-field v-for="field in fields" :key="field.key" dense hide-details outlined clearable type="number" min="0"
                    :label="field.label" :value="value[field.key] || ''" @input="update(field.key, Number($event) || 0)"/>
      <v-text-field class="exclude" dense hide-details outlined clearable maxlength="500" label="排除标签" placeholder="多个标签用逗号分隔"
                    :value="value.excludeTags" @input="update('excludeTags', $event || '')"/>
    </div>
    <div v-if="!validFilters(value)" class="text-caption error--text mt-1">页数需在 0 到 10,000 之间，最高页数不能低于最低页数。收藏数请填非负整数。</div>
  </div>
</template>

<script lang="ts">
import Vue, {PropType} from 'vue'
import {IntakeFilters, validFilters} from '@/services/nhentai'

export default Vue.extend({
  name: 'NhentaiFilters',
  props: {value: {type: Object as PropType<IntakeFilters>, required: true}},
  data: () => ({
    fields: [{key: 'minPages', label: '最低页数'}, {key: 'maxPages', label: '最高页数'}, {key: 'minFavorites', label: '最低收藏'}],
  }),
  methods: {
    validFilters,
    update(key: string, value: string | number | boolean) { this.$emit('input', {...this.value, [key]: value}) },
  },
})
</script>

<style scoped>
.filters { display: grid; align-items: center; grid-template-columns: auto repeat(3,minmax(108px,1fr)) minmax(170px,2fr); gap: 12px; }
@media (max-width: 960px) {
  .filters { grid-template-columns: repeat(2, minmax(0,1fr)); }
  .exclude { grid-column: 1 / -1; }
}
</style>
