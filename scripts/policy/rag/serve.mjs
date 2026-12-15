import http from 'node:http'
import {readFileSync, writeFileSync} from 'node:fs'
import {createHash} from 'node:crypto'
import {getLlama,LlamaChatSession} from 'node-llama-cpp'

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
const llama=await getLlama({gpu:false,build:'never'})
const model=await llama.loadModel({modelPath:process.env.POLICY_MODEL})
const llm='Qwen2.5-0.5B-Instruct-Q4_K_M'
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
  let fact=body
  const delay=q.match(/(\d+)\s*分钟/)
  if(!legal && id.endsWith('-3') && delay && !/小时|起飞|[.]\d|负|[-−]/.test(q)){
    const n=Number(delay[1]), ok=n>=input.delayThresholdMinutes
    if(n>10080) return no('请核对到达延误分钟数。')
    fact='按保障期内正常到达计算，延误'+n+'分钟'+(ok?'达到':'未达到')+input.delayThresholdMinutes+'分钟门槛，'+
      (ok?'赔付'+Number(input.payoutAmount)+'元。':'不赔付。')
  }
  const context=await model.createContext({contextSize:1536,threads:4})
  let answer='',mode='GROUNDED_GENERATION'
  try {
    const session=new LlamaChatSession({contextSequence:context.getSequence(),
      systemPrompt:'只依据提供的事实用一句中文直接回答。保留数字、单位和否定词。不要增加建议、条件或背景。'})
    answer=(await session.prompt('资料：'+title+' '+article+'\n原文摘要：'+body+'\n问题：'+q+
      '\n已核对的回答要点：'+fact+'\n请用一句话作答。',{temperature:0,maxTokens:90})).trim()
  } finally { await context.dispose() }
  // 核对模型用词，涉及赔付、拒赔、法规和截止边界，只允许与通过校验的事实语义一致的表述。
  const norm=s=>s.replace(/[。；，：、！\s,.!]/g,'').replaceAll('赔付','赔').replaceAll('人民币','')
  if(norm(answer)!==norm(fact)){
    answer=fact
    mode='CITED_EXTRACT'
  }
  return {answer,mode,model:llm,citations:[{id,title,version,article,url,body,kind,sha256,
      score:Number(first.score.toFixed(4))}]}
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
