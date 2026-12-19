<script setup lang="ts">
import AppIcon from './AppIcon.vue'
defineProps<{ loading?: boolean; error?: string; empty?: boolean; message?: string }>()
</script>
<template>
  <div v-if="loading || error || empty" class="feedback" :class="{ 'tone-pink': error }" role="status">
    <AppIcon :name="loading?'refresh':error?'info':'search'" :class="{ spinning: loading }" />
    <span>{{ loading ? '正在加载…' : error || message || '没有符合条件的记录' }}</span>
    <slot v-if="error" />
  </div>
</template>
