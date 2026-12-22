<script setup lang="ts">
import { ref, nextTick, onBeforeUnmount } from 'vue'
import { converse, type ChatReply } from '../api/chat'
import MarkdownIt from 'markdown-it'
import AppIcon from './AppIcon.vue'
import { ApiError } from '../api/http'

const props=defineProps<{topic:'analytics'|'policy'; source?:object; prompts:string[]}>()
const emit=defineEmits<{result:[reply:ChatReply|undefined]; unavailable:[question:string]}>()
type Turn={question:string; steps:string[]; draft:string; reply?:ChatReply; error?:string}
const turns=ref<Turn[]>([]), input=ref(''), busy=ref(false), phase=ref(''), box=ref<HTMLElement>()
let previous:string|undefined, controller:AbortController|undefined
const names:Record<string,string>={
  search_knowledge:'检索审核条款',current_context:'当前业务上下文',route_risk:'航线历史风险',build_chart:'根据查询结果绘图',claim_record:'本人理赔记录',policy_record:'本人保单记录',calculate_payout:'赔付试算',policy_answer:'条款核验',execute_sql:'只读统计查询',settlement_aggregate:'资金汇总查询',
  get_on_time_rates:'准点率',get_settlement_ratios:'结算赔付比',get_route_delay_rates:'航线延误率',
  get_delay_causes:'延误归因',get_severe_weather_routes:'天气影响'
}
// 仅渲染文本格式，外链由审核资料区单独提供。
const markdown = new MarkdownIt({html:false,linkify:false,breaks:true})
  .disable(['image','link','autolink'])
markdown.renderer.rules.table_open=()=>'<div class="table-wrap"><table>'
markdown.renderer.rules.table_close=()=>'</table></div>'
function bottom(){nextTick(()=>{if(box.value)box.value.scrollTop=box.value.scrollHeight})}
function reset(){
  controller?.abort(); controller=undefined; previous=undefined; busy.value=false
  turns.value=[];input.value=''; emit('result',undefined)
}
onBeforeUnmount(()=>{controller?.abort();controller=undefined})
async function ask(question=input.value.trim()){
  if(!question||busy.value)return
  const request=new AbortController()
  controller=request;busy.value=true;phase.value='正在连接';input.value=''
  emit('result',undefined)
  turns.value.push({question,steps:[],draft:''})
  const turn=turns.value[turns.value.length-1]!
  bottom()
  try{
    const data=await converse({...props.source,topic:props.topic,question,previous}, request.signal, event=>{
      if(event.phase)phase.value=event.phase
      if(event.delta)turn.draft+=event.delta
      if(event.tool){
        turn.draft=''
        const args=event.parameters
        const range=args?.dateFrom&&args.dateTo?' · '+args.dateFrom+' 至 '+args.dateTo+'（不含）':''
        const metric=args?.aggregate?' · '+args.aggregate+'('+args.metric+')':''
        const count=event.rowCount!=null?event.rowCount+' 行'+(event.truncated?'（已截断）':''):event.citations+' 条依据'
        turn.steps.push((names[event.tool]||event.tool)+range+metric+' · '+(event.errorType?'调用失败':count+' · '+event.ms+' ms'))
      }
      bottom()
    })
    if(controller!==request)return
    previous=data.previous;turn.reply=data.reply;emit('result',data.reply)
  }catch(error){
    if(controller!==request)return
    turn.error=request.signal.aborted?'已停止接收':(error as Error).message
    if(props.topic==='analytics' && error instanceof ApiError && [502,503,504].includes(error.status))emit('unavailable',question)
  }finally{if(controller===request){busy.value=false;bottom()}}
}
</script>

