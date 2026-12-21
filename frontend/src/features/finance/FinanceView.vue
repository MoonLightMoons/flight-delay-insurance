<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { get, money, label, time, dateOffset, type Account, type Page, type Reconciliation, type Transaction } from '../../api/business'
import PageHeader from '../../components/PageHeader.vue'
import AppIcon from '../../components/AppIcon.vue'
import Feedback from '../../components/Feedback.vue'
import { actor, isBusiness, isAdmin } from '../../api/session'
const passengerOnly=isBusiness.value&&!isAdmin.value
const accountType=ref(passengerOnly?'walletId':'reserveId'), accountId=ref(passengerOnly?actor.value?.walletId||'':'1'), from=ref(dateOffset(-30)), to=ref(dateOffset(1)), businessType=ref('')
const reserves=ref<Account[]>([]),wallet=ref<Account>(),transactions=ref<Transaction[]>([]),reconcile=ref<Reconciliation>(),total=ref(0),page=ref(1),loading=ref(false),error=ref('')
let loadEpoch=0
watch([accountType,accountId],()=>{loadEpoch++;wallet.value=undefined;reconcile.value=undefined;transactions.value=[];total.value=0;loading.value=false;error.value=''},{flush:'sync'})
async function load(next=1){
  if(from.value>=to.value||Date.parse(to.value)-Date.parse(from.value)>366*86400000){error.value='请选择 366 天以内的有效区间';return}
  const epoch=++loadEpoch
  loading.value=true;error.value=''
  const args={[accountType.value]:accountId.value,from:from.value+'T00:00:00Z',to:to.value+'T00:00:00Z'}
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
    <section class="panel"><header class="panel-heading"><div><h2>账户与时间范围</h2><p>按 UTC 结算时间统计，截止日不包含当天。</p></div><AppIcon name="wallet" :size="24"/></header><form class="filters" @submit.prevent="load()"><label v-if="!passengerOnly">账户类型<select v-model="accountType" @change="accountId=accountType==='reserveId'?reserves[0]?.reserveId||'1':'1'"><option value="reserveId">保险准备金</option><option value="walletId">旅客钱包</option></select></label><label>账户编号<input v-model.trim="accountId" required pattern="[1-9][0-9]*" :readonly="passengerOnly"/></label><label>开始日期<input type="date" v-model="from" required/></label><label>截止日期<input type="date" v-model="to" required/></label><label>流水类型<select v-model="businessType"><option value="">全部流水</option><option value="PREMIUM">保费</option><option value="PAYOUT">赔款</option></select></label><div class="button-row"><button class="button primary-button" :disabled="loading"><AppIcon name="search" :size="17"/>{{ passengerOnly?'查询流水':'查询与对账' }}</button></div></form></section>
    <section v-if="isAdmin" class="panel"><header class="panel-heading"><div><h2>资金对账</h2><p>期初 + 收入 − 支出 = 预计期末</p></div><span v-if="reconcile?.difference==='0.00'" class="status-badge tone-green"><i/>{{ reconcile.openingSource==='DERIVED'||reconcile.closingSource==='DERIVED'?'跨快照核对一致':'账目一致' }}</span><span v-else-if="reconcile?.difference!=null" class="status-badge tone-pink">存在差额，请复核</span></header>
    <Feedback :loading="loading" :error="error" :empty="!reconcile"/>
    <div v-if="reconcile" class="detail-grid"><div v-for="(value,key) in {[reconcile.openingSource==='DERIVED'?'期初余额（推算）':'期初余额']:reconcile.opening,收入:reconcile.income,支出:reconcile.expense,预计期末:reconcile.expected,[reconcile.closingSource==='DERIVED'?'期末余额（推算）':'实际期末']:reconcile.closing,差额:reconcile.difference}" :key="key"><small>{{ key }}</small><strong class="mono">{{ money(value) }}</strong></div></div>
    <p v-if="reconcile?.openingSource==='DERIVED'||reconcile?.closingSource==='DERIVED'" class="callout">期初从前一快照向前累加，期末从后一快照倒推。两侧只用区间外流水，差额反映两个快照间的整体偏差。快照时间（UTC）为 {{ reconcile.openingAnchor||'缺失' }} 和 {{ reconcile.closingAnchor||'缺失' }}。</p>
    <p v-if="reconcile?.difference===null" class="callout">缺少可独立核验的余额快照，无法确认差额。</p></section>
    <section class="panel"><header class="panel-heading"><div><h2>资金流水</h2><p>共 {{ total }} 笔</p></div><button class="icon-button" aria-label="刷新流水" @click="load(page)"><AppIcon name="refresh"/></button></header><Feedback :loading="loading" :error="error" :empty="!transactions.length"/><div v-if="transactions.length" class="table-wrap"><table><thead><tr><th>流水编号</th><th>保单</th><th>业务</th><th>方向</th><th>金额</th><th>发生时间 UTC</th></tr></thead><tbody><tr v-for="f in transactions" :key="f.transactionId"><td class="mono">#{{ f.transactionId }}</td><td>#{{ f.policyId }}</td><td>{{ label(f.businessType) }}</td><td><span class="status-badge" :class="f.direction==='IN'?'tone-green':'tone-pink'">{{ label(f.direction) }}</span></td><td class="mono">{{ f.direction==='IN'?'+':'−' }}{{ money(f.amount) }}</td><td>{{ time(f.occurredAt) }}</td></tr></tbody></table></div><div v-if="total" class="table-meta"><span>第 {{ page }} / {{ Math.ceil(total/12) }} 页</span><div class="button-row"><button class="button small-button" :disabled="page===1" @click="load(page-1)">上一页</button><button class="button small-button" :disabled="page*12>=total" @click="load(page+1)">下一页</button></div></div></section>
  </div>
</template>
