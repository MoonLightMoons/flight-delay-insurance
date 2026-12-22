<script setup lang="ts">
import AssistantChat from '../../components/AssistantChat.vue'
import { onMounted, ref } from 'vue'
import { get, write, label, money, time, type Claim, type Appeal, type Page } from '../../api/business'
import PageHeader from '../../components/PageHeader.vue'
import StatusBadge from '../../components/StatusBadge.vue'
import AppIcon from '../../components/AppIcon.vue'
import Feedback from '../../components/Feedback.vue'
import { actor, isBusiness, isAdmin, isPassenger } from '../../api/session'
import type { Operation } from '../../api/business'
const tab=ref('claims'), status=ref(''), policyId=ref(''), claims=ref<Claim[]>([]), appeals=ref<Appeal[]>([])
const page=ref(1),total=ref(0),loading=ref(false),error=ref(''),selected=ref<Claim>(),selectedAppeal=ref<Appeal>(),modal=ref<HTMLDialogElement>()
const reason=ref(''),evidence=ref(''),reviewNote=ref(''),decision=ref('APPROVED'),busy=ref(false),actionError=ref(''),success=ref(''),key=ref('')
const changedOnly=ref(false),eventId=ref(''),events=ref<Operation[]>([]),refund=ref(false),refundEvidence=ref('')
type Reply={answer:string;context?:string;citations:{id:string;title:string;article:string;url?:string;kind?:string;body:string}[]}
const question=ref(''),reply=ref<Reply>(),asking=ref(false),questionError=ref('')
const claimStatuses=['PENDING','APPROVED','PAID','REJECTED'], appealStatuses=['SUBMITTED','REVIEWING','ACCEPTED','REJECTED']
let listEpoch=0,detailEpoch=0
const detailLoading=ref(false),detailReady=ref(false)
async function load(next=1){const epoch=++listEpoch;loading.value=true;error.value='';try{
  const params={status:status.value,page:next,pageSize:12,policyId:tab.value==='claims'?policyId.value:undefined,changedOnly:tab.value==='claims'&&isAdmin.value&&changedOnly.value?'true':undefined}
  if(tab.value==='claims'){const r=await get<Page<Claim>>('/claims',params);if(epoch!==listEpoch)return;claims.value=r.items;total.value=r.total}
  else{const r=await get<Page<Appeal>>('/appeals',params);if(epoch!==listEpoch)return;appeals.value=r.items;total.value=r.total}
  page.value=next
}catch(e){if(epoch===listEpoch){error.value=(e as Error).message;claims.value=[];appeals.value=[];total.value=0}}finally{if(epoch===listEpoch)loading.value=false}}
function changeTab(next:string){tab.value=next;status.value='';policyId.value='';total.value=0;claims.value=[];appeals.value=[];load()}
function invalidateDetail(){detailEpoch++;detailLoading.value=false;detailReady.value=false;asking.value=false}
function closeModal(){if(!busy.value){invalidateDetail();modal.value?.close()}}
function cancelModal(event:Event){if(busy.value)event.preventDefault();else invalidateDetail()}
async function inspect(c:Claim){
  invalidateDetail();const epoch=detailEpoch;detailLoading.value=true
  selectedAppeal.value=undefined;selected.value=c;reason.value='';evidence.value='';reviewNote.value='';actionError.value='';success.value='';key.value='';question.value='';reply.value=undefined;questionError.value='';events.value=[];eventId.value=c.eventId;decision.value='APPROVED';refund.value=false;refundEvidence.value='';modal.value?.showModal()
  try{
    const claim=await get<Claim>('/claims/'+c.claimId);if(epoch!==detailEpoch)return
    selected.value=claim;eventId.value=claim.eventId
    if(isAdmin.value&&claim.flightId){const result=await get<Page<Operation>>('/flights/'+claim.flightId+'/operations');if(epoch!==detailEpoch)return;events.value=result.items;eventId.value=events.value[0]?.eventId||claim.eventId}
    detailReady.value=true
  }catch(e){if(epoch===detailEpoch)actionError.value=(e as Error).message}
  finally{if(epoch===detailEpoch)detailLoading.value=false}
}
async function ask(){if(!selected.value||asking.value||!question.value.trim())return;asking.value=true;questionError.value='';reply.value=undefined;const epoch=detailEpoch;try{const result=await write<Reply>('/policy-questions','POST',{policyId:selected.value.policyId,question:question.value.trim()});if(epoch===detailEpoch)reply.value=result}catch(e){if(epoch===detailEpoch)questionError.value=(e as Error).message}finally{if(epoch===detailEpoch)asking.value=false}}
function inspectAppeal(a:Appeal){invalidateDetail();selected.value=undefined;selectedAppeal.value=a;reviewNote.value=a.reviewNote||'';actionError.value='';success.value='';modal.value?.showModal()}
async function appeal(){if(!selected.value||!detailReady.value||busy.value||!reason.value.trim())return;busy.value=true;actionError.value='';try{
  const body={reason:reason.value.trim(),evidenceRef:evidence.value.trim()||undefined}
  const storageKey='pending-appeal-'+(actor.value?.userId||'demo')+'-'+selected.value.claimId
  let prior:{hash:string;key:string}|undefined
  if(isBusiness.value){try{prior=JSON.parse(sessionStorage.getItem(storageKey)||'null')||undefined}catch{/* 新请求 */}}
  const digest=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(JSON.stringify(body)))
  const hash=Array.from(new Uint8Array(digest),byte=>byte.toString(16).padStart(2,'0')).join('')
  key.value ||= prior?.hash===hash?prior.key:crypto.randomUUID()
  if(isBusiness.value)sessionStorage.setItem(storageKey,JSON.stringify({hash,key:key.value}))
  await write('/claims/'+selected.value.claimId+'/appeals','POST',body,key.value);sessionStorage.removeItem(storageKey);key.value='';success.value='申诉已提交，可在申诉列表查看进度。';reason.value='';evidence.value=''
}catch(e){actionError.value=(e as Error).message}finally{busy.value=false}}
async function reviewClaim(){if(!selected.value||!detailReady.value||busy.value||!reviewNote.value.trim())return;busy.value=true;actionError.value='';try{
  const refundVerified=decision.value==='REJECTED'&&refund.value
  selected.value=await write<Claim>('/claims/'+selected.value.claimId,'PATCH',{eventId:eventId.value,decision:decision.value,reviewNote:reviewNote.value.trim(),refundVerified:refundVerified||undefined,evidenceRef:refundVerified?refundEvidence.value.trim():undefined});success.value='案件核验已提交';load(page.value)
}catch(e){actionError.value=(e as Error).message}finally{busy.value=false}}
async function settle(){if(!selected.value||!detailReady.value||busy.value)return;busy.value=true;actionError.value='';try{selected.value=await write<Claim>('/claims/'+selected.value.claimId+'/settlements','POST',{});success.value='结算处理已完成';load(page.value)}catch(e){actionError.value=(e as Error).message}finally{busy.value=false}}
async function reviewAppeal(next:string){if(!selectedAppeal.value||busy.value)return;busy.value=true;actionError.value='';try{
  const response=await write<Partial<Appeal>>('/appeals/'+selectedAppeal.value.appealId,'PATCH',{status:next,reviewNote:reviewNote.value.trim()||undefined});selectedAppeal.value={...selectedAppeal.value,...response};success.value='申诉状态已更新';load(page.value)
}catch(e){actionError.value=(e as Error).message}finally{busy.value=false}}
onMounted(()=>load())
</script>
<template>
  <PageHeader title="理赔与申诉" description="跟踪自动理赔触发、核验处理、赔付到账与申诉进度。" icon="claim" tone="yellow"/>
  <section class="panel"><div class="tabs"><button class="button" :class="{active:tab==='claims'}" @click="changeTab('claims')">理赔案件</button><button class="button" :class="{active:tab==='appeals'}" @click="changeTab('appeals')">申诉管理</button></div>
    <form class="filters" @submit.prevent="load()"><label>状态<select v-model="status"><option value="">全部状态</option><option v-for="s in tab==='claims'?claimStatuses:appealStatuses" :key="s" :value="s">{{ label(s) }}</option></select></label><label v-if="tab==='claims'">保单号<input v-model.trim="policyId" placeholder="输入保单编号"/></label><label v-if="isAdmin&&tab==='claims'">更正筛选<select v-model="changedOnly"><option :value="false">全部案件</option><option :value="true">有后续运控更正</option></select></label><div class="button-row"><button class="button primary-button"><AppIcon name="search" :size="16"/>查询</button></div></form>
    <header class="panel-heading" style="margin-top:22px"><div><h2>{{ tab==='claims'?'理赔记录':'申诉记录' }}</h2><p>共 {{ total }} 条</p></div><button class="icon-button" aria-label="刷新列表" @click="load(page)"><AppIcon name="refresh"/></button></header>
    <Feedback :loading="loading" :error="error" :empty="!total"/>
    <div v-if="tab==='claims'&&claims.length" class="table-wrap"><table><thead><tr><th>案件编号</th><th>保单</th><th>判责依据</th><th>理赔状态</th><th>核定金额</th><th>操作</th></tr></thead><tbody><tr v-for="c in claims" :key="c.claimId"><td class="mono">#{{ c.claimId }}</td><td class="mono">#{{ c.policyId }}</td><td>{{ label(c.reasonCode) }}</td><td><StatusBadge :value="c.status"/></td><td class="mono">{{ money(c.payoutAmount) }}</td><td><button class="button" @click="inspect(c)">详情 →</button></td></tr></tbody></table></div>
    <div v-if="tab==='appeals'&&appeals.length" class="table-wrap"><table><thead><tr><th>申诉编号</th><th>关联案件</th><th>理由</th><th>状态</th><th>提交时间</th><th>操作</th></tr></thead><tbody><tr v-for="a in appeals" :key="a.appealId"><td class="mono">#{{ a.appealId }}</td><td>#{{ a.claimId }}</td><td>{{ a.reason }}</td><td><StatusBadge :value="a.status"/></td><td>{{ time(a.submittedAt) }}</td><td><button class="button" @click="inspectAppeal(a)">详情 →</button></td></tr></tbody></table></div>
    <div v-if="total" class="table-meta"><span>第 {{ page }} / {{ Math.ceil(total/12) }} 页</span><div class="button-row"><button class="button small-button" :disabled="page<=1" @click="load(page-1)">上一页</button><button class="button small-button" :disabled="page*12>=total" @click="load(page+1)">下一页</button></div></div>
  </section>
  <dialog ref="modal" class="dialog" @cancel="cancelModal"><header class="panel-heading"><h2>{{ selected?'理赔案件 #'+selected.claimId:'申诉 #'+selectedAppeal?.appealId }}</h2><button class="icon-button" aria-label="关闭详情" :disabled="busy" @click="closeModal"><AppIcon name="close"/></button></header>
  <Feedback v-if="detailLoading" :loading="true"/>
  <template v-if="selected"><div class="detail-grid"><div><small>理赔状态</small><StatusBadge :value="selected.status"/></div><div><small>核定金额</small><strong>{{ money(selected.payoutAmount) }}</strong></div><div><small>判责依据</small><strong>{{ label(selected.reasonCode) }}</strong></div></div><p class="callout">保单 #{{ selected.policyId }} · 运控事件 #{{ selected.eventId }}<br/>到账时间：{{ time(selected.paidAt) }}</p>
    <p v-if="selected.newerEvent" class="callout tone-yellow">存在更新版本的运控事件，请根据最新记录核对。</p>
    <form v-if="isPassenger&&selected.status==='REJECTED'" @submit.prevent="appeal" class="form-grid"><label class="full-width">申诉理由<textarea v-model="reason" required maxlength="500" @input="key=''"/></label><label class="full-width">材料引用（选填）<input v-model="evidence" maxlength="256" @input="key=''"/></label><button class="button accent-button full-width" :disabled="busy||!detailReady">提交申诉</button></form>
    <form v-if="isAdmin&&selected.status==='PENDING'" @submit.prevent="reviewClaim" class="form-grid"><label>核验决定<select v-model="decision"><option value="APPROVED">核准</option><option value="REJECTED">拒赔</option></select></label><label>核验事件<select v-model="eventId"><option v-if="!events.length" :value="selected.eventId">#{{ selected.eventId }}</option><option v-for="e in events" :key="e.eventId" :value="e.eventId">#{{ e.eventId }} v{{ e.version }} {{ label(e.status) }}</option></select></label><label v-if="decision==='REJECTED'">确认主动退票<select v-model="refund"><option :value="false">未核实退票</option><option :value="true">已核实退票</option></select></label><label v-if="decision==='REJECTED'&&refund">退票证据<input v-model.trim="refundEvidence" required maxlength="256"/></label><label class="full-width">审核依据<textarea v-model="reviewNote" required maxlength="500"/></label><button class="button primary-button full-width" :disabled="busy||!detailReady">提交核验</button></form>
    <button v-if="isAdmin&&selected.status==='APPROVED'" class="button accent-button" :disabled="busy||!detailReady" @click="settle">重试付款</button>
    <section v-if="isPassenger" style="margin-top:20px"><h3>理赔条款问答</h3>
      <AssistantChat v-if="isBusiness" topic="policy" :key="selected.policyId" :source="{policyId:selected.policyId}"
        :prompts="['我的保单赔付了吗？','取消和延误能叠加吗','到达延误2小时赔吗']"/>
      <template v-else><form class="form-grid" style="margin-top:10px" @submit.prevent="ask"><label class="full-width">关于这份保单的问题<input v-model="question" maxlength="160" placeholder="例如：为什么未达到赔付条件？" required/></label><button class="button accent-button" :disabled="asking||!question.trim()">查阅条款</button></form><Feedback :loading="asking" :error="questionError"/><div v-if="reply" class="callout"><p v-if="reply.context">{{ reply.context }}</p><p>{{ reply.answer }}</p><details v-for="citation in reply.citations" :key="citation.id"><summary>{{ citation.title }} · {{ citation.article }}</summary><p>{{ citation.body }}</p><a v-if="citation.kind==='PUBLIC'&&citation.url" :href="citation.url" target="_blank" rel="noopener">查看原文 ↗</a></details></div></template></section>
  </template>
  <template v-if="selectedAppeal"><div class="detail-grid"><div><small>案件编号</small><strong>{{ selectedAppeal.claimId }}</strong></div><div><small>申诉状态</small><StatusBadge :value="selectedAppeal.status"/></div></div><p class="callout">{{ selectedAppeal.reason }}<br/>证据引用：{{ selectedAppeal.evidenceRef||'无' }}</p>
    <button v-if="isAdmin&&selectedAppeal.status==='SUBMITTED'" class="button accent-button" :disabled="busy" @click="reviewAppeal('REVIEWING')">认领审核</button>
    <form v-if="isAdmin&&selectedAppeal.status==='REVIEWING'" class="form-grid" @submit.prevent="reviewAppeal('ACCEPTED')"><label class="full-width">审核意见<textarea v-model="reviewNote" required maxlength="500"/></label><button type="button" class="button danger-button" :disabled="busy||!reviewNote.trim()" @click="reviewAppeal('REJECTED')">驳回申诉</button><button class="button accent-button" :disabled="busy||!reviewNote.trim()">受理申诉</button></form>
  </template><p v-if="actionError" class="callout tone-pink">{{ actionError }}</p><p v-if="success" class="callout tone-green">{{ success }}</p></dialog>
</template>
