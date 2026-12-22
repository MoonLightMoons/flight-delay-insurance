<script setup lang="ts">
import AssistantChat from '../../components/AssistantChat.vue'
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { request } from '../../api/http'
import samples from './replay.json'
import ProductManager from './ProductManager.vue'
import { get, percent, dateOffset, localToUtc, localClock, type Flight as ApiFlight, type Account as ApiAccount, type Page, type Rate } from '../../api/business'
import { actor, isBusiness, isAdmin, isPassenger, takeLegacyPreview } from '../../api/session'

type Flight = {flightId:string; flightNo:string; origin:string; destination:string; originName:string; destinationName:string; departure:string; arrival:string; scheduledDepartureUtc:string; originTimeZone:string}
type Terms = {productId:string; productCode:string; productName:string; termsVersion:string; premiumAmount:string;
 payoutAmount:string; cancellationAmount:string; cutoffMinutes:number; delayThresholdMinutes:number; coverageHours:number; exclusionText:string}
type Row = {policyId:string; flightId:string; productId:string; premiumAmount:string; status:string}
type Policy = Row & {termsSnapshot:Terms; effectiveAt:string; expiresAt:string}
type Account = {name:string; balance:string; reserve?:string; entries?:number}
type Reply = {mode:string; answer:string; context?:string; citations:{id:string; title:string; article:string; url:string; kind:string; body:string}[]}
const preview=ref(false),previewQa=ref(false)
const ready=ref(false)
const flights=ref<Flight[]>([]), products=ref<Terms[]>([]), rows=ref<Row[]>([])
const account=ref<Account>(), detail=ref<Policy>(), flightId=ref(''), productId=ref('')
const policyPage=ref(1),policyTotal=ref(0),policyStatus=ref('')
const busy=ref(false), asking=ref(false), problem=ref(''), receipt=ref(''), input=ref('到达延误119分钟赔吗')
const reply=ref<Reply>(), activeTab=ref(isBusiness.value&&isAdmin.value?'产品管理':'投保'),sampleId=ref(1), pending=ref('')
const tabs=computed(()=>isBusiness.value?(isAdmin.value?['产品管理','我的保单','历史试算']:['投保','我的保单','历史试算']):['投保','我的保单','历史试算','产品管理'])
const requestedFlight=useRoute().query.flightId
const selectionWarning=ref('')
let routeRequestHandled=false
const risk=ref<Rate>(),riskError=ref('')
const flight=computed(()=>flights.value.find(f=>f.flightId===flightId.value))
const offer=computed(()=>products.value.find(x=>x.productId===productId.value))
const terms=computed(()=>activeTab.value==='我的保单'?detail.value?.termsSnapshot:offer.value)
const sample=computed(()=>samples[sampleId.value])
const existing=computed(()=>rows.value.find(r=>r.flightId===flightId.value))
const route=(id:string)=>flights.value.find(f=>f.flightId===id)?.flightNo??id
const display=(iso:string)=>new Date(iso).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false})
// 只读预览使用课程标准版示例。签发页面始终按当前产品计算。
const cutoffMinutes=computed(()=>preview.value?120:offer.value?.cutoffMinutes)
const cutoff=computed(()=>flight.value&&cutoffMinutes.value
  ?display(new Date(Date.parse(flight.value.scheduledDepartureUtc)-cutoffMinutes.value*60000).toISOString()):'')
