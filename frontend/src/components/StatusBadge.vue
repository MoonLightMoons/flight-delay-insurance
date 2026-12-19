<script setup lang="ts">
import { computed } from 'vue'
import { label } from '../api/business'
const props = defineProps<{ value?: string | null }>()
const tone = computed(() => ['ARRIVED','ON_TIME','ACTIVE','PAID','APPROVED','ACCEPTED'].includes(props.value || '') ? 'green' :
  ['CANCELLED','REJECTED','DELAYED'].includes(props.value || '') ? 'pink' :
  ['DIVERTED','PENDING','REVIEWING','SUBMITTED'].includes(props.value || '') ? 'yellow' : 'blue')
</script>
<template><span class="status-badge" :class="'tone-'+tone"><i></i>{{ label(value) }}</span></template>
