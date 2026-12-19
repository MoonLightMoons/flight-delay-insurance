<script setup lang="ts">
import AppIcon from './AppIcon.vue'
defineProps<{ title: string; description: string; icon: string; tone?: string }>()
</script>
<template>
  <header class="page-heading">
    <div class="page-heading-main"><span class="heading-icon" :class="'tone-'+(tone || 'yellow')"><AppIcon :name="icon" :size="27"/></span><div><h1>{{ title }}</h1><p>{{ description }}</p></div></div>
    <div v-if="$slots.actions" class="heading-actions"><slot name="actions"/></div>
  </header>
</template>
