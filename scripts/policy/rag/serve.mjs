import http from 'node:http'
import {catalog,settings} from './retrieval.mjs'
import {answer} from './answer.mjs'

const cfg=settings()
if(!cfg.q||!cfg.embedding.base||!cfg.embedding.model)
  throw Error('请配置 Qdrant 和 Embedding 服务，详见 scripts/policy/README.md')
let active=0
http.createServer(async(req,res)=>{
  const send=(status,data)=>{res.writeHead(status,{'Content-Type':'application/json; charset=utf-8'});res.end(JSON.stringify(data))}
  if(req.url==='/health')return send(200,{count:catalog.entries.length,chatConfigured:!!(cfg.chat.base&&cfg.chat.model)})
  if(req.url!=='/ask'||req.method!=='POST')return send(404,{})
  if(active>=8)return send(429,{})
  active++
  try{
    let raw=''
    req.setEncoding('utf8')
    for await(const chunk of req){raw+=chunk;if(raw.length>4096)return send(413,{})}
    let input
    try{input=JSON.parse(raw)}catch{return send(400,{})}
    if(input?.preview===true)input={...catalog.review.find(p=>p.productCode==='STD'&&p.termsVersion==='1.0'),
      question:input.question,context:input.context}
    send(200,await answer(input,{cfg}))
  }catch{
    send(503,{message:'检索服务暂不可用，请稍后查询。'})
  }finally{active--}
}).listen(18084,'127.0.0.1')
