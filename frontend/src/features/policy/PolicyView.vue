<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { request } from '../../api/http'
import samples from './replay.json'

type Flight = {flightId:string; flightNo:string; origin:string; destination:string; originName:string; destinationName:string; departure:string; arrival:string; scheduledDepartureUtc:string; originTimeZone:string}
type Terms = {productId:string; productCode:string; productName:string; termsVersion:string; premiumAmount:string;
 payoutAmount:string; cancellationAmount:string; cutoffMinutes:number; delayThresholdMinutes:number; coverageHours:number; exclusionText:string}
type Row = {policyId:string; flightId:string; productId:string; premiumAmount:string; status:string}
type Policy = Row & {termsSnapshot:Terms; effectiveAt:string; expiresAt:string}
type Account = {name:string; balance:string; reserve:string; entries:number}
type Reply = {mode:string; answer:string; context?:string; citations:{id:string; title:string; article:string; url:string; kind:string; body:string}[]}
const preview=ref(false),previewQa=ref(false)
const flights=ref<Flight[]>([]), products=ref<Terms[]>([]), rows=ref<Row[]>([])
const account=ref<Account>(), detail=ref<Policy>(), flightId=ref(''), productId=ref('')
const busy=ref(false), asking=ref(false), problem=ref(''), receipt=ref(''), input=ref('到达延误119分钟赔吗')
const reply=ref<Reply>(), activeTab=ref('投保'),sampleId=ref(1), pending=ref('')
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
async function refresh(){
  const demo=await request<{flights:Flight[];account?:Account;readOnly?:boolean;questionsEnabled?:boolean}>('/policy-demo')
  const [offers,list]=demo.readOnly?[{items:[]},{items:[]}]:await Promise.all([
    request<{items:Terms[]}>('/insurance-products?pageSize=100'),request<{items:Row[]}>('/policies?pageSize=100')])
  preview.value=!!demo.readOnly
  previewQa.value=preview.value&&!!demo.questionsEnabled
  account.value=demo.account; flights.value=demo.flights; products.value=offers.items; rows.value=list.items
  // 保单可能属于已经结束的行程。每次刷新都以当前可选航班为准。
  if(!demo.flights.some(f=>f.flightId===flightId.value)) flightId.value=demo.flights[0]?.flightId??''
  if(!offer.value) productId.value=offers.items.find(p=>p.productCode==='STD')?.productId??offers.items[0]?.productId
}
onMounted(async()=>{try{await refresh(); if(rows.value[0]) detail.value=await request<Policy>('/policies/'+rows.value[0].policyId)}
  catch{problem.value='航班信息加载失败，请核对服务和数据库连接。'}})
async function submit(){
  if(busy.value||preview.value||!flight.value||!offer.value)return
  busy.value=true; problem.value='';receipt.value=''
  try{
    pending.value ||= crypto.randomUUID()
    const result=await request<Policy>('/policies',{method:'POST',
      headers:{'Content-Type':'application/json','Idempotency-Key':pending.value},
      body:JSON.stringify({flightId:flightId.value,productId:productId.value})})
    detail.value=result;pending.value=''; receipt.value='保单 #'+result.policyId+' 已生效，已支付 '+result.premiumAmount+' 元'
    await refresh()
  }catch(e){problem.value=(e as Error).message}
  finally{busy.value=false}
}
async function openPolicy(row:Row){
  try{detail.value=await request<Policy>('/policies/'+row.policyId);activeTab.value='我的保单'}
  catch(e){problem.value=(e as Error).message}
}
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
      <h1>航班延误险</h1><span class="badge">{{ preview?'航班只读预览':'模拟投保' }}</span>
      <nav v-if="account&&!preview"><button v-for="tab in ['投保','我的保单','历史试算']" :key="tab" :class="{chosen:activeTab===tab}"
        :disabled="busy" @click="activeTab=tab">{{ tab }}</button></nav>
    </div>
    <p v-if="!account&&!preview" role="status">{{ problem||'正在载入行程…' }}</p>
    <div v-else :class="preview&&!previewQa?'preview':'grid'">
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
              <div><strong>{{ flight.arrival.slice(0,2) }}:{{ flight.arrival.slice(2) }}</strong><div>{{ flight.destinationName }} · {{ flight.destination }}</div></div>
            </div>
            <div v-if="cutoff" class="cut">{{ preview?'标准版示例 · ':'' }}计划起飞前 {{ cutoffMinutes }} 分钟截止　·　{{ cutoff }}（北京时间）</div>
          </div>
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
        <template v-else-if="activeTab==='我的保单'">
          <h2>我的保单 · {{ rows.length }} 份</h2>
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
          <div class="split"><span>本账户保费流水</span><b>{{ account.entries }} 笔</b></div>
          <div class="split"><span>模拟准备金余额</span><b>{{ account.reserve }} 元</b></div>
        </div>
        <div class="panel qa" v-if="terms||previewQa">
          <h2>条款问答</h2>
          <small v-if="previewQa">标准版 v1.0 · 课程示例 · {{ flight?.flightNo }} 模拟航班</small>
          <small v-else-if="terms">{{ activeTab==='我的保单'?'保单 #'+detail?.policyId+' 快照':'当前方案' }} · {{ terms.productName }} v{{ terms.termsVersion }}</small>
          <div class="chips"><button v-for="q in example" :key="q" @click="input=q;ask()" :disabled="asking">{{ q }}</button></div>
          <form @submit.prevent="ask"><input aria-label="条款问题" v-model="input" placeholder="输入条款问题" maxlength="160" :disabled="asking" @input="reply=undefined;turn++"/>
            <button class="primary" :disabled="asking||!input.trim()">提问</button></form>
          <div aria-live="polite">
            <p v-if="asking">正在查阅条款…</p>
            <div v-if="reply" class="reply">
              <small>{{ mode[reply.mode] }}</small>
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
        </div>
      </aside>
    </div>
  </div>
</template>
<style scoped src="./policy.css"></style>
