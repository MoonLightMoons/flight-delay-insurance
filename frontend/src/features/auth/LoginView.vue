<script setup lang="ts">
import {ref} from 'vue'
import { request } from '../../api/http'
import { acceptSession, type LoginResult } from '../../api/session'
import { switchDemo } from '../../api/demo'
import AppIcon from '../../components/AppIcon.vue'
const username=ref(''),password=ref(''),busy=ref(false),error=ref('')
async function login(){
  if(busy.value||!username.value.trim()||!password.value)return
  busy.value=true;error.value=''
  try{
    const result=await request<LoginResult>('/auth/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({username:username.value.trim(),password:password.value})})
    acceptSession(result);password.value=''
  }catch(e){error.value=(e as Error).message||'无法连接后端，请检查服务状态。'}finally{busy.value=false}
}
</script>
<template>
  <main class="login-shell">
    <section class="login-poster"><div class="login-brand"><span class="brand-mark"><AppIcon name="plane" :size="29"/></span><div><b>航延保障</b><small>FLIGHT COVER</small></div></div><div><span class="eyebrow">民航运控与自动理赔平台</span><h1>每一程，<br/>都有保障<span>.</span></h1><p>航班查询、保险投保、运控事件与资金清算。</p></div><svg viewBox="0 0 420 180" aria-hidden="true"><defs><pattern id="login-dots" width="12" height="12" patternUnits="userSpaceOnUse"><circle cx="2" cy="2" r="1.5" fill="#000"/></pattern></defs><circle cx="278" cy="84" r="70" fill="#ff1493" stroke="#000" stroke-width="3"/><path d="M15 150Q105 40 218 105T407 27" stroke="#000" stroke-width="3" stroke-dasharray="9 7" fill="none"/><rect x="50" y="30" width="99" height="80" fill="url(#login-dots)"/><g transform="translate(240 45) rotate(-22 43 40)"><path d="M0 36 38 27 56 0h12L57 27l47 3q16 8 0 16l-47-1 11 29H56L38 47 17 50 6 60H0l6-18Z" fill="#fff" stroke="#000" stroke-width="3"/></g><rect x="108" y="105" width="82" height="47" fill="#00bfff" stroke="#000" stroke-width="3"/><path d="m130 124 9 9 19-21" stroke="#000" stroke-width="4" fill="none"/></svg></section>
    <section class="login-panel"><div class="panel"><header class="panel-heading"><div><h2>登录工作台</h2><p>使用项目分配的账号，进入对应业务角色。</p></div><span class="heading-icon tone-blue"><AppIcon name="shield" :size="25"/></span></header>
      <form class="form-grid" @submit.prevent="login"><label class="full-width">账号<input v-model="username" autocomplete="username" required maxlength="64" placeholder="输入登录账号"/></label><label class="full-width">密码<input v-model="password" type="password" autocomplete="current-password" required maxlength="128" placeholder="输入密码"/></label><p v-if="error" class="callout tone-pink full-width" role="alert">{{ error }}</p><button class="button primary-button full-width" :disabled="busy">{{ busy?'正在登录…':'登录' }}<AppIcon name="arrow"/></button></form>
      <button class="button accent-button" style="width:100%;margin-top:16px" @click="switchDemo(true)">本机演示预览</button>
      <p class="muted" style="margin-top:15px">旅客 · 航司运控员 · 保险管理员</p>
    </div></section>
  </main>
</template>
<style scoped>
.login-shell{min-height:100vh;display:grid;grid-template-columns:1.05fr 1fr;padding:clamp(16px,4vw,55px);gap:25px;max-width:1480px;margin:auto;align-items:stretch}.login-poster{display:flex;flex-direction:column;justify-content:space-between;gap:30px;background:var(--yellow);border:3px solid #000;box-shadow:7px 7px 0 #000;padding:clamp(24px,5vw,62px)}.login-brand{display:flex;gap:14px;align-items:center}.login-brand b,.login-brand small{display:block}.login-brand b{font-size:23px;font-weight:900}.login-brand small{font:600 11px var(--mono);letter-spacing:2px}.login-poster h1{font-size:clamp(48px,6vw,88px);line-height:1.12;letter-spacing:-.06em;margin:15px 0}.login-poster h1 span{color:#ff1493;-webkit-text-stroke:1px #000}.login-poster p{font-size:15px;line-height:1.8}.login-poster svg{width:100%;max-width:420px;align-self:center}.login-panel{display:grid;place-items:center;padding:20px}.login-panel .panel{width:100%;max-width:440px;padding:32px}.login-panel h2{font-size:27px}.login-panel .form-grid{margin-top:24px}.login-panel input{height:48px}.login-panel .button{min-height:46px}
@media(max-width:760px){.login-shell{grid-template-columns:1fr;padding:16px;gap:16px}.login-poster{gap:20px;padding:23px}.login-poster h1{font-size:46px}.login-poster svg{display:none}.login-panel{padding:4px}.login-panel .panel{max-width:none;padding:23px}}
</style>
