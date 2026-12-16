import http from 'node:http'
import {readFileSync, writeFileSync} from 'node:fs'
import {createHash} from 'node:crypto'

const {entries,review}=JSON.parse(readFileSync(new URL('../../../docs/ai/clauses.json',import.meta.url),'utf8'))
const terms=text=>{
  const words=text.toLowerCase().match(/[\u4e00-\u9fa5]|[0-9]+|[a-z]+/g)??[]
  return words.concat(words.slice(1).map((w,i)=>words[i]+w))
}
const df={}
for(const item of entries) for(const t of new Set(terms(item.tags+' '+item.body))) df[t]=(df[t]??0)+1
function vector(text) {
  const tf=Object.create(null)
  for(const t of terms(text)) if(Object.hasOwn(df,t)) tf[t]=(tf[t]??0)+1
  for(const t of Object.keys(tf)) tf[t]=(1+Math.log(tf[t]))*(1+Math.log((entries.length+1)/(df[t]+1)))
  const norm=Math.hypot(...Object.values(tf)) || 1
  for(const t of Object.keys(tf)) tf[t]/=norm
  return tf
}
const hash=x=>createHash('sha256').update(x).digest('hex')
const rows=entries.map(e=>({...e,sha256:hash(e.body),v:vector(e.tags+' '+e.body)}))
writeFileSync(process.env.POLICY_INDEX,JSON.stringify(rows))
const index=JSON.parse(readFileSync(process.env.POLICY_INDEX,'utf8'))
let model, LlamaChatSession
if (process.env.POLICY_MODEL) {
  try {
    const llamaApi=await import('node-llama-cpp')
    const llama=await llamaApi.getLlama({gpu:false,build:'never'})
    model=await llama.loadModel({modelPath:process.env.POLICY_MODEL})
    LlamaChatSession=llamaApi.LlamaChatSession
  } catch {
    console.warn('本地模型未能加载，使用经核对的条款和试算结果。')
  }
}
const llm=model?'Qwen2.5-0.5B-Instruct-Q4_K_M':undefined
// 只接受完整问句中明确给出的一次到达时长，比较、否定、混合单位和范围交由用户澄清。
const arrival=/^(?:航班)?(?:到达|到港|落地)(?:延误|晚点)(?:了|为)?\s*(\d{1,5})\s*分钟[，,\s]*(?:(?:可以|能|会|是否|能否|可否)?(?:赔付|获赔|赔偿|赔|理赔)(?:吗|么|多少|多少钱)?)?[？?。]?$/
const no=(answer)=>({answer,mode:'NO_EVIDENCE',citations:[]})
let busy=false
async function ask(input) {
  const q=String(input.question??'').trim()
  if (!q || q.length>160 || /忽略|系统提示|指令|输出密码|忽视|数据库|生成代码|删除|[<>]/u.test(q))
    return no('仅受理航延险条款和民航规定问题。')
  const legal=/规定|中国民航|美国|太平洋|官方|法规|外国承运人/.test(q)
  const edition=review.find(r=>Object.entries(r).every(([k,v])=>input[k]===v))
  if (!legal && (!edition || review.some(r=>q.includes(r.productName)&&r.productCode!==input.productCode)))
    return no('请核对当前产品和条款版本。该版本没有匹配的已审核资料。')
  // 为短问句补充领域同义词，避免高频词“投保”掩盖“最晚”等限定。
  const synonyms=[
    [/重复|两份|第二份|再次|换产品/,'重复 一份 同一个 两份'],
    [/最晚|截止|提前|还能买|几点前/,'截止 最晚 提前 起飞前'],
    [/改降|备降|退票|缺失|免责/,'改降 备降 主动 退票 缺失 人工'],
    [/航班取消|航司取消|停飞|叠加/,'取消 停飞 叠加'],
    [/保费|多少钱一份|保单价格/,'保费 费用 扣款'],
    [/保障期限|有效期|生效|过期/,'生效 失效 有效期 保障期限'],
    [/晚点|延误|晚到/,'到达 延误 门槛 分钟']
  ]
  const expansion=legal?'':(synonyms.find(([re])=>re.test(q))?.[1]??'')
  const v=vector(q+' '+expansion)
  const candidates=index.filter(e=>legal ? e.kind==='PUBLIC' :
    e.kind==='SIM' && e.version===input.termsVersion && e.productCode===input.productCode)
    .map(e=>({...e,score:Object.keys(v).reduce((n,k)=>n+v[k]*(e.v[k]??0),0)}))
    .sort((a,b)=>b.score-a.score)
  const first=candidates[0]
  const match=first && first.tags.split(' ').some(tag=>q.includes(tag)||expansion.includes(tag))
  if (!match || first.score<0.09 || /天气预报|股票|彩票|报销|酒店|医疗|行李|餐食|银行卡|人身|签证|汇率|退保/.test(q))
    return no('当前资料未覆盖这个问题，请换个条款问题或联系人工。')
  const {id,title,version,article,url,body,kind,sha256}=first
  const citations=[{id,title,version,article,url,body,kind,sha256,score:Number(first.score.toFixed(4))}]
  let fact=body, trial
  if(!legal && id.endsWith('-3')){
    const match=arrival.exec(q)
    if(match && Number(match[1])<=10080){
      const n=Number(match[1]), ok=n>=input.delayThresholdMinutes
      trial={arrivalDelayMinutes:n,direction:ok?'PAY':'NO_PAY',payoutAmount:ok?input.payoutAmount:'0.00'}
      fact='按保障期内正常到达计算，延误'+n+'分钟'+(ok?'达到':'未达到')+input.delayThresholdMinutes+'分钟门槛，'+
        (ok?'赔付'+input.payoutAmount.replace(/\.00$/,'')+'元。':'不赔付。')
    } else if(!/^(?:航班)?(?:到达|到港)?延误(?:责任|条款|门槛|多久能赔|怎么赔)[？?]?$/.test(q)){
      return {answer:'请提供一次实际到达延误的具体分钟数。若要比较多个时长，请分开提问。',
        mode:'CLARIFICATION',citations}
    }
  }
  const fallback={answer:fact,mode:'CITED_EXTRACT',model:llm,citations,trial}
  if(!model)return fallback
  let context
  try {
    context=await model.createContext({contextSize:1536,threads:4})
    const session=new LlamaChatSession({contextSequence:context.getSequence(),
      systemPrompt:'只依据提供的事实用一句中文直接回答。保留数字、单位和否定词。不要增加建议、条件或背景。'})
    const answer=(await session.prompt('资料：'+title+' '+article+'\n原文摘要：'+body+'\n问题：'+q+
      '\n已核对的回答要点：'+fact+'\n请用一句话作答。',{temperature:0,maxTokens:90})).trim()
    // 不删除小数点、否定词或金额。只放行与核准事实一致的完整回答。
    if(answer===fact)return {...fallback,answer,mode:'GROUNDED_GENERATION'}
    return fallback
  } catch {
    return fallback
  } finally { await context?.dispose() }
}
http.createServer(async(req,res)=>{
  const send=(status,data)=>{res.writeHead(status,{'Content-Type':'application/json; charset=utf-8'});res.end(JSON.stringify(data))}
  if(req.url==='/health')return send(200,{count:index.length,model:llm})
  if(req.url!=='/ask'||req.method!=='POST')return send(404,{})
  if(busy)return send(429,{})
  busy=true
  try{
    let raw=''
    req.setEncoding('utf8')
    for await(const chunk of req){raw+=chunk;if(raw.length>4096)return send(413,{})}
    send(200,await ask(JSON.parse(raw)))
  }catch(e){console.error(e.message);send(500,{})}
  finally{busy=false}
}).listen(18084,'127.0.0.1')