const money=(x:string)=>x.replace(/\.00$/,'')
const mode:Record<string,string>={CITED_EXTRACT:'条款核对',GROUNDED_GENERATION:'模型回答',NO_EVIDENCE:'未匹配',CLARIFICATION:'请补充时长'}
const example=['到达延误119分钟赔吗','到达延误120分钟赔吗','取消和延误能叠加吗','最晚什么时候能投保','中国规定和标准版延误门槛有何不同']
let turn=0
watch([activeTab,flightId,productId,detail],()=>{reply.value=undefined; turn++})
watch([flightId,productId,activeTab],()=>{problem.value='';receipt.value='';pending.value=''})
watch(flightId,id=>{if(id)selectionWarning.value=''})
function chooseFlight(){
  if(flights.value.some(f=>f.flightId===flightId.value))return
  // 航班详情页指定的航班失效时，必须让旅客重新确认行程。
  if(typeof requestedFlight==='string'){
    const match=!routeRequestHandled?flights.value.find(f=>f.flightId===requestedFlight):undefined
    routeRequestHandled=true
    flightId.value=match?.flightId||''
    if(!match)selectionWarning.value='原指定航班当前不可投保，请重新选择要购买的航班。'
    return
  }
  flightId.value=flights.value[0]?.flightId||''
}
let riskTurn=0
watch(flightId,async id=>{
  const turn=++riskTurn;risk.value=undefined;riskError.value=''
  if(!id)return
  try{
    const f=await get<{originAirportId:string;destinationAirportId:string}>('/flights/'+id)
    const result=await get<Rate|{items:Rate[]}>('/analytics/route-risk',{dateFrom:'2025-12-01',dateTo:'2026-01-01',originAirportId:f.originAirportId,destinationAirportId:f.destinationAirportId})
    if(turn===riskTurn){risk.value='items' in result?result.items[0]:result;if(!risk.value)riskError.value='该航线暂无有效历史样本。'}
  }catch{if(turn===riskTurn)riskError.value='航线风险统计暂不可用。'}
})
async function refresh(){
  if(isBusiness.value){
    const [offers,list]=await Promise.all([get<Page<Terms>>('/insurance-products',{pageSize:100,status:isPassenger.value?'ACTIVE':undefined}),get<Page<Row>>('/policies',{page:policyPage.value,pageSize:20,status:policyStatus.value})])
    products.value=offers.items;rows.value=list.items;policyTotal.value=list.total
    if(isPassenger.value){
      const [available,wallet]=await Promise.all([get<Page<ApiFlight>>('/flights',{dateFrom:dateOffset(-1),dateTo:dateOffset(30),dataSource:'SIMULATED',status:'SCHEDULED',pageSize:100}),actor.value?.walletId?get<ApiAccount>('/wallets/'+actor.value.walletId):Promise.resolve(undefined)])
      const candidates=[...available.items]
      if(typeof requestedFlight==='string'&&!candidates.some(f=>f.flightId===requestedFlight)){
        try{const selected=await get<ApiFlight>('/flights/'+requestedFlight);if(selected.status==='SCHEDULED'&&selected.dataSource==='SIMULATED')candidates.unshift(selected)}catch{/* 失效行程保留当前候选 */}
      }
      flights.value=candidates.flatMap(f=>{
        const departure=f.scheduledDepartureAt||localToUtc(f.scheduledDepartureLocal||'',f.originTimeZone)
        if(!departure)return []
        return [{flightId:f.flightId,flightNo:f.carrierCode+f.flightNumber,origin:f.originCode,destination:f.destinationCode,originName:f.originCode,destinationName:f.destinationCode,
          departure:f.flightDate+' '+localClock(departure,f.originTimeZone),arrival:localClock(f.scheduledArrivalAt,f.destinationTimeZone).replace(':',''),scheduledDepartureUtc:departure,originTimeZone:f.originTimeZone||''}]
      })
      chooseFlight()
      account.value=wallet?{name:'旅客 #'+actor.value?.passengerId,balance:wallet.balanceAmount}:undefined
    }
    if(!offer.value)productId.value=offers.items.find(p=>p.productCode==='STD')?.productId??offers.items[0]?.productId??''
    ready.value=true
    return
  }
  type Preview={flights:Flight[];account?:Account;readOnly?:boolean;questionsEnabled?:boolean}
  const demo=takeLegacyPreview<Preview>()??await request<Preview>('/policy-demo')
  const [offers,list]=demo.readOnly?[{items:[]},{items:[]}]:await Promise.all([
    request<{items:Terms[]}>('/insurance-products?pageSize=100'),request<{items:Row[]}>('/policies?pageSize=100')])
  preview.value=!!demo.readOnly
  previewQa.value=preview.value&&!!demo.questionsEnabled
  account.value=demo.account; flights.value=demo.flights; products.value=offers.items; rows.value=list.items
  // 保单可能属于已经结束的行程。每次刷新都以当前可选航班为准。
  chooseFlight()
  if(!offer.value) productId.value=offers.items.find(p=>p.productCode==='STD')?.productId??offers.items[0]?.productId??''
  ready.value=true
}
async function loadPolicies(next=1){
  if(!isBusiness.value)return
  problem.value=''
  try{
    const result=await get<Page<Row>>('/policies',{page:next,pageSize:20,status:policyStatus.value})
    rows.value=result.items;policyTotal.value=result.total;policyPage.value=next
    if(!rows.value.some(r=>r.policyId===detail.value?.policyId)){detail.value=undefined;if(rows.value[0])await openPolicy(rows.value[0])}
  }catch(e){problem.value=(e as Error).message}
}
onMounted(async()=>{try{await refresh(); if(rows.value[0]) detail.value=await request<Policy>('/policies/'+rows.value[0].policyId)}
  catch(e){problem.value=(e as Error).message||'航班信息加载失败，请核对服务和数据库连接。'}})
