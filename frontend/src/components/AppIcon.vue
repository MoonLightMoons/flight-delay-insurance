<script setup lang="ts">
defineProps<{ name: string; size?: number }>()
const paths: Record<string, string> = {
  plane: 'M17 21v-4l-5-3-5 3v4l5-1 5 1ZM12 14V3m0 0c-1.4 0-2 1.7-2 3v4L2 15v3l8-3m2-12c1.4 0 2 1.7 2 3v4l8 5v3l-8-3',
  grid: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  shield: 'M12 22s8-4 8-11V5l-8-3-8 3v6c0 7 8 11 8 11Zm-4-10 3 3 5-6',
  claim: 'M6 3h9l4 4v14H5V3h1Zm8 0v5h5M8 12h8m-8 4h6',
  wallet: 'M3 6h17v4m-2 0h3v8h-3a4 4 0 0 1 0-8ZM3 6V4h14m-14 2v15h17v-3m-3-4h.01',
  analytics: 'M3 3v18h18M7 17v-5m5 5V7m5 10v-8M21 17V4',
  arrow: 'M4 12h15m-6-6 6 6-6 6',
  diagonal: 'M5 19 19 5M6 5h13v13',
  menu: 'M4 6h16M4 12h16M4 18h16',
  search: 'M10 3a7 7 0 1 0 0 14 7 7 0 0 0 0-14Zm5 12 6 6',
  refresh: 'M20 10a8 8 0 1 0-2 8m2-8V4m0 6h-6',
  clock: 'M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20Zm0 5v6l4 2',
  spark: 'm12 2 2.8 7.2L22 12l-7.2 2.8L12 22l-2.8-7.2L2 12l7.2-2.8L12 2Z',
  user: 'M12 3a4 4 0 1 0 0 8 4 4 0 0 0 0-8ZM4 21v-3a8 8 0 0 1 16 0v3H4Z',
  close: 'm5 5 14 14M19 5 5 19',
  check: 'm4 12 5 5L20 6',
  chevron: 'm9 18 6-6-6-6',
  database: 'M3 6c0-2 4-4 9-4s9 2 9 4-4 4-9 4-9-2-9-4Zm0 0v12c0 2 4 4 9 4s9-2 9-4V6M3 12c0 2 4 4 9 4s9-2 9-4',
  globe: 'M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20Zm0 0c-5 5-5 15 0 20 5-5 5-15 0-20ZM2 12h20',
  info: 'M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20Zm0 9v6m0-10h.01'
}
</script>
<template>
  <svg :width="size || 20" :height="size || 20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path :d="paths[name] || paths.info" /></svg>
</template>
