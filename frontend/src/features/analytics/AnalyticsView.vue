<script setup lang="ts">
import AssistantChat from '../../components/AssistantChat.vue'
import { computed, onMounted, ref } from 'vue'
import { get, write, number, label, percent, dateOffset, type Rate, type CauseReport, type AgentReply } from '../../api/business'
import { ApiError } from '../../api/http'
import DatabaseMonitor from './DatabaseMonitor.vue'
import { isAdmin, isBusiness } from '../../api/session'
import { demoMode } from '../../api/demo'
import PageHeader from '../../components/PageHeader.vue'
import AppIcon from '../../components/AppIcon.vue'
import AgentPlot from './AgentPlot.vue'
import Feedback from '../../components/Feedback.vue'
const from=ref('2025-12-01'),to=ref('2025-12-08'),group=ref('CARRIER'),rates=ref<Rate[]>([]),routes=ref<Rate[]>([]),causes=ref<CauseReport>()
const loading=ref(false),error=ref(''),question=ref(''),asking=ref(false),answer=ref<AgentReply>(),agentError=ref(''),agentNotice=ref('')
const rateTruncated=ref(false)
const localTest=import.meta.env.VITE_LOCAL_TEST==='true'
const cashFrom=ref(dateOffset(-30)),cashTo=ref(dateOffset(1)),minSample=ref(demoMode||localTest?1:30)
type Weather={route:string;eligibleFlights:number;weatherKnownFlights:number;severeWeatherFlights:number;severeWeatherDelayRate:number|null;weatherCoverageRate:number|null}
const cashGroup=ref('MONTH')
type Settlement={productCode?:string;groupKey?:string;period?:string;premiumCount:number;premiumAmount:string;payoutCount:number;payoutAmount:string;cashPayoutRatio:number|null}
type ToolResult={tool:string;dataAsOf:string;rowCount:number;warnings:string[];rows:Record<string,unknown>[];columns:{key:string;label:string;type:string;unit:string}[]}
const toolChoice=ref('AUTO'),toolResult=ref<ToolResult>()
const toolOptions=[{value:'AUTO',label:'根据问题匹配统计'},{value:'get_on_time_rates',label:'航司准点率'},{value:'get_route_delay_rates',label:'航线延误率'},{value:'get_delay_causes',label:'五类归因'},{value:'get_severe_weather_routes',label:'严重天气航线'},{value:'get_settlement_ratios',label:'结算赔付比'},{value:'search_flights',label:'航班明细'}]
const weather=ref<Weather[]>([]),settlements=ref<Settlement[]>([]),weatherError=ref(''),cashError=ref(''),weatherThreshold=ref(120)
const summary=computed(()=>{const total=rates.value.reduce((s,r)=>s+r.totalFlights,0),valid=rates.value.reduce((s,r)=>s+r.eligibleFlights,0),d=rates.value.reduce((s,r)=>s+r.delayedFlights,0);return {total,valid,delay:valid?d/valid:null,onTime:valid?(valid-d)/valid:null,d}})
const causeItems=computed(()=>causes.value?.items||causes.value?.causes||[])
const reports=computed(()=>{
  const a=answer.value
  if(a?.results?.length)return a.results
  if(toolResult.value)return [toolResult.value]
  const rows=a?.rows||(Array.isArray(a?.data)?a.data as Record<string,unknown>[]:[])
  return rows.length?[{rows,columns:[],dataAsOf:a?.dataAsOf,rowCount:rows.length,warnings:[]}]:[]
})
const plots=computed(()=>{
  const a=answer.value
  const charts=(a?.charts??(a?.chart?[a.chart]:[])).filter(c=>c.series?.length)
  const first=charts[0]
  const comparable=first?.type==='BAR' && charts.every(c=>c.type==='BAR'&&c.categoryKey===first.categoryKey&&c.valueKey===first.valueKey)
  return comparable?[charts]:charts.map(c=>[c])
})
const answerText=computed(()=>{const a=answer.value;if(!a)return '';if(a.status==='NEED_CLARIFICATION')return a.answer||a.clarification||a.message||'需要补充信息';return a.answer||a.message||'已返回查询结果'})
const prompts=['统计不同航司的历史准点率','哪些航线延误率最高？','分析五类延误归因']
function fullHistory(){
  from.value='2024-01-01'
  to.value='2026-01-01'
  cashFrom.value=from.value
  cashTo.value=to.value
  group.value='MONTH'
  load(true)
}
async function load(includeCash=false){
  if(from.value>=to.value||Date.parse(to.value)-Date.parse(from.value)>731*86400000){error.value='请选择最多 731 天的有效历史区间';return}
  loading.value=true;error.value=''
  const args={dateFrom:from.value,dateTo:to.value}
  // 每次最多并发两项，保持与后端从库双连接的限流一致。
  const first=await Promise.allSettled([get<{items:Rate[];truncated?:boolean}>('/analytics/on-time-rates',{...args,groupBy:group.value}),get<{items:Rate[]}>('/analytics/route-delay-rates',{...args,limit:10,minSampleCount:minSample.value})] as const)
  const second=await Promise.allSettled([get<CauseReport>('/analytics/delay-causes',args),loadWeather()] as const)
  rates.value=first[0].status==='fulfilled'?first[0].value.items:[]
  routes.value=first[1].status==='fulfilled'?first[1].value.items:[]
  causes.value=second[0].status==='fulfilled'?second[0].value:undefined
  rateTruncated.value=first[0].status==='fulfilled'&&!!first[0].value.truncated
  const failed=[...first,second[0]].find(result=>result.status==='rejected')
  if(failed?.status==='rejected')error.value=failed.reason instanceof ApiError?failed.reason.message:'部分统计接口不可用，请检查网络连接。'
  if(includeCash)await loadCash()
  loading.value=false
}
const weatherBusy=ref(false),cashBusy=ref(false)
let weatherVersion=0,cashVersion=0
async function loadWeather(){
  const version=++weatherVersion
  weatherBusy.value=true;weatherError.value=''
  try{
    const result=await get<{items:Weather[]}>('/analytics/severe-weather-routes',{dateFrom:from.value,dateTo:to.value,weatherThresholdMinutes:weatherThreshold.value,limit:10,minSampleCount:minSample.value})
    if(version===weatherVersion)weather.value=result.items
  }catch(e){if(version===weatherVersion){weather.value=[];weatherError.value=(e as Error).message}}
  finally{if(version===weatherVersion)weatherBusy.value=false}
}
async function loadCash(){
  const version=++cashVersion
  cashBusy.value=true;cashError.value=''
  try{
    if(cashFrom.value>=cashTo.value||Date.parse(cashTo.value)-Date.parse(cashFrom.value)>731*86400000)throw new Error('请选择最多 731 天的结算区间')
    const result=await get<{items:Settlement[]}>('/analytics/settlement-ratios',{dateFrom:cashFrom.value,dateTo:cashTo.value,currency:'CNY',groupBy:cashGroup.value})
    if(version===cashVersion)settlements.value=result.items
  }catch(e){if(version===cashVersion){settlements.value=[];cashError.value=(e as Error).message}}
  finally{if(version===cashVersion)cashBusy.value=false}
}
function matchTool(q:string){
  if(/严重天气|天气.*航线/.test(q))return 'get_severe_weather_routes'
  if(/归因|原因/.test(q))return 'get_delay_causes'
  if(/赔付比|结算|保费/.test(q))return 'get_settlement_ratios'
  if(/航线|延误率/.test(q))return 'get_route_delay_rates'
  if(/准点|航司/.test(q))return 'get_on_time_rates'
  if(/航班|明细/.test(q))return 'search_flights'
  return ''
}
function receive(result?:AgentReply){
  answer.value=result;toolResult.value=undefined;agentNotice.value='';agentError.value=''
}
function fallback(q:string){
  question.value=q
  void ask(true)
}
async function ask(direct=false){if(!question.value.trim()||asking.value)return;asking.value=true;answer.value=undefined;toolResult.value=undefined;agentError.value='';agentNotice.value='';try{
  // 显式选定工具时直连受控接口，页面上的日期与筛选条件不会被模型忽略；仅“根据问题匹配统计”才交给自然语言入口。
  if(direct)agentNotice.value='模型服务暂不可用，已回退到受控统计工具。'
  if(!isBusiness.value){
    answer.value=await write<AgentReply>('/analytics/agent/queries','POST',{question:question.value.trim(),chartPreference:'AUTO'})
    return
  }
  const tool=toolChoice.value==='AUTO'?matchTool(question.value):toolChoice.value
  if(!tool){agentError.value='请选定支持的统计工具，或调整提问。';return}
  const parameters:Record<string,string>={dateFrom:tool==='get_settlement_ratios'?cashFrom.value:from.value,dateTo:tool==='get_settlement_ratios'?cashTo.value:to.value,limit:tool==='get_delay_causes'?'5':'10'}
  if(tool==='get_on_time_rates')parameters.groupBy=group.value
  if(tool==='get_route_delay_rates'||tool==='get_severe_weather_routes')parameters.minSampleCount=String(minSample.value)
  if(tool==='get_severe_weather_routes')parameters.rankBy=/分钟数|总时长/.test(question.value)?'MINUTES':'RATE'
  if(parameters.rankBy==='RATE')parameters.weatherThresholdMinutes=String(weatherThreshold.value)
  if(tool==='get_settlement_ratios'){parameters.currency='CNY';parameters.groupBy=question.value.includes('产品')?'PRODUCT':cashGroup.value}
  const results=await write<{tool:string;dataAsOf:string;rowCount:number;warnings:string[];rows:Record<string,unknown>[];columns:{key:string;label:string;type:string;unit:string}[]}[]>('/analytics/agent/tools','POST',{calls:[{tool,parameters}]})
  toolResult.value=results[0]
  if(!toolResult.value)throw new Error('统计接口未返回结果')
}catch(e){agentError.value=(e as Error).message}finally{asking.value=false}}
onMounted(()=>load(true))
</script>
<template>
  <PageHeader title="精算分析" description="历史准点率、航线延误风险、归因统计及自然语言分析。" icon="analytics" tone="purple"/>
  <div class="stack">
    <DatabaseMonitor v-if="isAdmin && isBusiness && !demoMode && !localTest"/>
    <section class="panel"><header class="panel-heading"><div><h2>历史运力与延误统计</h2><p>{{ demoMode||localTest?'本机使用人工历史样本，延误口径为到达晚点 ≥ 15 分钟':'使用 BTS 历史航班，延误统计口径为到达晚点 ≥ 15 分钟' }}</p></div><AppIcon name="analytics" :size="24"/></header><form class="filters" @submit.prevent="load()"><label>开始日期<input type="date" v-model="from" required/></label><label>截止日期（不含）<input type="date" v-model="to" required/></label><label>统计维度<select v-model="group"><option value="CARRIER">按航司</option><option value="MONTH">按月</option><option value="DAY">按日</option></select></label><label>排名最少样本<input type="number" min="1" max="999999999" v-model.number="minSample" required/></label><div class="button-row"><button type="button" class="button" :disabled="loading" @click="fullHistory">完整两年</button><button class="button primary-button" :disabled="loading"><AppIcon name="search" :size="17"/>生成统计</button></div></form></section>
    <p v-if="rateTruncated" class="callout tone-yellow">分组结果已达到返回上限，下方仅统计已返回的分组。可缩短区间或调整统计维度。</p>
    <div class="small-grid"><div class="data-metric tone-blue"><small>{{ rateTruncated?'已返回分组航班量':'航班总量' }}</small><strong>{{ rates.length?number(summary.total):'—' }}</strong><small>含取消与改降</small></div><div class="data-metric tone-green"><small>{{ rateTruncated?'已返回分组准点率':'准点率' }}</small><strong>{{ percent(summary.onTime) }}</strong><small>有效样本 {{ number(summary.valid) }}</small></div><div class="data-metric tone-pink"><small>{{ rateTruncated?'已返回分组延误率':'延误率' }}</small><strong>{{ percent(summary.delay) }}</strong><small>延误航班 {{ number(summary.d) }}</small></div></div>
    <Feedback :loading="loading" :error="error"/>
    <div class="split-grid">
      <section class="panel"><header class="panel-heading"><div><h2>准点率分组</h2><p>按有效航班数计算，低样本谨慎解读。</p></div></header><Feedback :empty="!rates.length" :loading="loading"/>
      <div class="bar-list" style="max-height:420px;overflow:auto"><div class="bar-line" v-for="(r,i) in rates" :key="r.groupKey||r.period||i"><span>{{ r.carrierCode||r.groupKey||r.group||r.period||r.date||'—' }}</span><div class="bar-track"><span class="tone-green" :style="{width:(r.onTimeRate||0)*100+'%'}"></span></div><strong>{{ percent(r.onTimeRate) }}</strong></div></div></section>
      <section class="panel"><header class="panel-heading"><div><h2>延误归因</h2><p>完整归因覆盖率 {{ percent(causes?.causeCoverageRate) }}</p></div><AppIcon name="spark" :size="24"/></header><Feedback :empty="!causeItems.length" :loading="loading"/><div class="bar-list"><div class="bar-line" v-for="(c,i) in causeItems" :key="c.causeType"><span>{{ label(c.causeType) }}</span><div class="bar-track"><span :class="['tone-pink','tone-blue','tone-yellow','tone-green','tone-purple'][i%5]" :style="{width:(c.causeShare||0)*100+'%'}"></span></div><strong>{{ percent(c.causeShare) }}</strong></div></div><p class="muted" style="margin-top:16px">归因分钟按五类均有值的延误航班统计。</p></section>
    </div>
    <section class="panel"><header class="panel-heading"><div><h2>航线延误率排名</h2><p>按延误率排序 · 同向航线独立统计。</p></div></header><Feedback :loading="loading" :empty="!routes.length"/><div v-if="routes.length" class="table-wrap"><table><thead><tr><th>航线</th><th>总航班</th><th>有效样本</th><th>延误率</th><th>平均到达延误</th><th>样本情况</th></tr></thead><tbody><tr v-for="(r,i) in routes" :key="r.route||i"><td class="mono">{{ r.route||r.groupKey||(r.originCode+' → '+r.destinationCode) }}</td><td>{{ number(r.totalFlights) }}</td><td>{{ number(r.eligibleFlights) }}</td><td><span class="status-badge tone-pink">{{ percent(r.delayRate) }}</span></td><td>{{ r.averageArrivalDelayMinutes?.toFixed(1)??'—' }} 分钟</td><td>{{ r.lowSample?'低样本':'正常' }}</td></tr></tbody></table></div></section>
    <div class="split-grid"><section class="panel"><header class="panel-heading"><div><h2>严重天气航线</h2><p>天气延误严格超过设定分钟数。</p></div></header><form class="button-row" @submit.prevent="loadWeather"><label class="field">天气阈值（分钟）<input type="number" min="0" max="1440" v-model.number="weatherThreshold" required/></label><button class="button small-button" :disabled="weatherBusy">更新</button></form><Feedback :loading="weatherBusy" :error="weatherError" :empty="!weather.length"/><div v-if="weather.length" class="table-wrap" style="margin-top:12px"><table><thead><tr><th>航线</th><th>天气有效数</th><th>严重天气占比</th></tr></thead><tbody><tr v-for="r in weather" :key="r.route"><td>{{ r.route }}</td><td>{{ r.weatherKnownFlights }}</td><td>{{ percent(r.severeWeatherDelayRate) }}</td></tr></tbody></table></div></section>
    <section class="panel"><header class="panel-heading"><div><h2>结算赔付比</h2><p>当期现金赔款金额 ÷ 保费金额</p></div></header><form class="form-grid" @submit.prevent="loadCash"><label v-if="isBusiness">统计维度<select v-model="cashGroup"><option value="MONTH">按月</option><option value="DAY">按日</option><option value="PRODUCT">按产品</option></select></label><label>结算开始日期<input type="date" v-model="cashFrom" required/></label><label>结算截止日期（不含）<input type="date" v-model="cashTo" required/></label><button class="button small-button" :disabled="cashBusy">更新结算统计</button></form><Feedback :loading="cashBusy" :error="cashError" :empty="!settlements.length"/><div v-if="settlements.length" class="table-wrap" style="margin-top:12px"><table><thead><tr><th>{{ settlements[0]?.productCode?'产品':'期间' }}</th><th>保费</th><th>赔款</th><th>赔付比</th></tr></thead><tbody><tr v-for="(r,i) in settlements" :key="i"><td>{{ r.productCode||r.groupKey||r.period||'—' }}</td><td>¥{{ r.premiumAmount }}</td><td>¥{{ r.payoutAmount }}</td><td>{{ percent(r.cashPayoutRatio) }}</td></tr></tbody></table></div></section></div>
    <section class="panel"><header class="panel-heading"><div><h2>精算问答助手</h2><p>{{ isBusiness?'选定工具时直接查询受控统计接口（沿用页面日期与筛选条件）；自动模式由模型选择工具，参数、SQL 与指标均由服务端确定，模型输出仅作分析参考。':'使用自然语言查询模拟统计数据。' }}</p></div><div class="heading-icon tone-purple"><AppIcon name="spark" :size="23"/></div></header>
      <label v-if="isBusiness" class="full-width">统计工具<select v-model="toolChoice" @change="receive(undefined)"><option v-for="tool in toolOptions" :key="tool.value" :value="tool.value">{{ tool.label }}</option></select></label>
      <AssistantChat v-if="isBusiness&&toolChoice==='AUTO'" topic="analytics" :prompts="[...prompts,'2025年12月各航司单日最多取消多少班？']"
        @result="receive" @unavailable="fallback"/>
      <template v-else>
      <div class="button-row" style="margin-bottom:14px"><button v-for="q in prompts" :key="q" class="button small-button" @click="question=q">{{ q }}</button></div><form class="form-grid" @submit.prevent="ask()"><label class="full-width">输入统计问题<textarea v-model="question" placeholder="例如：统计各航司准点率" maxlength="500" required/></label><button class="button primary-button" :disabled="asking||!question.trim()"><AppIcon name="spark" :size="18"/> {{ asking?'正在分析…':'提交分析' }}</button></form>
      </template><Feedback :loading="asking" :error="agentError"/>
      <p v-if="agentNotice" class="callout tone-yellow" style="margin-bottom:10px">{{ agentNotice }}</p>
      <div v-if="answer?.facts?.length" class="callout tone-blue" style="margin-bottom:10px"><b>数据库统计结果</b><ul><li v-for="fact in answer.facts" :key="fact">{{ fact }}</li></ul></div>
      <div v-if="toolResult&&!answer" class="callout tone-blue"><b>数据库统计结果</b><p>{{ toolResult.rowCount ? '已按所选日期和筛选条件查询。' : '所选条件下没有数据。' }}</p></div>
      <div v-else-if="!isBusiness&&answer?.status==='NEED_CLARIFICATION'" class="callout"><b>需要补充信息</b><p>{{ answerText }}</p></div>
      <div v-else-if="!isBusiness&&answer?.answer?.trim()" class="callout" style="margin-bottom:10px"><b>AI 分析</b><p>{{ answerText }}</p><p class="muted">AI 分析仅供参考，具体数据以数据库统计结果为准。</p></div>
      <AgentPlot v-for="(charts,i) in plots" :key="i" :charts="charts"/>
      <p v-if="answer?.warnings?.length" class="callout tone-yellow" style="margin-bottom:10px">{{ answer.warnings.join('；') }}</p>
      <div v-for="(report,i) in reports" :key="i">
        <p class="muted">{{ answer?.charts?.[i]?.range }} · 数据水位 {{ report.dataAsOf }} · {{ report.rowCount }} 行。{{ report.warnings?.join('；') }}</p>
        <div v-if="report.rows.length" class="table-wrap"><table>
          <thead><tr><th v-for="key in Object.keys(report.rows[0])" :key="key">{{ report.columns.find(c=>c.key===key)?.label||key }}</th></tr></thead>
          <tbody><tr v-for="(row,j) in report.rows" :key="j"><td v-for="key in Object.keys(report.rows[0])" :key="key">{{ /Rate$|Ratio$|Share$/.test(key)&&typeof row[key]==='number'?percent(row[key] as number):row[key]??'—' }}</td></tr></tbody>
        </table></div>
      </div>
    </section>
  </div>
</template>
