<script setup lang="ts">
import { computed } from 'vue'
import { percent, type AgentChart } from '../../api/business'
const props=defineProps<{charts:AgentChart[]}>()
const first=computed(()=>props.charts[0])
const colors=['#3363db','#e65935','#008568','#8355c5','#f4b321','#d93183','#39aac8','#547135']
const labels=computed(()=>Array.from(new Set(props.charts.flatMap(c=>c.series?.map(s=>s.label)??[]))))
const groups=computed(()=>props.charts.map((c,i)=>({name:c.range||('分组 '+(i+1)),color:colors[i%colors.length],
  values:new Map(c.series?.map(s=>[s.label,s.value]))})))
const max=computed(()=>Math.max(0.0001,...props.charts.flatMap(c=>c.series?.map(s=>s.value??0)??[])))
const total=computed(()=>first.value.series?.reduce((sum,s)=>sum+(s.value??0),0)??0)
const slices=computed(()=>{
  let angle=0
  return (first.value.series??[]).map((s,i)=>{
    const start=angle
    angle+=total.value?360*(s.value??0)/total.value:0
    return colors[i%colors.length]+' '+start+'deg '+angle+'deg'
  }).join(',')
})
function format(n?:number|null){
  if(n==null)return '—'
  if(first.value.unit==='ratio')return percent(n)
  return n.toLocaleString('zh-CN',{maximumFractionDigits:2})+({minutes:' 分钟',CNY:' 元'}[first.value.unit??'']??'')
}
const points=computed(()=>labels.value.map((label,i)=>{
  const value=groups.value[0].values.get(label)??0
  return {label,value,x:65+i*115,y:200-160*value/max.value}
}))
</script>
<template>
  <section v-if="labels.length" class="panel plot" :data-chart="first.type">
    <h2>{{ first.title||'统计图表' }}</h2>
    <div class="keys"><span v-for="(g,i) in groups" :key="i"><i v-if="groups.length>1" :style="{background:g.color}"/>{{ g.name }}</span></div>
    <p v-if="first.note" class="muted">{{ first.note }}</p>
    <div v-if="first.type==='PIE' && total>0" class="pie-layout">
      <div class="pie" role="img" :aria-label="first.title" :style="{background:'conic-gradient('+slices+')'}"/>
      <div><p v-for="(s,i) in first.series" :key="s.label"><i :style="{background:colors[i%colors.length]}"/>{{ s.label }} · {{ format(s.value) }} <b v-if="first.unit!=='ratio'">({{ percent((s.value??0)/total) }})</b></p></div>
    </div>
    <div v-else-if="first.type==='LINE'" class="scroll">
      <svg role="img" :aria-label="first.title" :width="Math.max(130,labels.length*115+15)" height="240">
        <line v-for="y in [40,80,120,160,200]" :key="y" x1="10" x2="100%" :y1="y" :y2="y" stroke="#ddd"/>
        <polyline :points="points.map(p=>p.x+','+p.y).join(' ')" fill="none" :stroke="colors[0]" stroke-width="3"/>
        <g v-for="p in points" :key="p.label" text-anchor="middle">
          <circle :cx="p.x" :cy="p.y" r="5" :fill="colors[0]"/>
          <text :x="p.x" :y="p.y-13">{{ format(p.value) }}</text><text :x="p.x" y="226">{{ p.label }}</text>
        </g>
      </svg>
    </div>
    <div v-else class="bars">
      <div v-for="label in labels" :key="label" class="category">
        <strong>{{ label }}</strong>
        <div><div v-for="(g,i) in groups" :key="i" class="datum" :title="g.name">
          <div class="track"><div :style="{width:100*(g.values.get(label)??0)/max+'%',background:g.color}"/></div>
          <b>{{ format(g.values.get(label)) }}</b>
        </div></div>
      </div>
    </div>
  </section>
</template>
<style scoped>
.plot{margin:14px 0;min-width:0;max-width:100%;font-variant-numeric:tabular-nums}
.keys,.pie-layout{display:flex;align-items:center;gap:12px 22px;flex-wrap:wrap;margin:12px 0;font-size:13px}
i{display:inline-block;width:12px;height:12px;border-radius:3px;margin-right:6px}
.pie-layout{justify-content:center;gap:32px;line-height:2}
.pie{width:min(210px,100%);aspect-ratio:1;border-radius:50%;border:2px solid}
.scroll{overflow-x:auto;font-size:12px}.scroll svg{max-width:none;display:block}
.category,.datum{display:grid;align-items:center;gap:10px;grid-template-columns:minmax(70px,16%) 1fr;font-size:13px}
.category{padding:7px 0;border-bottom:1px solid #0001;overflow-wrap:anywhere}.datum{grid-template-columns:1fr minmax(68px,auto);text-align:right;line-height:1.6}
.track{background:#edf0f6;border-radius:3px;overflow:hidden}.track div{height:12px}
</style>
