<script setup lang="ts">
import { ref, nextTick, onBeforeUnmount } from 'vue'
import { converse, type ChatReply } from '../api/chat'
import MarkdownIt from 'markdown-it'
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
    <div class="actions">
      <span>{{ turns.length?'可继续追问 · 最近 6 轮':'试试这样问' }}</span>
      <button v-if="turns.length" type="button" @click="reset">新对话</button>
    </div>
    <div v-if="!turns.length" class="suggestions">
      <button type="button" v-for="q in prompts" :key="q" @click="ask(q)">{{q}}</button>
    </div>
    <div ref="box" class="thread" role="log">
      <article v-for="(turn,i) in turns" :key="i">
        <p class="question">{{turn.question}}</p>
        <details v-if="turn.steps.length" :open="!turn.reply">
          <summary>执行记录 · {{turn.steps.length}}</summary>
          <div v-for="(step,j) in turn.steps" :key="j">{{step}}</div>
        </details>
        <p v-if="turn.error" class="error">{{turn.error}}</p>
        <template v-else-if="turn.reply">
          <div class="prose" v-html="markdown.render(turn.reply.answer || turn.reply.message || '本次没有返回正文')"></div>
          <aside v-if="turn.reply.claimRecord" class="proof"><strong>本人理赔记录</strong>{{turn.reply.claimRecord}}</aside>
          <aside v-if="turn.reply.trials?.length" class="proof">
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
    <small v-if="turns.length && topic==='policy'">AI 回答仅供参考，保障与赔付以保单及实际理赔记录为准。</small>
    <form @submit.prevent="ask()">
      <textarea v-model="input" :aria-label="topic==='analytics'?'输入统计问题':'条款问题'" rows="2"
        :maxlength="topic==='analytics'?500:160" :disabled="busy" :placeholder="turns.length?'继续追问…':'输入问题，按 Enter 发送'"
        @keydown.enter.exact="e=>{if(!e.isComposing){e.preventDefault();ask()}}"/>
      <button type="button" v-if="busy" @click="controller?.abort()">停止</button>
      <button v-else class="send" :disabled="!input.trim()">{{topic==='analytics'?'提交分析':'提问'}}</button>
    </form>
  </div>
</template>

<style scoped>
.assistant{font-size:14px;line-height:1.65;min-width:0;margin:12px 0;color:#243b55}
.actions,.suggestions,form{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.actions{justify-content:space-between;color:#52687f;font-size:12px;margin-bottom:8px}
button{cursor:pointer;background:white;border:1px solid #cadaeb;color:#24547c;border-radius:9px;padding:6px 10px;font:inherit}
button:hover{background:#edf6ff}button:disabled{opacity:.5;cursor:default}
.thread{max-height:390px;overflow:auto;overflow-wrap:anywhere}
p{white-space:pre-wrap;margin:6px 0 10px}
.question{background:#e7f2ff;padding:8px 12px;width:fit-content;max-width:90%;margin-left:auto;border-radius:13px 13px 3px 13px}
details,small{color:#506780;font-size:13px}summary{cursor:pointer}
form{margin-top:12px;border:1px solid #c6d6e5;border-radius:12px;padding:8px;background:white}
textarea{min-width:110px;flex:1;border:0;font:inherit;resize:vertical;color:inherit;padding:4px;background:transparent}
.send,.send:hover{background:#195ba1;color:white;border:0}.error{color:#ac3030}
.prose{overflow-x:auto;line-height:1.75;margin:8px 0 12px}
.prose :deep(p),.prose :deep(ul),.prose :deep(ol){margin:.45em 0}
.prose :deep(ul),.prose :deep(ol){padding-left:1.5em}
.prose :deep(:is(h1,h2,h3,h4,h5,h6)){font-size:1.05em;margin:.8em 0 .3em}
.prose :deep(table){width:100%;border-collapse:collapse;font-size:13px}
.prose :deep(th),.prose :deep(td){padding:6px 9px;border:1px solid #dbe4ef;text-align:left}
.prose :deep(th){background:#f1f6fc}
.prose :deep(pre){overflow:auto;padding:10px;background:#f1f6fc}
.proof{padding:9px 12px;background:#eff7f5;border-left:3px solid #368879;margin:8px 0}
.proof strong{display:block;color:#205f57}
.sources{margin:8px 0 14px}.sources details{padding:4px 0 4px 12px}
form:focus-within{border-color:#3778b9;box-shadow:0 0 0 2px #3778b920}
textarea:focus{outline:none;box-shadow:none}
</style>