async function submit(){
  if(busy.value||preview.value||!isPassenger.value||!flight.value||!offer.value)return
  busy.value=true; problem.value='';receipt.value=''
  const storageKey='pending-policy-'+(actor.value?.userId||'demo')+'-'+flightId.value+'-'+productId.value
  try{
    pending.value ||= sessionStorage.getItem(storageKey)||crypto.randomUUID()
    if(isBusiness.value)sessionStorage.setItem(storageKey,pending.value)
    const result=await request<Policy>('/policies',{method:'POST',
      headers:{'Content-Type':'application/json','Idempotency-Key':pending.value},
      body:JSON.stringify({flightId:flightId.value,productId:productId.value})})
    detail.value=result;pending.value='';sessionStorage.removeItem(storageKey);receipt.value='保单 #'+result.policyId+' 已生效，已支付 '+result.premiumAmount+' 元'
    await refresh()
  }catch(e){problem.value=(e as Error).message}
  finally{busy.value=false}
}
async function openPolicy(row:Row){
  try{detail.value=await request<Policy>('/policies/'+row.policyId);activeTab.value='我的保单'}
  catch(e){problem.value=(e as Error).message}
}
const chatSource=computed(()=>activeTab.value==='我的保单'?{policyId:detail.value?.policyId}
  :{productId:productId.value,flightId:activeTab.value==='投保'?flight.value?.flightId:undefined})
async function ask(){
  if((!terms.value&&!previewQa.value)||asking.value||!input.value.trim())return
  reply.value=undefined;asking.value=true
  const current=++turn
  try{
    const source=previewQa.value ? {flightId:flightId.value}
      : activeTab.value==='我的保单' ? {policyId:detail.value?.policyId}
      : {productId:productId.value,flightId:activeTab.value==='投保'?flight.value?.flightId:undefined}
    const result=await request<Reply>('/policy-questions',{method:'POST',headers:{'Content-Type':'application/json'},
      body:JSON.stringify({...source,question:input.value.trim()})})
    if(current===turn)reply.value=result
  }catch(e){if(current===turn)reply.value={mode:'NO_EVIDENCE',answer:(e as Error).message,citations:[]}}
  finally{asking.value=false}
}
</script>

