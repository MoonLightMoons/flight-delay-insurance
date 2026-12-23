<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { get, write, money, label, time, dateOffset, type Account, type Page, type Reconciliation, type Transaction } from '../../api/business'
import PageHeader from '../../components/PageHeader.vue'
import AppIcon from '../../components/AppIcon.vue'
import Feedback from '../../components/Feedback.vue'
import { actor, isBusiness, isAdmin } from '../../api/session'
const passengerOnly=isBusiness.value&&!isAdmin.value
const accountType=ref(passengerOnly?'walletId':'reserveId'), accountId=ref(passengerOnly?actor.value?.walletId||'':'1'), from=ref(dateOffset(-30)), to=ref(dateOffset(1)), businessType=ref('')
const reserves=ref<Account[]>([]),wallet=ref<Account>(),transactions=ref<Transaction[]>([]),reconcile=ref<Reconciliation>(),total=ref(0),page=ref(1),loading=ref(false),error=ref('')
type Snapshot = { asOf:string; balanceAmount:string }
const history=ref<Page<Snapshot>>(), expanded=ref(false), saving=ref(false)
const exactFrom=ref(''), snapshotError=ref(''), savedAt=ref('')
const stamp=(v?:string)=>v?v.replace('T',' ').replace(/(\.\d{3})000Z$/,'$1Z').replace('Z',' UTC'):'—'
let historyEpoch=0
async function snapshots(n=1){
  const epoch=++historyEpoch
  snapshotError.value=''
  try{
    const data=await get<Page<Snapshot>>('/finance/checkpoints',{[accountType.value]:accountId.value,page:n,pageSize:5})
    if(epoch===historyEpoch) history.value=data
  }catch(e){if(epoch===historyEpoch) snapshotError.value=(e as Error).message}
}
async function capture(){
  if(saving.value)return
  const type=accountType.value,id=accountId.value
  saving.value=true
  savedAt.value='';snapshotError.value=''
  try{
    const saved=await write<{asOf:string}>('/finance/checkpoints','POST',{[type]:id})
    if(type!==accountType.value||id!==accountId.value)return
    savedAt.value=saved.asOf
    await load()
  }catch(e){if(type===accountType.value&&id===accountId.value)snapshotError.value=(e as Error).message}
  finally{saving.value=false}
}
function startAt(at:string){
  exactFrom.value=at
  from.value=at.slice(0,10)
  to.value=dateOffset(1)
  if (Date.parse(to.value)-Date.parse(at)>366*86400000)
    to.value=new Date(Date.parse(at)+366*86400000).toISOString().slice(0,10)
  businessType.value=''
  expanded.value=false
  load()
}
let loadEpoch=0
watch([accountType,accountId],()=>{
  historyEpoch++;history.value=undefined;exactFrom.value='';savedAt.value='';snapshotError.value='';expanded.value=false
},{flush:'sync'})
watch([accountType,accountId],()=>{loadEpoch++;wallet.value=undefined;reconcile.value=undefined;transactions.value=[];total.value=0;loading.value=false;error.value=''},{flush:'sync'})
async function load(next=1){
  if(from.value>=to.value||Date.parse(to.value)-Date.parse(from.value)>366*86400000){error.value='请选择 366 天以内的有效区间';return}
  const epoch=++loadEpoch
  loading.value=true;error.value=''
  if(isBusiness.value&&isAdmin.value)void snapshots()
  const args={[accountType.value]:accountId.value,from:exactFrom.value||from.value+'T00:00:00Z',to:to.value+'T00:00:00Z'}
  const results=await Promise.allSettled([isAdmin.value?get<Page<Account>>('/reserves',{currency:'CNY',pageSize:100}):Promise.resolve(undefined),accountType.value==='walletId'?get<Account>('/wallets/'+accountId.value):Promise.resolve(undefined),
    get<Page<Transaction>>('/fund-transactions',{...args,businessType:businessType.value,page:next,pageSize:12}),isAdmin.value?get<Reconciliation>('/finance/reconciliation',args):Promise.resolve(undefined)])
  if(epoch!==loadEpoch)return
  reserves.value=results[0].status==='fulfilled'&&results[0].value?results[0].value.items:[]
  wallet.value=results[1].status==='fulfilled'?results[1].value:undefined
  if(results[2].status==='fulfilled'){transactions.value=results[2].value.items;total.value=results[2].value.total;page.value=next}else{transactions.value=[];total.value=0}
  reconcile.value=results[3].status==='fulfilled'?results[3].value:undefined
  const failed=results.find(r=>r.status==='rejected');if(failed?.status==='rejected')error.value=(failed.reason as Error).message
  loading.value=false
}
onMounted(()=>load())
</script>
<template>
  <PageHeader title="资金清算" description="核对准备金、旅客钱包以及保费和赔付款流水。" icon="wallet" tone="green"/>
  <div class="stack">
    <div class="small-grid"><article class="data-metric tone-green"><small>当前账户余额</small><strong>{{ money(accountType==='reserveId'?reserves.find(r=>r.reserveId===accountId)?.balanceAmount:wallet?.balanceAmount) }}</strong><small>币种 CNY · 实时账户</small></article><article v-if="isAdmin" class="data-metric tone-blue"><small>本期收入</small><strong>{{ money(reconcile?.income) }}</strong><small>账户资金流入</small></article><article v-if="isAdmin" class="data-metric tone-pink"><small>本期支出</small><strong>{{ money(reconcile?.expense) }}</strong><small>账户资金流出</small></article><article v-if="passengerOnly" class="data-metric tone-blue"><small>钱包账户</small><strong>{{ accountId }}</strong><small>本人账户</small></article><article v-if="passengerOnly" class="data-metric tone-pink"><small>本期流水</small><strong>{{ total }}</strong><small>按选择条件统计</small></article></div>
    <section class="panel"><header class="panel-heading"><div><h2>账户与时间范围</h2><p>按 UTC 结算时间统计，截止日不包含当天。</p></div><AppIcon name="wallet" :size="24"/></header><form class="filters" @submit.prevent="load()"><label v-if="!passengerOnly">账户类型<select v-model="accountType" @change="accountId=accountType==='reserveId'?reserves[0]?.reserveId||'1':'1'"><option value="reserveId">保险准备金</option><option value="walletId">旅客钱包</option></select></label><label>账户编号<input v-model.trim="accountId" required pattern="[1-9][0-9]*" :readonly="passengerOnly"/></label><label>开始日期<input type="date" v-model="from" @input="exactFrom=''" required/></label><label>截止日期<input type="date" v-model="to" required/></label><label>流水类型<select v-model="businessType"><option value="">全部流水</option><option value="PREMIUM">保费</option><option value="PAYOUT">赔款</option></select></label><div class="button-row"><button class="button primary-button" :disabled="loading"><AppIcon name="search" :size="17"/>{{ passengerOnly?'查询流水':'立即对账' }}</button></div></form></section>
    <section v-if="isAdmin && isBusiness" class="panel">
      <header class="panel-heading">
        <div><h2>余额快照</h2><p>记录当前真实余额，无法补记过去的余额。每天 UTC 零点自动检查。</p></div>
        <div class="button-row">
          <button class="button" @click="expanded=!expanded; if(expanded) snapshots()">{{ expanded?'收起历史':'查看历史快照' }}</button>
          <button class="button primary-button" :disabled="saving||loading||!accountId" @click="capture">{{ saving?'正在保存…':'生成快照' }}</button>
        </div>
      </header>
      <p v-if="snapshotError" class="callout" role="alert">{{ snapshotError }}</p>
      <p v-if="savedAt" role="status">已记录余额 · {{ stamp(savedAt) }}</p>
      <p v-if="history && !history.total">此账户暂无快照。请先生成一份，供后续对账使用。</p>
      <div v-if="history?.page===1 && history.items[0]" class="table-meta">
        <span>最近快照 · {{ stamp(history.items[0].asOf) }} · {{ money(history.items[0].balanceAmount) }}</span>
        <button class="button small-button" @click="startAt(history.items[0].asOf)">从最近快照对账</button>
      </div>
      <template v-if="expanded && history?.total">
        <div class="table-wrap"><table>
          <thead><tr><th>采集时间</th><th>账户余额</th><th>操作</th></tr></thead>
          <tbody><tr v-for="row in history.items" :key="row.asOf">
            <td>{{ stamp(row.asOf) }}</td><td class="mono">{{ money(row.balanceAmount) }}</td>
            <td><button class="button small-button" @click="startAt(row.asOf)">从此时对账</button></td>
          </tr></tbody>
        </table></div>
        <div class="table-meta"><span>共 {{ history.total }} 份 · 每次最多核对 366 天</span>
          <div class="button-row">
            <button class="button small-button" :disabled="history.page===1" @click="snapshots(history.page-1)">上一页</button>
            <button class="button small-button" :disabled="history.page*history.pageSize>=history.total" @click="snapshots(history.page+1)">下一页</button>
          </div>
        </div>
      </template>
    </section>
    <section v-if="isAdmin" class="panel"><header class="panel-heading"><div><h2>资金对账</h2><p>期初 + 收入 − 支出 = 预计期末</p></div><span v-if="reconcile?.difference==='0.00'" class="status-badge tone-green"><i/>{{ reconcile.openingSource==='DERIVED'||reconcile.closingSource==='DERIVED'?'跨快照核对一致':'账目一致' }}</span><span v-else-if="reconcile?.difference!=null" class="status-badge tone-pink">存在差额，请复核</span></header>
    <Feedback :loading="loading" :error="error" :empty="!reconcile"/>
    <div v-if="reconcile" class="detail-grid"><div v-for="(value,key) in {[reconcile.openingSource==='DERIVED'?'期初余额（推算）':'期初余额']:reconcile.opening,收入:reconcile.income,支出:reconcile.expense,预计期末:reconcile.expected,[reconcile.closingSource==='DERIVED'?'期末余额（推算）':reconcile.closingSource==='LIVE'?'实时余额':'实际期末']:reconcile.closing,差额:reconcile.difference}" :key="key"><small>{{ key }}</small><strong class="mono">{{ money(value) }}</strong></div></div>
    <template v-if="reconcile">
      <p v-if="exactFrom">本次从 {{ stamp(exactFrom) }} 开始。<button class="button small-button" @click="exactFrom='';load()">改从当天零点开始</button></p>
      <p v-if="reconcile.openingAnchor">期初依据 · {{ stamp(reconcile.openingAnchor) }} 的余额快照</p>
      <p v-if="reconcile.closingAnchor">期末依据 · {{ stamp(reconcile.closingAnchor) }} {{ reconcile.closingSource==='LIVE'?'实时余额，统计截至查询时刻':'的余额快照' }}</p>
      <p v-if="reconcile.openingSource==='DERIVED'||reconcile.closingSource==='DERIVED'" class="callout">使用区间外流水推算边界余额，差额反映两次余额记录之间的整体偏差。</p>
      <p v-if="reconcile.difference===null" class="callout">
        <span v-if="reconcile.opening==null">开始时间及之前没有快照，无法确定期初余额。可选择已有快照作为起点。</span>
        <span v-if="reconcile.closing==null">截止时间及之后没有快照，无法核实期末余额。可生成当前快照后重查。</span>
      </p>
      <p v-else-if="Number(reconcile.difference)!==0" class="callout">实际余额比预计{{ Number(reconcile.difference)>0?'多':'少' }} {{ money(String(Math.abs(Number(reconcile.difference)))) }}，请查看下方资金流水，复核保费与赔款。</p>
      <p v-if="businessType">流水类型仅筛选下方明细，对账包含全部收支。</p>
    </template></section>
    <section class="panel"><header class="panel-heading"><div><h2>资金流水</h2><p>共 {{ total }} 笔</p></div><button class="icon-button" aria-label="刷新流水" @click="load(page)"><AppIcon name="refresh"/></button></header><Feedback :loading="loading" :error="error" :empty="!transactions.length"/><div v-if="transactions.length" class="table-wrap"><table><thead><tr><th>流水编号</th><th>保单</th><th>业务</th><th>方向</th><th>金额</th><th>发生时间 UTC</th></tr></thead><tbody><tr v-for="f in transactions" :key="f.transactionId"><td class="mono">#{{ f.transactionId }}</td><td>#{{ f.policyId }}</td><td>{{ label(f.businessType) }}</td><td><span class="status-badge" :class="f.direction==='IN'?'tone-green':'tone-pink'">{{ label(f.direction) }}</span></td><td class="mono">{{ f.direction==='IN'?'+':'−' }}{{ money(f.amount) }}</td><td>{{ time(f.occurredAt) }}</td></tr></tbody></table></div><div v-if="total" class="table-meta"><span>第 {{ page }} / {{ Math.ceil(total/12) }} 页</span><div class="button-row"><button class="button small-button" :disabled="page===1" @click="load(page-1)">上一页</button><button class="button small-button" :disabled="page*12>=total" @click="load(page+1)">下一页</button></div></div></section>
  </div>
</template>
