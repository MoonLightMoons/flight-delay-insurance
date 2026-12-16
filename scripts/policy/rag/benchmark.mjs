import {readFileSync,writeFileSync} from 'node:fs'
import {catalog,settings,search} from './retrieval.mjs'

const questions=JSON.parse(readFileSync(new URL('./retrieval-cases.json',import.meta.url)))
const cfg=settings()
if(cfg.rerank.base)throw Error('基础对照组需关闭可选重排服务')
const product=catalog.review.find(x=>x.productCode==='STD')
const methods=['bm25','dense','hybrid']
const rows=questions.map(q=>({...q,results:{}}))
const rounds=3
const pct=x=>Math.round(x*10000)/100
const ms=x=>Math.round(x*100)/100
const mean=a=>a.reduce((n,x)=>n+x,0)/a.length
for(const method of methods){
  if(!(await search('到达延误',product,'sim',cfg,method,3)).length)throw Error('未找到已发布的标准版条款')
}
for(let round=0;round<rounds;round++){
  for(const [i,row] of rows.entries()){
    for(let k=0;k<methods.length;k++){
      const method=methods[(i+k+round)%methods.length]
      const start=performance.now()
      const top=(await search(row.question,product,row.scope,cfg,method,3)).map(h=>h.id)
      const elapsed=ms(performance.now()-start)
      const matched=top.filter(x=>row.relevant.includes(x))
      const first=top.findIndex(x=>row.relevant.includes(x))
      const runs=row.results[method]??=[]
      runs.push({top,ms:elapsed,first:first+1,hits:matched.length})
    }
  }
}
const summary={}
for(const method of methods){
  const runs=rows.flatMap(r=>r.results[method].map(s=>({...s,count:r.relevant.length})))
  const times=runs.map(r=>r.ms).sort((a,b)=>a-b)
  const metric=fn=>pct(mean(runs.map(fn)))
  summary[method]={top1Pct:metric(r=>Number(r.first===1)),recall3Pct:metric(r=>r.hits/r.count),
    complete3Pct:metric(r=>Number(r.hits===r.count)),mrr3:ms(mean(runs.map(r=>r.first?1/r.first:0))),
    p50ms:times[Math.ceil(times.length*.5)-1],p95ms:times[Math.ceil(times.length*.95)-1]}
}
console.table(summary)
writeFileSync(process.argv[2]||'retrieval-results.json',JSON.stringify({model:cfg.embedding.model,questions:questions.length,
  rounds,summary},null,2).replace(/\n}$/,',\n  "records": [\n')+rows.map(r=>'    '+JSON.stringify(r)).join(',\n')+'\n  ]\n}\n')