<template>
  <div class="desk">
    <div class="heading">
      <h1>航班延误险</h1><span class="badge">{{ preview?'航班只读预览':isBusiness?(isAdmin?'保险管理':'在线投保'):'模拟投保' }}</span>
      <nav v-if="ready&&!preview"><button v-for="tab in tabs" :key="tab" :class="{chosen:activeTab===tab}"
        :disabled="busy" @click="activeTab=tab">{{ tab }}</button></nav>
    </div>
    <p v-if="!ready" role="status">{{ problem||'正在载入行程…' }}</p>
    <div v-else-if="activeTab==='产品管理'"><ProductManager :offers="products" @changed="refresh().catch(e=>problem=e.message)"/></div>
    <div v-else :class="(preview&&!previewQa)||(isBusiness&&isAdmin)?'preview':'grid'">
      <section>
        <template v-if="activeTab==='投保'&&flight">
          <div class="ticket">
            <label>选择行程
              <select aria-label="航班" v-model="flightId" :disabled="busy">
                <option v-for="f in flights" :value="f.flightId" :key="f.flightId">{{ f.flightNo }}　{{ f.departure.slice(0,10) }}　{{ f.origin }} → {{ f.destination }}</option>
              </select>
            </label>
            <div class="route">
              <div><strong>{{ flight.departure.slice(-5) }}</strong><div>{{ flight.originName }} · {{ flight.origin }}（当地）</div></div>
              <div class="path"><small>{{ flight.flightNo }}　直飞</small><div class="line">
                <svg width="28" height="22" viewBox="0 0 28 22" role="img" aria-label="飞往"><path fill="currentColor" d="M1 4h3l4 5h4L8 0h3l8 9h5q6 2 0 4h-5l-8 9H8l4-9H8l-4 5H1l2-7Z"/></svg></div></div>
              <div><strong>{{ flight.arrival.length===4?flight.arrival.slice(0,2)+':'+flight.arrival.slice(2):'—' }}</strong><div>{{ flight.destinationName }} · {{ flight.destination }}</div></div>
            </div>
            <div v-if="cutoff" class="cut">{{ preview?'标准版示例 · ':'' }}计划起飞前 {{ cutoffMinutes }} 分钟截止　·　{{ cutoff }}（北京时间）</div>
          </div>
          <div v-if="risk" class="callout tone-yellow"><strong>航线历史风险 · 2025 年 12 月</strong><br/>有效样本 {{ risk.eligibleFlights }} 班，延误率 {{ percent(risk.delayRate) }}。{{ risk.lowSample?'样本量较低，请谨慎参考。':'' }}</div>
          <p v-else-if="riskError" class="fine">{{ riskError }}</p>
          <p v-if="preview" class="fine">行程按起降机场当地时间显示。此处仅预览计划航班，投保和支付在隔离测试库中演示。</p>
          <p v-else-if="!offer" role="status">暂无在售保障方案。</p>
          <template v-else>
          <h2>选择保障方案</h2>
          <div class="choices">
            <button v-for="p in products" :key="p.productId" :aria-pressed="p.productId===productId" :disabled="busy"
                    @click="productId=p.productId">
              <b>{{ p.productName }}</b><span class="radio"></span>
              <div class="price">¥ <strong>{{ money(p.premiumAmount) }}</strong><small> / 份</small></div>
              <div>到达延误满 {{ p.delayThresholdMinutes }} 分钟</div>
              <div>赔付 <b>{{ money(p.payoutAmount) }}</b> 元</div>
            </button>
          </div>
          <div class="fine">航班取消赔 {{ money(offer.cancellationAmount) }} 元，同一保单仅赔一次。{{ offer.exclusionText }}</div>
          <div class="pay">
            <div><small>应付保费 · {{ offer.productName }} v{{ offer.termsVersion }}</small><b>¥ {{ offer.premiumAmount }}</b></div>
            <button class="primary" @click="submit" :disabled="busy">{{ busy?'提交中…':'确认投保并支付' }}</button>
          </div>
          <div v-if="problem||receipt||existing" role="status" class="notice" :class="{error:problem}">
            <span>{{ problem||receipt||'该航班已有保单' }}</span>
            <button v-if="existing" @click="openPolicy(existing)">查看保单 →</button>
          </div>
          </template>
        </template>
        <template v-else-if="activeTab==='投保'&&flights.length">
          <div class="ticket"><label>重新选择行程<select aria-label="航班" v-model="flightId"><option value="" disabled>请选择要投保的航班</option><option v-for="f in flights" :key="f.flightId" :value="f.flightId">{{ f.flightNo }}　{{ f.departure.slice(0,10) }}　{{ f.origin }} → {{ f.destination }}</option></select></label></div>
          <p class="callout tone-yellow" role="status">{{ selectionWarning||'请选择航班后再进行投保。' }}</p>
        </template>
        <template v-else-if="activeTab==='我的保单'">
          <h2>{{ isBusiness&&isAdmin?'全部保单':'我的保单' }} · {{ isBusiness?policyTotal:rows.length }} 份</h2>
          <div v-if="isBusiness" class="button-row" style="margin:12px 0"><label class="field">保单状态<select v-model="policyStatus" @change="loadPolicies()"><option value="">全部</option><option value="ACTIVE">已生效</option><option value="PENDING">待生效</option><option value="EXPIRED">已到期</option><option value="CANCELLED">已取消</option></select></label><button class="button small-button" :disabled="policyPage<=1" @click="loadPolicies(policyPage-1)">上一页</button><span class="muted">第 {{ policyPage }} 页</span><button class="button small-button" :disabled="policyPage*20>=policyTotal" @click="loadPolicies(policyPage+1)">下一页</button></div>
          <div v-if="!rows.length" class="panel">尚无保单。选择行程和保障方案后即可投保。</div>
          <template v-else>
            <div class="chips"><button v-for="r in rows" :key="r.policyId" :aria-pressed="detail?.policyId===r.policyId" @click="openPolicy(r)">#{{ r.policyId }}　{{ route(r.flightId) }}</button></div>
            <div v-if="detail&&terms" class="panel">
              <div class="heading"><h2>保单 #{{ detail.policyId }}　{{ route(detail.flightId) }}</h2><span class="badge">{{ detail.status }}</span></div>
              <dl>
                <dt>签发版本</dt><dd>{{ terms.productName }} v{{ terms.termsVersion }}</dd>
                <dt>实付保费</dt><dd>{{ detail.premiumAmount }} 元</dd>
                <dt>延误责任</dt><dd>到达延误满 {{ terms.delayThresholdMinutes }} 分钟赔 {{ terms.payoutAmount }} 元</dd>
                <dt>取消责任</dt><dd>{{ terms.cancellationAmount }} 元，与延误赔付互斥</dd>
                <dt>生效时间</dt><dd>{{ display(detail.effectiveAt) }}（北京时间）</dd>
                <dt>保障截止</dt><dd>{{ display(detail.expiresAt) }}（不含）</dd>
                <dt>特殊情形</dt><dd>{{ terms.exclusionText }}</dd>
              </dl>
              <details><summary>查看签发时的条款快照</summary><pre>{{ JSON.stringify(terms,null,2) }}</pre></details>
            </div>
          </template>
        </template>
        <template v-else-if="activeTab==='历史试算'&&offer">
          <div class="panel">
            <h2>BTS 航班样本 · 2024 年 1 月</h2>
            <p>选择一条真实历史记录，按当前模拟条款试算。假定事件发生在保障期内，仅比较触发条件。</p>
            <div class="chips"><button v-for="p in products" :key="p.productId" :aria-pressed="productId===p.productId" @click="productId=p.productId">{{ p.productName }}</button></div>
            <div class="table"><table><thead><tr><th>日期</th><th>航班</th><th>航线</th><th>到达延误</th></tr></thead>
              <tbody><tr v-for="(r,i) in samples" :key="r.flight" :class="{marked:i===sampleId}" @click="sampleId=i">
                <td>{{ r.date.slice(5) }}</td><td><button @click="sampleId=i">{{ r.flight }}</button></td><td>{{ r.route }}</td>
                <td>{{ r.cancelled?'取消':r.minutes+' 分钟' }}</td></tr></tbody></table></div>
            <div class="notice">{{ sample.cancelled?'航班取消，按取消条款试算 '+offer.cancellationAmount+' 元':
              sample.minutes!>=offer.delayThresholdMinutes?sample.minutes+' ≥ '+offer.delayThresholdMinutes+' 分钟，试算 '+offer.payoutAmount+' 元':
              sample.minutes+' < '+offer.delayThresholdMinutes+' 分钟，未达门槛' }}</div>
            <small>来源 · BTS Reporting Carrier On-Time Performance，取 ArrDelay 和 Cancelled。试算不写入资金流水。</small>
          </div>
        </template>
        <p v-else role="status">{{ activeTab==='投保'?'暂无可投保航班。':'暂无在售保障方案。' }}</p>
      </section>
      <aside v-if="(account&&!preview)||(previewQa&&flight)" :class="{standalone:previewQa}">
        <div v-if="account&&!preview" class="panel wallet">
          <div class="split"><b>{{ account.name }} · 旅客钱包</b><small>CNY</small></div>
          <strong>¥ {{ account.balance }}</strong>
          <div v-if="account.entries!==undefined" class="split"><span>本账户保费流水</span><b>{{ account.entries }} 笔</b></div>
          <div v-if="account.reserve!==undefined" class="split"><span>模拟准备金余额</span><b>{{ account.reserve }} 元</b></div>
        </div>
        <div class="panel qa" v-if="(terms||previewQa)&&isPassenger">
          <h2>条款问答</h2>
          <small v-if="previewQa">标准版 v1.0 · 课程示例 · {{ flight?.flightNo }} 模拟航班</small>
          <small v-else-if="terms">{{ activeTab==='我的保单'?'保单 #'+detail?.policyId+' 快照':'当前方案' }} · {{ terms.productName }} v{{ terms.termsVersion }}</small>
          <AssistantChat v-if="isBusiness" topic="policy" :key="activeTab+JSON.stringify(chatSource)" :source="chatSource"
            :prompts="[...(flight||detail?['结合这条航线的历史风险和保障条款，如何选择保险？']:[]),'三种保险有什么区别？','到达延误2小时赔吗','取消和延误能叠加吗','最晚什么时候能投保']"/>
          <template v-else>
          <div class="chips"><button v-for="q in example" :key="q" @click="input=q;ask()" :disabled="asking">{{ q }}</button></div>
          <form @submit.prevent="ask"><input aria-label="条款问题" v-model="input" placeholder="输入条款问题" maxlength="160" :disabled="asking" @input="reply=undefined;turn++"/>
            <button class="primary" :disabled="asking||!input.trim()">提问</button></form>
          <div aria-live="polite">
            <p v-if="asking">正在查阅条款…</p>
            <div v-if="reply" class="reply">
              <small v-if="mode[reply.mode]">{{ mode[reply.mode] }}</small>
              <p v-if="reply.context" class="facts">{{ reply.context }}</p>
              <p>{{ reply.answer }}</p>
              <small v-if="reply.citations.length">引用依据 · {{ reply.citations.length }} 条</small>
              <div v-for="c in reply.citations" :key="c.id">
                <details v-if="c.kind==='PUBLIC'"><summary>{{ c.title }} · {{ c.article }}</summary>
                  {{ c.body }} <a :href="c.url" target="_blank" rel="noopener">原文 ↗</a>
                </details>
                <details v-else><summary>{{ c.id }} · {{ c.article }}</summary>{{ c.body }}</details>
              </div>
            </div>
          </div>
          </template>
        </div>
      </aside>
    </div>
  </div>
</template>
<style scoped src="./policy.css"></style>
