<script setup lang="ts">
defineProps<{ title: string; description: string }>()
</script>

<template>
  <div class="page-heading">
    <h1>{{ title }}</h1>
    <p>{{ description }}</p>
  </div>
  <section class="empty-state">
    <h2>模块待开发</h2>
    <p>业务功能将在此页面接入。</p>
  </section>
</template>
