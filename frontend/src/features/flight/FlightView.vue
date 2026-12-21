<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { get, write, dateOffset, label, minutes, time, type Flight, type Page, type Operation, type Lookup } from '../../api/business'
import { demoMode } from '../../api/demo'
import { isAdmin, isOperator, isPassenger } from '../../api/session'
import PageHeader from '../../components/PageHeader.vue'
import AppIcon from '../../components/AppIcon.vue'
import Feedback from '../../components/Feedback.vue'
import StatusBadge from '../../components/StatusBadge.vue'
const route=useRoute()
const filters=reactive({dateFrom:'2025-12-01',dateTo:'2026-01-01',carrierId:'',originAirportId:'',destinationAirportId:'',flightNumber:'',status:'',dataSource:''})
const states=['SCHEDULED','DEPARTED','ARRIVED','CANCELLED','DIVERTED']
const carriers=ref<Lookup[]>([]),airports=ref<Lookup[]>([]),items=ref<Flight[]>([]),total=ref(0),page=ref(1)
const loading=ref(false),error=ref(''),detail=ref<Flight>(),operations=ref<Operation[]>([]),detailError=ref(''),updating=ref(false),notice=ref('')
const modal=ref<HTMLDialogElement>()
const createModal=ref<HTMLDialogElement>(),createError=ref(''),creating=ref(false)
const aircraft=ref<{aircraftId:string;tailNumber:string}[]>([])
const draft=reactive({carrierId:'',flightNumber:'',originAirportId:'',destinationAirportId:'',aircraftId:'',departure:dateOffset(3)+'T14:00',arrival:dateOffset(3)+'T16:00'})
const edit=reactive({status:'DEPARTED',arrivalDelayMinutes:'' as string|number,occurredAt:'',cancellationCode:'',correctionReason:''})
const terminal=computed(()=>['ARRIVED','CANCELLED','DIVERTED'].includes(detail.value?.status||''))
const allowedStates=computed(()=>detail.value?.status==='SCHEDULED'?['DEPARTED','CANCELLED']:detail.value?.status==='DEPARTED'?['ARRIVED','DIVERTED']:['ARRIVED','CANCELLED','DIVERTED'])
const canLogs=computed(()=>isAdmin.value||isOperator.value)
const replaying=ref(false),pendingEvent=ref('')
const cursorMode=ref(!demoMode),cursors=ref<string[]>(['']),nextCursor=ref('')
type FlightPage=Page<Flight>&{hasMore?:boolean;nextCursor?:string|null}
const filtersApplied=ref({...filters})
let listEpoch=0,detailEpoch=0
const detailLoading=ref(false)
function fullHistory(){
  filters.dateFrom='2024-01-01'
  filters.dateTo='2026-01-01'
  filters.dataSource='BTS'
  cursorMode.value=!demoMode
  search()
}
function search(){filtersApplied.value={...filters};cursors.value=[''];load(1)}
async function load(next=1){
  const epoch=++listEpoch,applied=filtersApplied.value
  if(!(applied.dateFrom<applied.dateTo&&Date.parse(applied.dateTo)-Date.parse(applied.dateFrom)<=731*86400000)){loading.value=false;error.value='请选择不超过 731 天的有效日期区间（截止日期不含当天）。';return}
  if(applied.originAirportId&&applied.originAirportId===applied.destinationAirportId){loading.value=false;error.value='始发机场与到达机场不能相同';return}
  loading.value=true;error.value=''
  try{const params=cursorMode.value?{...filtersApplied.value,cursor:cursors.value[next-1]||'',pageSize:12}:{...filtersApplied.value,page:next,pageSize:12}
    const response=await get<FlightPage>('/flights',params);if(epoch!==listEpoch)return;items.value=response.items;total.value=response.total||0;page.value=next;nextCursor.value=response.nextCursor||''}
  catch(e){if(epoch===listEpoch){error.value=(e as Error).message;items.value=[];total.value=0}}
  finally{if(epoch===listEpoch)loading.value=false}
}
function preset(simulated:boolean){Object.assign(filters,{dateFrom:simulated?dateOffset(): '2025-12-01',dateTo:simulated?dateOffset(14):'2026-01-01',carrierId:'',originAirportId:'',destinationAirportId:'',flightNumber:'',status:'',dataSource:simulated?'SIMULATED':''});search()}
function nextPage(){if(cursorMode.value){if(!nextCursor.value)return;cursors.value[page.value]=nextCursor.value}load(page.value+1)}
function displayClock(f:Flight,kind:'departure'|'arrival'){
  const hhmm=kind==='departure'?f.scheduledDepartureHhmm:f.scheduledArrivalHhmm, iso=kind==='departure'?f.scheduledDepartureAt:f.scheduledArrivalAt
  if(hhmm!=null){const digits=String(hhmm).padStart(4,'0');return digits.slice(0,2)+':'+digits.slice(2)}
  if(kind==='departure'&&f.scheduledDepartureLocal)return f.scheduledDepartureLocal.slice(11,16)
  const zone=kind==='departure'?f.originTimeZone:f.destinationTimeZone
  if(iso&&zone){try{return new Intl.DateTimeFormat('zh-CN',{timeZone:zone,hour:'2-digit',minute:'2-digit',hourCycle:'h23'}).format(new Date(iso))}catch{return '—'}}
  return iso?time(iso):'—'
}
function fill(f:Flight){
  const status=f.status==='SCHEDULED'?'DEPARTED':'ARRIVED'
  const eventTime=status==='DEPARTED'?f.scheduledDepartureAt:f.scheduledArrivalAt
  Object.assign(edit,{status,arrivalDelayMinutes:'',occurredAt:eventTime?.slice(0,16)||new Date().toISOString().slice(0,16),cancellationCode:'',correctionReason:''})
}
function closeDetail(){if(!updating.value&&!replaying.value){detailEpoch++;detailLoading.value=false;modal.value?.close()}}
function cancelDetail(event:Event){if(updating.value||replaying.value)event.preventDefault();else{detailEpoch++;detailLoading.value=false}}
async function openFlight(id:string){
  const epoch=++detailEpoch;detailLoading.value=true
  detail.value=undefined;detailError.value='';notice.value='';pendingEvent.value='';operations.value=[];modal.value?.showModal()
  try{
    const f=await get<Flight>('/flights/'+id);if(epoch!==detailEpoch)return;detail.value=f;fill(f)
    if(canLogs.value){const result=await get<Page<Operation>>('/flights/'+id+'/operations');if(epoch===detailEpoch)operations.value=result.items}
  }catch(e){if(epoch===detailEpoch)detailError.value=(e as Error).message}
  finally{if(epoch===detailEpoch)detailLoading.value=false}
}
async function submit(){
  if(!detail.value||detailLoading.value||updating.value||replaying.value)return
  updating.value=true;detailError.value='';notice.value=''
  const values={status:edit.status,version:detail.value.version,occurredAt:new Date(edit.occurredAt+'Z').toISOString(),arrivalDelayMinutes:edit.status==='ARRIVED'&&edit.arrivalDelayMinutes!==''?Number(edit.arrivalDelayMinutes):undefined,cancellationCode:edit.status==='CANCELLED'?edit.cancellationCode||undefined:undefined,correctionReason:terminal.value?edit.correctionReason.trim():undefined}
  try{const result=await write<{event?:Operation;claims?:{pending?:boolean;processed?:number;awaitingPayment?:number}}>('/flights/'+detail.value.flightId+'/operations','PATCH',values);const id=detail.value.flightId;detail.value=await get<Flight>('/flights/'+id);fill(detail.value);operations.value=(await get<Page<Operation>>('/flights/'+id+'/operations')).items;pendingEvent.value=result.claims?.pending?result.event?.eventId||'':'';notice.value=pendingEvent.value?'运控已提交，部分理赔待补偿处理。':'运控更新已提交，版本及日志已刷新。';load(page.value)}
  catch(e){detailError.value=(e as Error).message}finally{updating.value=false}
}
async function createFlight(){
  if(creating.value)return
  creating.value=true;createError.value=''
  try{const f=await write<Flight>('/flights','POST',{carrierId:draft.carrierId,flightNumber:draft.flightNumber.toUpperCase(),originAirportId:draft.originAirportId,destinationAirportId:draft.destinationAirportId,aircraftId:draft.aircraftId||undefined,scheduledDepartureAt:new Date(draft.departure+'Z').toISOString(),scheduledArrivalAt:new Date(draft.arrival+'Z').toISOString()})
    createModal.value?.close();preset(true);await openFlight(f.flightId)
  }catch(e){createError.value=(e as Error).message}finally{creating.value=false}
}
async function replay(eventId:string){if(updating.value||replaying.value)return;replaying.value=true;detailError.value='';try{const result=await write<{pending?:boolean}>('/internal/claim-events','POST',{eventId});notice.value=result.pending?'事件仍有待处理事项':'事件已重放';pendingEvent.value=result.pending?eventId:''}catch(e){detailError.value=(e as Error).message}finally{replaying.value=false}}
function updateEventTime(){if(!detail.value)return;const iso=edit.status==='DEPARTED'?detail.value.scheduledDepartureAt:edit.status==='ARRIVED'?detail.value.scheduledArrivalAt:null;if(iso)edit.occurredAt=iso.slice(0,16);edit.arrivalDelayMinutes='';edit.cancellationCode=''}
async function lookupAll(path:string,maximum=20){const rows:Record<string,string>[]=[];for(let page=1;page<=maximum;page++){const result=await get<Page<Record<string,string>>>(path,{page,pageSize:100});rows.push(...result.items);if(rows.length>=result.total||result.items.length<100)break}return rows}
onMounted(async()=>{
  const results=await Promise.allSettled([lookupAll('/carriers'),lookupAll('/airports'),isOperator.value?get<Page<{aircraftId:string;tailNumber:string}>>('/aircraft',{pageSize:100}):Promise.resolve(undefined)])
  if(results[0].status==='fulfilled')carriers.value=results[0].value.map(r=>({id:r.carrierId||r.id,code:r.carrierCode||r.code,name:r.carrierName||r.name}))
  if(results[1].status==='fulfilled')airports.value=results[1].value.map(r=>({id:r.airportId||r.id,code:r.airportCode||r.code,name:r.airportName||r.name}))
  if(results[2].status==='fulfilled'&&results[2].value)aircraft.value=results[2].value.items
  search()
  if(typeof route.query.flightId==='string')openFlight(route.query.flightId)
})
</script>
<template>
  <PageHeader title="航班运控" description="检索航班、查看延误归因与运控日志。" icon="plane" tone="blue"><template #actions><button class="button" @click="preset(false)">历史航班</button><button class="button accent-button" @click="preset(true)"><AppIcon name="plane" :size="17"/>近期联调航班</button><button v-if="isOperator" class="button primary-button" @click="createError='';createModal?.showModal()">新建模拟航班</button></template></PageHeader>
  <div class="stack">
    <section class="panel"><header class="panel-heading"><div><h2>航班检索</h2><p>按始发地计划日期检索，单次最多 731 天。</p></div><AppIcon name="search" :size="25"/></header>
      <form class="filters" @submit.prevent="search()">
        <label>开始日期<input type="date" v-model="filters.dateFrom" required/></label><label>截止日期（不含）<input type="date" v-model="filters.dateTo" required/></label>
        <label>航司<select v-model="filters.carrierId"><option value="">全部航司</option><option v-for="c in carriers" :key="c.id" :value="c.id">{{ c.code }} {{ c.name }}</option></select></label>
        <label>航班号<input v-model.trim="filters.flightNumber" placeholder="例如 9901"/></label>
        <label>始发机场<select v-model="filters.originAirportId"><option value="">全部机场</option><option v-for="a in airports" :key="a.id" :value="a.id">{{ a.code }} {{ a.name }}</option></select></label>
        <label>到达机场<select v-model="filters.destinationAirportId"><option value="">全部机场</option><option v-for="a in airports" :key="a.id" :value="a.id">{{ a.code }} {{ a.name }}</option></select></label>
        <label>航班状态<select v-model="filters.status"><option value="">全部状态</option><option v-for="s in states" :key="s" :value="s">{{ label(s) }}</option></select></label>
        <label>数据来源<select v-model="filters.dataSource"><option value="">全部来源</option><option value="BTS">BTS 历史</option><option value="SIMULATED">模拟航班</option></select></label>
        <div class="button-row"><label v-if="!demoMode" style="display:flex;align-items:center;gap:7px"><input v-model="cursorMode" type="checkbox" style="width:17px;min-height:17px;box-shadow:none" @change="search()"/>深分页模式</label><button type="button" class="button" :disabled="loading" @click="fullHistory">完整两年</button><button type="button" class="button" @click="preset(false)">重置</button><button class="button primary-button" :disabled="loading"><AppIcon name="search" :size="17"/>查询航班</button></div>
      </form>
    </section>
    <section class="panel"><header class="panel-heading"><div><h2>航班列表</h2><p>{{ demoMode?'本机模拟样本':'数据库查询' }} · {{ cursorMode?'本页 '+items.length+' 条':'共 '+total.toLocaleString()+' 条' }}</p></div><button class="icon-button" aria-label="刷新航班列表" @click="load(page)"><AppIcon name="refresh"/></button></header>
      <Feedback :loading="loading" :error="error" :empty="!items.length"/>
      <div v-if="items.length" class="table-wrap"><table><thead><tr><th>航班 / 日期</th><th>航线</th><th>计划起降（当地）</th><th>状态</th><th>到达延误</th><th>来源</th><th>操作</th></tr></thead><tbody><tr v-for="f in items" :key="f.flightId"><td><strong class="mono">{{ f.carrierCode }}{{ f.flightNumber }}</strong><div class="muted">{{ f.flightDate }}</div></td><td class="mono">{{ f.originCode }} → {{ f.destinationCode }}</td><td class="mono">{{ displayClock(f,'departure') }} → {{ displayClock(f,'arrival') }}</td><td><StatusBadge :value="f.status"/></td><td>{{ minutes(f.arrivalDelayMinutes) }}</td><td>{{ demoMode?'模拟样本':label(f.dataSource) }}</td><td><button class="button" @click="openFlight(f.flightId)">查看详情 <AppIcon name="arrow" :size="13"/></button></td></tr></tbody></table></div>
      <div v-if="items.length||page>1" class="table-meta"><span>第 {{ page }}{{ cursorMode?'':' / '+Math.max(1,Math.ceil(total/12)) }} 页</span><div class="button-row"><button class="button small-button" :disabled="page<=1||loading" @click="load(page-1)">上一页</button><button class="button small-button" :disabled="loading||(cursorMode?!nextCursor:page*12>=total)" @click="nextPage()">下一页</button></div></div>
    </section>
  </div>
  <dialog ref="createModal" class="dialog" @cancel="creating&&$event.preventDefault()"><header class="panel-heading"><div><h2>新建模拟航班</h2><p>用于运控、投保及理赔业务演示。</p></div><button class="icon-button" aria-label="关闭新建" :disabled="creating" @click="createModal?.close()"><AppIcon name="close"/></button></header>
    <form class="form-grid" @submit.prevent="createFlight"><label>航班号<input v-model.trim="draft.flightNumber" required maxlength="8" placeholder="例如 9904"/></label><label>航司<select v-model="draft.carrierId" required><option value="">选择航司</option><option v-for="c in carriers" :key="c.id" :value="c.id">{{ c.code }} {{ c.name }}</option></select></label><label>始发机场<select v-model="draft.originAirportId" required><option value="">选择始发机场</option><option v-for="a in airports" :key="a.id" :value="a.id">{{ a.code }} {{ a.name }}</option></select></label><label>目的机场<select v-model="draft.destinationAirportId" required><option value="">选择目的机场</option><option v-for="a in airports" :key="a.id" :value="a.id">{{ a.code }} {{ a.name }}</option></select></label><label>计划出发（UTC）<input type="datetime-local" v-model="draft.departure" required/></label><label>计划到达（UTC）<input type="datetime-local" v-model="draft.arrival" required/></label><label class="full-width">飞机（选填）<select v-model="draft.aircraftId"><option value="">暂不指定</option><option v-for="a in aircraft" :key="a.aircraftId" :value="a.aircraftId">{{ a.tailNumber }}</option></select></label><p v-if="createError" class="callout tone-pink full-width">{{ createError }}</p><button class="button primary-button full-width" :disabled="creating">创建航班</button></form>
  </dialog>
  <dialog ref="modal" class="dialog" @cancel="cancelDetail"><header class="panel-heading"><div><h2>{{ detail?detail.carrierCode+detail.flightNumber+' 航班详情':'航班详情' }}</h2><p v-if="detail">版本 {{ detail.version }} · {{ detail.flightDate }}</p></div><button class="icon-button" aria-label="关闭详情" :disabled="updating||replaying" @click="closeDetail"><AppIcon name="close"/></button></header>
    <Feedback v-if="!detail" :loading="!detailError" :error="detailError"/>
    <template v-if="detail"><div class="detail-grid"><div><small>航线</small><strong class="mono">{{ detail.originCode }} → {{ detail.destinationCode }}</strong></div><div><small>航班状态</small><StatusBadge :value="detail.status"/></div><div><small>到达延误</small><strong>{{ minutes(detail.arrivalDelayMinutes) }}</strong></div></div>
      <div class="button-row" v-if="isPassenger&&detail.status==='SCHEDULED'&&detail.dataSource==='SIMULATED'"><RouterLink :to="{path:'/policies',query:{flightId:detail.flightId}}" class="button accent-button" @click="closeDetail">为此航班投保 →</RouterLink></div>
      <form v-if="isOperator&&detail.dataSource==='SIMULATED'" @submit.prevent="submit" class="stack"><h3>运控状态更新</h3><div class="form-grid"><label>航班状态<select v-model="edit.status" @change="updateEventTime"><option v-for="s in allowedStates" :key="s" :value="s">{{ label(s) }}</option></select></label><label>事件发生时刻（UTC）<input type="datetime-local" v-model="edit.occurredAt" required/></label><label v-if="edit.status==='ARRIVED'">到达延误（分钟，选填）<input type="number" v-model="edit.arrivalDelayMinutes" placeholder="新建航班由后端计算"/></label><label v-if="edit.status==='CANCELLED'">取消原因<select v-model="edit.cancellationCode"><option value="">未填写</option><option value="A">A 航司</option><option value="B">B 天气</option><option value="C">C 空管</option><option value="D">D 安检</option></select></label><label v-if="terminal" class="full-width">终态更正依据<textarea v-model="edit.correctionReason" required maxlength="256"/></label></div><button class="button primary-button" :disabled="detailLoading||updating||replaying">保存运控更新</button></form>
      <p v-else-if="detail.dataSource==='BTS'" class="callout">真实历史记录只读。</p><p v-if="notice" class="callout tone-green">{{ notice }}</p><p v-if="detailError" class="callout tone-pink">{{ detailError }}</p>
      <button v-if="pendingEvent" class="button accent-button" :disabled="detailLoading||updating||replaying" @click="replay(pendingEvent)">重放理赔事件 #{{ pendingEvent }}</button>
      <h3 style="margin-top:20px">延误归因（分钟）</h3><div class="detail-grid"><div v-for="c in [{name:'航司',value:detail.carrierDelayMinutes},{name:'天气',value:detail.weatherDelayMinutes},{name:'空管',value:detail.nasDelayMinutes},{name:'安检',value:detail.securityDelayMinutes},{name:'前序飞机',value:detail.lateAircraftDelayMinutes}]" :key="c.name"><small>{{ c.name }}</small><strong>{{ c.value??'—' }}</strong></div></div>
      <template v-if="canLogs"><h3 style="margin-top:20px">运控日志</h3><div v-if="operations.length" class="table-wrap" style="margin-top:10px"><table><thead><tr><th>版本</th><th>状态变化</th><th>时间</th><th>事件</th></tr></thead><tbody><tr v-for="o in operations" :key="o.eventId"><td>{{ o.version }}</td><td>{{ label(o.previousStatus) }} → {{ label(o.status) }}</td><td>{{ time(o.occurredAt) }}</td><td><button v-if="o.status!=='DEPARTED'&&detail.dataSource==='SIMULATED'" class="button" :disabled="detailLoading||updating||replaying" @click="replay(o.eventId)">重放 #{{ o.eventId }}</button><span v-else>#{{ o.eventId }}</span></td></tr></tbody></table></div><p v-else class="muted" style="margin-top:8px">暂无运控日志。</p></template>
    </template>
  </dialog>
</template>