<template>
  <div class="assistant">
    <div class="button-row chat-actions muted">
      <span>{{ turns.length?'可继续追问 · 最近 6 轮':'试试这样问' }}</span>
      <button v-if="turns.length" type="button" class="button small-button" @click="reset">新对话</button>
    </div>
    <div v-if="!turns.length" class="button-row suggestions">
      <button type="button" class="button small-button" v-for="q in prompts" :key="q" @click="ask(q)">{{q}}</button>
    </div>
    <div ref="box" class="thread" role="log">
      <article v-for="(turn,i) in turns" :key="i">
        <p class="question tone-purple">{{turn.question}}</p>
        <details v-if="turn.steps.length" :open="!turn.reply">
          <summary>执行记录 · {{turn.steps.length}}</summary>
          <div v-for="(step,j) in turn.steps" :key="j">{{step}}</div>
        </details>
        <p v-if="turn.error" class="callout tone-pink">{{turn.error}}</p>
        <template v-else-if="turn.reply">
          <div class="prose" v-html="markdown.render(turn.reply.answer || turn.reply.message || '本次没有返回正文')"></div>
          <aside v-if="turn.reply.claimRecord" class="callout tone-green proof"><strong>本人理赔记录</strong>{{turn.reply.claimRecord}}</aside>
          <aside v-if="turn.reply.trials?.length" class="callout tone-green proof">
            <strong>规则试算 · {{turn.reply.trials.length}} 项</strong>
            <div v-for="(trial,index) in turn.reply.trials" :key="index">
              到达延误 {{trial.arrivalDelayMinutes}} 分钟 · {{trial.direction==='PAY'?'预计赔付 '+trial.payoutAmount+' 元':'未达到赔付门槛'}}
            </div>
          </aside>
          <details v-if="turn.reply.citations?.length" class="sources">
            <summary>相关资料 · {{turn.reply.citations.length}} 条</summary>
            <details v-for="c in turn.reply.citations" :key="c.id">
              <summary>{{c.title}} · {{c.article}}</summary>{{c.body}}
              <a v-if="c.kind==='PUBLIC'&&c.url?.startsWith('https://')" :href="c.url" target="_blank" rel="noopener noreferrer">原文 ↗</a>
            </details>
          </details>
        </template>
        <div v-else-if="turn.draft" class="prose" v-html="markdown.render(turn.draft)"></div>
        <p v-else>{{phase}}…</p>
      </article>
    </div>
    <small class="muted" v-if="turns.length && topic==='policy'">AI 回答仅供参考，保障与赔付以保单及实际理赔记录为准。</small>
    <form class="composer" @submit.prevent="ask()">
      <textarea v-model="input" :aria-label="topic==='analytics'?'输入统计问题':'条款问题'" rows="2"
        :maxlength="topic==='analytics'?500:160" :disabled="busy" :placeholder="turns.length?'继续追问…':'输入问题，按 Enter 发送'"
        @keydown.enter.exact="e=>{if(!e.isComposing){e.preventDefault();ask()}}"/>
      <button type="button" class="button danger-button" v-if="busy" @click="controller?.abort()">停止</button>
      <button v-else class="button primary-button" :disabled="!input.trim()"><AppIcon v-if="topic==='analytics'" name="spark" :size="18"/>{{topic==='analytics'?'提交分析':'提问'}}</button>
    </form>
  </div>
</template>

<style scoped>
.assistant{min-width:0;margin-top:14px;font-size:14px;line-height:1.65;container-type:inline-size}
.chat-actions{justify-content:space-between;margin-bottom:10px}
.suggestions .button{white-space:normal;text-align:left;max-width:100%}
.composer{display:flex;align-items:flex-end;gap:12px;margin-top:16px}
.composer textarea{flex:1;line-height:1.6}
.composer .button{flex:none}
.thread{max-height:clamp(340px,52vh,620px);overflow:auto;overflow-wrap:anywhere}
article{padding:5px 6px 6px}
article+article{border-top:1px dashed var(--ink);padding-top:16px}
.question{border:2px solid var(--ink);box-shadow:2px 2px 0 var(--ink);padding:8px 12px;width:fit-content;max-width:90%;margin:0 0 12px auto;white-space:pre-wrap}
details{font-size:13px}
summary{cursor:pointer;font-weight:700}
.sources{border-top:1px dashed var(--ink);padding-top:8px;margin:12px 0 6px}
.sources details{padding:4px 0 4px 12px}
.sources a{text-decoration:underline;margin-left:6px}
.proof strong{display:block}
.prose{line-height:1.75;margin:8px 0 12px}
.prose :deep(p),.prose :deep(ul),.prose :deep(ol){margin:.45em 0}
.prose :deep(ul),.prose :deep(ol){padding-left:1.5em}
.prose :deep(:is(h1,h2,h3,h4,h5,h6)){font-size:1.05em;margin:.8em 0 .3em}
.prose :deep(.table-wrap){margin:12px 0}
.prose :deep(pre){overflow:auto;border:2px solid var(--ink);padding:10px;background:var(--paper)}
.prose :deep(code){font-family:var(--mono)}
@container (max-width:420px){
  .composer{flex-direction:column;align-items:stretch}
  .composer textarea{flex:auto}
}
</style>
