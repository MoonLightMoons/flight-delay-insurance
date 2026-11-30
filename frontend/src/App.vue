<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { getHealth } from './api/system'
import { moduleLinks } from './features/modules'

type ConnectionState = 'checking' | 'online' | 'offline'
const connection = ref<ConnectionState>('checking')
const statusLabels: Record<ConnectionState, string> = {
  checking: '正在连接',
  online: '后端在线',
  offline: '后端未连接',
}

async function checkConnection() {
  connection.value = 'checking'
  try {
    const health = await getHealth()
    connection.value = health.status === 'UP' ? 'online' : 'offline'
  } catch {
    connection.value = 'offline'
  }
}

onMounted(checkConnection)
</script>

<template>
  <div class="app-shell">
    <aside class="sidebar">
      <RouterLink class="brand" to="/">
        <span class="brand-mark" aria-hidden="true">航</span>
        <span>航延险平台</span>
      </RouterLink>

      <nav class="nav" aria-label="业务导航">
        <RouterLink to="/" exact-active-class="selected">工作台</RouterLink>
        <RouterLink v-for="module in moduleLinks" :key="module.path" :to="module.path">
          {{ module.title }}
        </RouterLink>
      </nav>
    </aside>

    <main class="workspace">
      <header class="workspace-header">
        <span>民航运控与自动理赔</span>
        <button
          class="connection"
          :class="connection"
          type="button"
          :disabled="connection === 'checking'"
          @click="checkConnection"
        >
          <span class="status-dot" aria-hidden="true"></span>
          {{ statusLabels[connection] }}
        </button>
      </header>
      <section class="workspace-content">
        <RouterView />
      </section>
    </main>
  </div>
</template>
