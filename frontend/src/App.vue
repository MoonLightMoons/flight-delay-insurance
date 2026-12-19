<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getHealth } from './api/system'
import { demoMode, switchDemo } from './api/demo'
import { moduleLinks } from './features/modules'
import AppIcon from './components/AppIcon.vue'
import LoginView from './features/auth/LoginView.vue'
import { request, ApiError } from './api/http'
import { actor, authMode, clearSession, isBusiness, roleNames, token, saveLegacyPreview, type Actor } from './api/session'
const route = useRoute(), router = useRouter()
const connection = ref<'checking'|'online'|'offline'>('checking'), menu = ref(false)
const roles = [
  { name:'综合工作台', paths:moduleLinks.map(m=>m.path) },
  { name:'旅客', paths:['/flights','/policies','/claims','/finance'] },
  { name:'航司运控员', paths:['/flights','/analytics'] },
  { name:'保险运营', paths:['/policies','/claims'] },
  { name:'理赔审核员', paths:['/claims','/flights'] },
  { name:'资金清算员', paths:['/finance','/claims'] },
  { name:'精算分析师', paths:['/analytics','/flights'] }
]
const role = ref(roles[0].name)
const roleMenu = ref<HTMLDetailsElement>()
const localTest=import.meta.env.VITE_LOCAL_TEST==='true'
const current = computed(()=>moduleLinks.find(m=>m.path===route.path))
const allowed = computed<readonly string[]>(()=>{
  if(isBusiness.value){
    switch(actor.value?.role){
      case 'PASSENGER':return ['/flights','/policies','/claims','/finance']
      case 'OPERATIONS':return ['/flights']
      case 'INSURER':return moduleLinks.map(m=>m.path)
      default:return []
    }
  }
  if(authMode.value==='legacy')return ['/policies']
  return roles.find(r=>r.name===role.value)?.paths||[]
})
const visibleModules = computed(()=>moduleLinks.filter(m=>allowed.value.includes(m.path)))
function changeRole(name:string){role.value=name;if(roleMenu.value)roleMenu.value.open=false;if(route.path!=='/'&&!visibleModules.value.some(m=>m.path===route.path))router.push('/')}
async function checkConnection(){
  connection.value='checking'
  try{connection.value=(await getHealth()).status==='UP'?'online':'offline'}catch{connection.value='offline'}
}
async function initialize(){
  checkConnection()
  if(demoMode)return
  try{
    actor.value=await request<Actor>('/auth/me')
    authMode.value='business'
  }catch(e){
    if(e instanceof ApiError&&e.status===401){authMode.value='business';return}
    clearSession()
    try{
      saveLegacyPreview(await request('/policy-demo'))
      authMode.value='legacy'
    }catch{authMode.value='business'}
  }
}
async function logout(){
  try{if(token.value)await request('/auth/logout',{method:'POST'})}catch{/* 后端不可达时仍清除本地会话。 */}finally{clearSession();router.push('/')}
}
watch([allowed,()=>route.path],()=>{if(authMode.value!=='checking'&&(!isBusiness.value||actor.value)&&route.path!=='/'&&!allowed.value.includes(route.path))router.replace('/')})
onMounted(initialize)
</script>
<template>
  <div v-if="authMode==='checking'" class="app-loading"><AppIcon name="refresh" class="spinning"/> 正在检查会话…</div>
  <LoginView v-else-if="isBusiness&&!actor"/>
  <template v-else>
  <a class="skip-link" href="#main">跳转至主要内容</a>
  <div class="app-shell">
    <aside class="sidebar" :class="{ expanded:menu }">
      <RouterLink to="/" class="brand" @click="menu=false">
        <span class="brand-mark"><AppIcon name="plane" :size="26"/></span><span><strong>航延保障</strong><small>FLIGHT COVER</small></span>
      </RouterLink>
      <div class="nav-section">业务工作台</div>
      <nav class="nav" aria-label="业务导航">
        <RouterLink to="/" exact-active-class="selected" @click="menu=false"><AppIcon name="grid"/>总览<AppIcon class="nav-arrow" name="chevron" :size="16"/></RouterLink>
        <RouterLink v-for="module in visibleModules" :key="module.path" :to="module.path" @click="menu=false"><AppIcon :name="module.icon"/>{{ module.title }}<AppIcon class="nav-arrow" name="chevron" :size="16"/></RouterLink>
      </nav>
      <div class="sidebar-bottom"><div class="dataset-card"><div class="dataset-icon"><AppIcon name="database" :size="18"/></div><strong>真实航班数据</strong><span class="mono dataset-count">14,080,679</span><small>2024–2025 · BTS 已验收入库</small></div><div class="side-footer"><span class="status-dot"></span> 民航运控 / 航延险课程项目</div></div>
    </aside>
    <main id="main" class="workspace">
      <header class="workspace-header">
        <div class="breadcrumbs"><button class="icon-button mobile-menu" aria-label="展开业务导航" :aria-expanded="menu" @click="menu=!menu"><AppIcon name="menu"/></button><span>航延保障</span><AppIcon name="chevron" :size="14"/><strong>{{ current?.title || '总览' }}</strong></div>
        <div class="header-actions">
          <button class="connection" :class="connection" @click="checkConnection" :disabled="connection==='checking'"><span class="status-dot"></span>{{ demoMode?'本机演示':connection==='online'?'后端在线':connection==='checking'?'连接中':'后端未连接' }}</button>
          <button class="button small-button" @click="switchDemo(!demoMode)" :title="demoMode?'切换到实际接口':'进入模拟数据演示'">{{ demoMode?'实际接口':'演示预览' }}<AppIcon name="refresh" :size="15"/></button>
          <details v-if="demoMode" ref="roleMenu" class="role-control"><summary aria-label="选择工作视角"><AppIcon name="user" :size="17"/>{{ role }}<AppIcon name="chevron" :size="14"/></summary><div class="role-options"><button v-for="r in roles" :key="r.name" type="button" :aria-pressed="r.name===role" @click="changeRole(r.name)">{{ r.name }}</button></div></details>
          <span v-else-if="actor" class="role-control" style="padding:8px 10px;display:flex"><AppIcon name="user" :size="17"/>{{ roleNames[actor.role] }}</span><button v-if="actor" type="button" class="button small-button" @click="logout">退出登录</button>
        </div>
      </header>
      <div v-if="demoMode" class="demo-banner"><AppIcon name="info" :size="16"/><span>本机演示模式 · 当前业务数据为模拟样本，操作在本次页面会话内生效。切换至实际接口可进行真实联调。</span></div>
      <div v-else-if="localTest" class="demo-banner"><AppIcon name="database" :size="16"/><span>本机隔离联调 · 正在使用真实 Java 后端与独立测试数据库，业务数据为人工测试样本。</span></div>
      <section class="workspace-content"><RouterView v-if="route.path==='/'||allowed.includes(route.path)"/></section>
      <footer class="workspace-footer"><strong>航延保障 / FLIGHT COVER</strong><span>航班动态运控 · 参数化航延险 · 数据分析</span></footer>
    </main>
  </div>
  </template>
</template>
