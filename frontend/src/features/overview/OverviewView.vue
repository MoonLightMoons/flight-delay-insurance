<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { dateOffset, get, number, percent, type Flight, type Page, type Rate } from '../../api/business'
import { demoMode } from '../../api/demo'
import { moduleLinks } from '../modules'
import AppIcon from '../../components/AppIcon.vue'
import StatusBadge from '../../components/StatusBadge.vue'
import { actor, isAdmin, isBusiness, authMode } from '../../api/session'
const flights=ref<Flight[]>([]), rates=ref<Rate[]>([]), message=ref('')
const localTest=import.meta.env.VITE_LOCAL_TEST==='true'
const visibleModules=computed(()=>moduleLinks.filter(m=>authMode.value==='legacy'?m.path==='/policies':!isBusiness.value||actor.value?.role==='INSURER'||actor.value?.role==='OPERATIONS'&&m.path==='/flights'||actor.value?.role==='PASSENGER'&&m.path!=='/analytics'))
const metrics=computed(()=>{
  const e=rates.value.reduce((s,x)=>s+x.eligibleFlights,0), d=rates.value.reduce((s,x)=>s+x.delayedFlights,0)
  return [{title:'BTS 航班归档',value:'14,080,679',unit:'条',note:'2024–2025 实际入库验收',icon:'database',tone:'blue'},
    {title:'历史样本准点率',value:e?percent((e-d)/e):'—',unit:'',note:demoMode?'模拟历史样本':'2025 年 12 月 · BTS',icon:'clock',tone:'green'},
    {title:'样本延误航班',value:rates.value.length?number(d):'—',unit:'班',note:'到达延误 ≥ 15 分钟',icon:'analytics',tone:'pink'},
    {title:'近期模拟航班',value:flights.value.length?String(flights.value.length):'—',unit:'班',note:'当前列表展示数量',icon:'plane',tone:'purple'}]
})
async function load(){
  const result=await Promise.allSettled([get<Page<Flight>>('/flights',{dateFrom:dateOffset(),dateTo:dateOffset(14),dataSource:'SIMULATED',page:1,pageSize:5}),
    isAdmin.value?get<{items:Rate[]}>('/analytics/on-time-rates',{dateFrom:'2025-12-01',dateTo:'2026-01-01',groupBy:'CARRIER'}):Promise.resolve({items:[]})])
  if(result[0].status==='fulfilled') flights.value=result[0].value.items
  if(result[1].status==='fulfilled') rates.value=result[1].value.items
  if(result.some(x=>x.status==='rejected'))message.value='部分统计接口暂不可用。'
}
onMounted(load)
</script>
<template>
  <header class="overview-intro"><div><span class="eyebrow"><span class="status-dot"/> 运控与保障工作台</span><h1>航班有变，<br/>保障不断<span class="hero-period">.</span></h1><p>从航班动态、投保到自动理赔与资金清算，在同一平台完成全流程管理。</p><RouterLink to="/flights" class="button primary-button">开始查询航班<AppIcon name="arrow"/></RouterLink></div>
    <div class="hero-art" aria-hidden="true"><svg viewBox="0 0 400 250" class="hero-svg">
      <defs><pattern id="dots" width="12" height="12" patternUnits="userSpaceOnUse"><circle cx="2" cy="2" r="1.6" fill="#0A0A0A"/></pattern><pattern id="stripes" width="10" height="10" patternUnits="userSpaceOnUse" patternTransform="rotate(45)"><path d="M0 0V10" stroke="#0A0A0A" stroke-width="3"/></pattern><filter id="grain"><feTurbulence type="fractalNoise" baseFrequency=".8" numOctaves="3" stitchTiles="stitch"/></filter></defs>
      <circle cx="252" cy="125" r="98" fill="#FF1493" stroke="#000" stroke-width="3"/><circle cx="252" cy="125" r="75" fill="#FCD6E9" stroke="#000" stroke-width="2" stroke-dasharray="6 6"/><circle cx="252" cy="125" r="71" filter="url(#grain)" opacity=".08"/>
      <path d="M17 200Q100 86 209 126T380 48" fill="none" stroke="#0A0A0A" stroke-width="3" stroke-dasharray="9 7"/>
      <rect x="35" y="37" width="75" height="55" fill="url(#dots)"/><rect x="310" y="178" width="64" height="58" fill="url(#stripes)"/>
      <g transform="translate(185 76) rotate(-21 60 42)" stroke="#000" stroke-linejoin="round" stroke-width="3"><path transform="translate(5 5)" d="M0 38 57 29 86 0h13L82 29l54 3q20 2 16 11-3 7-20 8l-53-1 20 31H86L54 52 28 52 14 66H2l9-21Z" fill="#000"/><path d="M0 38 57 29 86 0h13L82 29l54 3q20 2 16 11-3 7-20 8l-53-1 20 31H86L54 52 28 52 14 66H2l9-21Z" fill="#fff"/><path d="M116 34h12l7 7h-19Z" fill="#00BFFF"/><circle cx="99" cy="41" r="3" fill="#00BFFF"/><circle cx="89" cy="41" r="3" fill="#00BFFF"/></g>
      <g transform="translate(59 143) rotate(-8)"><rect x="5" y="5" width="112" height="66" fill="#000"/><rect width="112" height="66" fill="#00BFFF" stroke="#000" stroke-width="3"/><path d="M14 16h32M14 26h52m-52 23h28" stroke="#000" stroke-width="3"/><circle cx="85" cy="36" r="15" fill="#B9F54A" stroke="#000" stroke-width="2.5"/><path d="m78 36 5 5 9-11" stroke="#000" stroke-width="3" fill="none"/></g><path d="M334 10v32m-16-16h32M133 100v24m-12-12h24" stroke="#000" stroke-width="3"/>
    </svg></div>
  </header>
  <div class="metric-grid"><article v-for="m in metrics" :key="m.title" class="metric-card" :class="'tone-'+m.tone"><div class="metric-top"><span>{{ m.title }}</span><span class="metric-icon"><AppIcon :name="m.icon" :size="21"/></span></div><strong>{{ m.value }} <small>{{ m.unit }}</small></strong><p>{{ m.note }}</p></article></div>
  <div class="dashboard-grid">
    <section class="panel chart-panel"><header class="panel-heading"><div><h2>航司准点率</h2><p>{{ demoMode||localTest?'人工历史样本':'2025 年 12 月 · BTS 历史数据' }}</p></div><RouterLink v-if="isAdmin" to="/analytics" class="icon-button" aria-label="前往精算分析"><AppIcon name="diagonal"/></RouterLink></header>
      <div v-if="rates.length" class="dashboard-chart"><div class="chart-axis"><span v-for="n in [100,75,50,25,0]" :key="n">{{ n }}%</span></div><div class="chart-columns"><div v-for="(r,i) in rates.slice(0,7)" :key="r.groupKey||i" class="chart-column"><div class="column-slot"><span class="column-value">{{ percent(r.onTimeRate) }}</span><div class="column-fill" :class="['tone-blue','tone-pink','tone-green','tone-yellow','tone-purple'][i%5]" :style="{ height:(r.onTimeRate||0)*100+'%' }"></div></div><b>{{ r.carrierCode||r.groupKey||r.group||'—' }}</b></div></div></div><div v-else class="chart-empty">{{ !isAdmin?'当前角色可在航班查询与投保环节查看航线信息。':message||'暂无统计数据' }}</div><div class="chart-caption"><i class="legend-square tone-blue"></i> 到达延误小于 15 分钟的航班占比</div>
    </section>
    <section class="panel flight-panel"><header class="panel-heading"><div><h2>计划航班</h2><p>近期模拟行程 · 用于业务联调</p></div><RouterLink to="/flights" class="icon-button" aria-label="查看所有航班"><AppIcon name="diagonal"/></RouterLink></header>
      <div v-if="flights.length" class="flight-board"><RouterLink v-for="f in flights" :key="f.flightId" :to="{path:'/flights',query:{flightId:f.flightId}}" class="flight-board-row"><div class="flight-mini-icon"><AppIcon name="plane"/></div><div><b class="mono">{{ f.carrierCode }}{{ f.flightNumber }}</b><div class="muted">{{ f.originCode }} → {{ f.destinationCode }} · {{ f.flightDate.slice(5) }}</div></div><StatusBadge :value="f.status"/></RouterLink></div><div v-else class="chart-empty">{{ message||'暂无计划航班' }}</div>
    </section>
  </div>
  <div class="section-title"><h2>业务功能</h2><span>五大核心模块</span></div>
  <div class="module-grid"><RouterLink v-for="m in visibleModules" :key="m.path" :to="m.path" class="module-card" :class="'tone-'+m.tone"><span class="module-symbol"><AppIcon :name="m.icon" :size="25"/></span><div><h3>{{ m.title }}</h3><p>{{ m.description }}</p></div><AppIcon name="arrow"/></RouterLink></div>
</template>
