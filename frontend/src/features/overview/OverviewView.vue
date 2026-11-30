<script setup lang="ts">
import { moduleLinks } from '../modules'
</script>

<template>
  <div class="page-heading">
    <h1>工作台</h1>
    <p>航班动态运控与参数化航延险业务管理</p>
  </div>
  <div class="module-grid">
    <RouterLink v-for="module in moduleLinks" :key="module.path" :to="module.path" class="module-card">
      <h2>{{ module.title }}</h2>
      <p>{{ module.description }}</p>
      <span class="module-action">进入模块 →</span>
    </RouterLink>
  </div>
</template>
