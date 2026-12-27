<template>
  <div v-if="authors.length" class="d-inline-flex">
    <v-btn v-if="authors.length === 1" small text color="primary" :to="search(authors[0])" :title="authors[0].label" @click.stop>
      <v-icon small left>mdi-account-search-outline</v-icon>{{ $t('custom_development.more_by_artist') }}
    </v-btn>
    <v-menu v-else offset-y>
      <template v-slot:activator="{on, attrs}">
        <v-btn v-bind="attrs" v-on="on" small text color="primary">
          <v-icon small left>mdi-account-search-outline</v-icon>{{ $t('custom_development.more_by_artist') }}
        </v-btn>
      </template>
      <v-list dense>
        <v-list-item v-for="artist in authors" :key="artist.raw" :to="search(artist)">
          <v-list-item-title>{{ artist.label }}{{ artist.label === artist.raw ? '' : ' · ' + artist.raw }}</v-list-item-title>
        </v-list-item>
      </v-list>
    </v-menu>
  </div>
</template>

<script lang="ts">
import Vue from 'vue'
import {artistQuery, intakeApi, IntakeTag} from '@/services/nhentai'

export default Vue.extend({
  name: 'NhentaiAuthorSearch',
  props: {
    bookId: String,
    seriesId: String,
  },
  data: () => ({authors: [] as IntakeTag[]}),
  computed: {
    source(): string { return this.bookId || this.seriesId || '' },
  },
  watch: {
    source: {
      immediate: true,
      async handler(id: string) {
        this.authors = []
        if (!id || !this.$store.getters.meAdmin) return
        try {
          const {data} = await this.$http.get<IntakeTag[]>(intakeApi + '/authors', {
            params: {bookId: this.bookId, seriesId: this.seriesId},
          })
          if (id === this.source) this.authors = data
        } catch {
          // An optional shortcut must never interrupt reading.
        }
      },
    },
  },
  methods: {
    search(artist: IntakeTag) {
      return {name: 'nhentai-intake', query: {q: artistQuery(artist.raw)}}
    },
  },
})
</script>
