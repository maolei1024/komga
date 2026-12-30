<template>
  <article class="gallery" :class="{expanded: large, compact: grid, selected}">
    <button class="artwork" :disabled="large" :aria-label="'查看详情 ' + gallery.subtitle" @click="$emit('open')">
      <img v-if="!broken" :src="coverUrl(gallery.id, large)" loading="lazy" alt="" @error="broken = true"/>
      <v-icon v-else large>mdi-image-off-outline</v-icon>
    </button>
    <div class="copy">
      <div class="d-flex align-start">
        <button class="title-link" :class="{'full-title': large}" :title="gallery.subtitle" @click="$emit('open')">{{ gallery.subtitle || gallery.title }}</button>
        <v-simple-checkbox v-if="!large" class="ml-2" :value="selected" color="primary" :ripple="false" :aria-label="'选择 ' + gallery.id" @input="$emit('toggle')"/>
      </div>
      <p v-if="large && gallery.title !== gallery.subtitle" class="text-body-2 mb-1">{{ gallery.title }}</p>
      <div class="artist text-body-2">
        <span v-if="!artists.length">作者未知</span>
        <button v-for="artist in artists" :key="artist.raw" class="primary--text mr-1" :title="'加入搜索 · ' + artist.raw"
                @click="$emit('filter', artist)">{{ original ? artist.raw : artist.label }}</button>
        <span v-if="names('language')"> · {{ names('language') }}</span>
      </div>
      <div class="numbers text-caption">
        <span>{{ gallery.pages }} 页</span>
        <span v-if="!grid">{{ gallery.tagCount == null ? '—' : gallery.tagCount }} 标签</span>
        <span title="收藏数"><v-icon size="14">mdi-heart-outline</v-icon> {{ gallery.favorites.toLocaleString() }}</span>
        <span v-if="!grid">#{{ gallery.id }}</span>
      </div>
      <div v-if="large" class="text-body-2 mb-2">
        <div v-if="gallery.scanlator">翻译组 · {{ gallery.scanlator }}</div>
        <div v-if="names('group')">社团 · {{ names('group') }}</div>
        <div v-if="names('parody')">原作 · {{ names('parody') }}</div>
        <div v-if="names('character')">角色 · {{ names('character') }}</div>
        <div v-if="names('category')">分类 · {{ names('category') }}</div>
      </div>
      <div class="chips">
        <button v-for="tag in visible" :key="tag.raw" class="keyword" :title="'加入搜索 · ' + tag.raw" @click="$emit('filter', tag)">{{ original ? tag.raw : tag.label }}</button>
        <button v-if="!large && tags.length > limit" class="primary--text" @click="expanded = !expanded">
          {{ expanded ? '收起' : '+' + (tags.length - limit) }}
        </button>
      </div>
    </div>
  </article>
</template>

<script lang="ts">
import Vue, {PropType} from 'vue'
import {coverUrl, Gallery, IntakeTag} from '@/services/nhentai'

export default Vue.extend({
  name: 'NhentaiGallery',
  props: {
    gallery: {type: Object as PropType<Gallery>, required: true},
    selected: Boolean,
    original: Boolean,
    large: Boolean,
    grid: Boolean,
  },
  data: () => ({broken: false, expanded: false}),
  computed: {
    artists(): IntakeTag[] { return this.gallery.tags.filter(tag => tag.type === 'artist') },
    limit(): number { return this.grid ? 2 : 5 },
    tags(): IntakeTag[] { return this.gallery.tags.filter(tag => tag.type === 'tag') },
    visible(): IntakeTag[] { return this.large || this.expanded ? this.tags : this.tags.slice(0, this.limit) },
  },
  methods: {
    coverUrl,
    names(type: string): string {
      return this.gallery.tags.filter(tag => tag.type === type).map(tag => this.original ? tag.raw : tag.label).join('、')
    },
  },
})
</script>

<style scoped>
.gallery {
  display: grid;
  grid-template-columns: clamp(100px, 30%, 154px) minmax(0, 1fr);
  border: 1px solid rgba(128, 128, 128, .28);
  border-radius: 9px;
  overflow: hidden;
  min-width: 0;
  align-items: start;
}
.selected { border-color: var(--v-primary-base, #1976d2); box-shadow: inset 0 0 0 1px var(--v-primary-base, #1976d2); }
.gallery.compact { display: block; }
.compact .copy { padding: 9px; }
.compact .title-link { font-size: 14px; }
.compact .artist { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.compact .numbers { gap: 0 7px; }
.compact .chips { gap: 3px; }
.artist button:hover, .keyword:hover { text-decoration: underline; }
.expanded { grid-template-columns: 41% minmax(0, 1fr); border: 0; }
.artwork { width: 100%; aspect-ratio: 5 / 7; background: rgba(128, 128, 128, .10); overflow: hidden; }
.artwork img { width: 100%; height: 100%; object-fit: contain; display: block; }
.copy { padding: 14px; overflow-wrap: anywhere; }
.title-link { font-weight: 600; text-align: left; line-height: 1.45; flex: 1; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.full-title { display: block; margin-bottom: 6px; cursor: default; }
.artist { margin: 6px 0 4px; }
.numbers { display: flex; flex-wrap: wrap; gap: 0 12px; opacity: .76; margin-bottom: 9px; font-variant-numeric: tabular-nums; }
.chips { display: flex; flex-wrap: wrap; gap: 5px; font-size: 12px; }
.keyword { background: rgba(128, 128, 128, .13); padding: 2px 7px; border-radius: 4px; }
.chips button { padding: 1px 5px; font-weight: 600; }
@media (max-width: 520px) {
  .gallery { grid-template-columns: 30% minmax(0, 1fr); }
  .copy { padding: 10px; }
  .expanded { display: block; }
  .expanded .artwork { max-height: 38vh; }
}
</style>
