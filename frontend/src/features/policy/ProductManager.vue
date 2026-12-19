<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { request } from '../../api/http'
import { demoMode } from '../../api/demo'
import { isBusiness } from '../../api/session'
import { get, type Page, type Account } from '../../api/business'
import StatusBadge from '../../components/StatusBadge.vue'
import AppIcon from '../../components/AppIcon.vue'
type Product={productId:string;productCode:string;productName:string;termsVersion:string;status?:string;premiumAmount:string;delayThresholdMinutes:number;payoutAmount:string}
const props=defineProps<{ offers:Product[] }>(),emit=defineEmits<{changed:[]}>()
const seen=ref<Product[]>([]),adminKey=ref(''),busy=ref(false),error=ref(''),notice=ref('')
const modal=ref<HTMLDialogElement>()
const reserves=ref<Account[]>([])
const draft=reactive({productCode:'',productName:'',termsVersion:'1.0',reserveId:'1',premiumAmount:'20.00',payoutAmount:'200.00',cancellationAmount:'200.00',cutoffMinutes:120,delayThresholdMinutes:120,coverageHours:48,exclusionText:'改降及缺少到达数据转人工核验。'})
const products=computed(()=>{const all=new Map(props.offers.map(p=>[p.productId,{...p,status:p.status||'ACTIVE'}]));seen.value.forEach(p=>all.set(p.productId,{...p,status:p.status||'DRAFT'}));return [...all.values()]})
function remember(p:Product){seen.value=seen.value.filter(x=>x.productId!==p.productId).concat(p)}
function headers(){return {'Content-Type':'application/json',...(!isBusiness.value&&adminKey.value?{'X-Demo-Admin':adminKey.value}:{})}}
async function create(){busy.value=true;error.value='';try{const p=await request<Product>('/insurance-products',{method:'POST',headers:headers(),body:JSON.stringify(draft)});remember(p);notice.value='产品草稿已创建';modal.value?.close();emit('changed')}catch(e){error.value=(e as Error).message}finally{busy.value=false}}
async function toggle(p:Product){busy.value=true;error.value='';const status=p.status==='ACTIVE'?'INACTIVE':'ACTIVE';try{const result=await request<Product>('/insurance-products/'+p.productId,{method:'PATCH',headers:headers(),body:JSON.stringify({status})});remember({...p,...result,status});notice.value='产品销售状态已更新';emit('changed')}catch(e){error.value=(e as Error).message}finally{busy.value=false}}
onMounted(async()=>{if(demoMode){try{seen.value=(await request<{items:Product[]}>('/insurance-products?includeInactive=true&pageSize=100')).items}catch{/* 保留当前可售产品 */}}if(isBusiness.value){try{reserves.value=(await get<Page<Account>>('/reserves',{currency:'CNY',pageSize:100})).items;draft.reserveId=reserves.value[0]?.reserveId||''}catch(e){error.value=(e as Error).message}}})
</script>
<template>
  <section class="panel"><header class="panel-heading"><div><h2>产品配置</h2><p>管理条款版本、赔付阈值与销售状态。</p></div><button class="button accent-button" @click="error='';modal?.showModal()"><AppIcon name="spark" :size="16"/>新建产品</button></header>
    <label v-if="!demoMode&&!isBusiness" class="field">隔离演示管理员口令<input type="password" v-model="adminKey" autocomplete="off" placeholder="仅当前会话使用"/></label>
    <p v-if="notice" class="callout tone-green">{{ notice }}</p><p v-if="error" class="callout tone-pink">{{ error }}</p>
    <div v-if="products.length" class="table-wrap" style="margin-top:15px"><table><thead><tr><th>产品 / 版本</th><th>保费</th><th>赔付阈值</th><th>延误赔款</th><th>状态</th><th>操作</th></tr></thead><tbody><tr v-for="p in products" :key="p.productId"><td>{{ p.productName }} · {{ p.termsVersion }}</td><td>¥{{ p.premiumAmount }}</td><td>{{ p.delayThresholdMinutes }} 分钟</td><td>¥{{ p.payoutAmount }}</td><td><StatusBadge :value="p.status"/></td><td><span v-if="p.status==='INACTIVE'" class="muted">请创建新版本</span><button v-else class="button" :disabled="busy" @click="toggle(p)">{{ p.status==='ACTIVE'?'下架':'上架' }}</button></td></tr></tbody></table></div><p v-else class="callout">当前没有产品记录。</p>
  </section>
  <dialog ref="modal" class="dialog"><header class="panel-heading"><h2>创建产品草稿</h2><button class="icon-button" aria-label="关闭" @click="modal?.close()"><AppIcon name="close"/></button></header>
    <form class="form-grid" style="display:grid" @submit.prevent="create">
      <label class="field">产品名称<input v-model.trim="draft.productName" required maxlength="40"/></label><label class="field">产品编码<input v-model.trim="draft.productCode" required pattern="[A-Z0-9_]{1,20}"/></label><label class="field">条款版本<input v-model="draft.termsVersion" required pattern="[0-9]+\.[0-9]+"/></label><label class="field">准备金 ID<input v-model="draft.reserveId" required pattern="[1-9][0-9]*"/></label>
      <label class="field" v-for="k in [{key:'premiumAmount',name:'保费（元）'},{key:'payoutAmount',name:'延误赔款（元）'},{key:'cancellationAmount',name:'取消赔款（元）'}] as const" :key="k.key">{{ k.name }}<input v-model="draft[k.key]" required pattern="[0-9]+\.[0-9]{2}"/></label>
      <label class="field">延误阈值（分钟）<input type="number" min="1" max="1440" v-model.number="draft.delayThresholdMinutes" required/></label><label class="field">投保截止（分钟）<input type="number" min="1" max="10080" v-model.number="draft.cutoffMinutes" required/></label><label class="field">保障时长（小时）<input type="number" min="1" max="336" v-model.number="draft.coverageHours" required/></label><label class="field full-width">免责说明<textarea v-model="draft.exclusionText" required maxlength="300"/></label><p v-if="error" class="callout tone-pink full-width">{{ error }}</p><button class="button primary-button full-width" :disabled="busy">保存草稿</button>
    </form>
  </dialog>
</template>
