import {readFileSync} from 'node:fs'
import {createHash} from 'node:crypto'

export const catalog=JSON.parse(readFileSync(new URL('../../../docs/ai/clauses.json',import.meta.url),'utf8'))
export const hash=s=>createHash('sha256').update(s).digest('hex')
const segmenter=new Intl.Segmenter('zh-CN',{granularity:'word'})

function endpoint(value){
  if(!value)return ''
  const u=new URL(value)
  if(u.username || u.password || u.search || u.hash ||
      !(u.protocol==='https:' || (u.protocol==='http:' && ['127.0.0.1','localhost','[::1]'].includes(u.hostname))))
    throw Error('服务地址必须使用 HTTPS，回环测试地址可以使用 HTTP')
  return u.href.replace(/\/+$/,'')
}

export function settings(env=process.env){
  const provider=name=>({
    base:endpoint(env['POLICY_'+name+'_BASE_URL']),
    key:env['POLICY_'+name+'_API_KEY'],
    model:env['POLICY_'+name+'_MODEL']
  })
  const collection=env.POLICY_QDRANT_COLLECTION||'s103_policy_v2'
  if(!/^[a-z0-9_-]{1,64}$/i.test(collection))throw Error('集合名称不合法')
  const q=endpoint(env.POLICY_QDRANT_URL)
  const embedding=provider('EMBEDDING')
  const queryPrefix=env.POLICY_EMBEDDING_QUERY_PREFIX||''
  const documentPrefix=env.POLICY_EMBEDDING_DOCUMENT_PREFIX||''
  const fingerprint=hash(JSON.stringify(['policy-v2',embedding.model,documentPrefix,queryPrefix]))
  return {chat:provider('CHAT'),embedding,rerank:provider('RERANK'),fingerprint,queryPrefix,documentPrefix,
    q,collection,readKey:env.POLICY_QDRANT_API_KEY,writeKey:env.POLICY_QDRANT_WRITE_KEY}
}

export async function request(url,body,headers={},method='POST',timeout=7000){
  const res=await fetch(url,{method,headers:{'content-type':'application/json',...headers},
    body:body===undefined?undefined:JSON.stringify(body),
    redirect:'error',signal:AbortSignal.timeout(timeout)})
  if(!res.ok)throw Object.assign(Error('服务返回 HTTP '+res.status),{status:res.status})
  return res.json()
}

export function auth(key){return key?{Authorization:'Bearer '+key}:{}}

export async function embed(texts,cfg,query=false,send=request){
  const {base,key,model}=cfg.embedding
  if(!base || !model)throw Error('缺少 Embedding 服务配置')
  const prefix=query?cfg.queryPrefix:cfg.documentPrefix
  const {data}=await send(base+'/embeddings',{model,input:texts.map(s=>prefix+s),encoding_format:'float'},auth(key))
  if(!Array.isArray(data) || data.length!==texts.length)throw Error('向量数量不符')
  const vectors=data.slice().sort((a,b)=>a.index-b.index).map((row,i)=>{
    if(row.index!==i || !Array.isArray(row.embedding) || !row.embedding.length ||
       !row.embedding.every(Number.isFinite) || !row.embedding.some(x=>x!==0))throw Error('无效的语义向量')
    return row.embedding
  })
  if(vectors.some(v=>v.length!==vectors[0].length))throw Error('向量维度不一致')
  return vectors
}

// 先按文章版本、条号分组，再沿句子边界切长段，短条款整体保留。
export function pieces(entries,profile){
  const chunks=[]
  for(const entry of entries){
    if(!entry.id||!entry.version||!entry.body?.trim()||!entry.url||
       !['SIM','PUBLIC'].includes(entry.kind)||(entry.kind==='SIM'&&!entry.productCode))
      throw Error('条款缺少来源、版本或产品标识')
    const parts=[]
    let text=''
    for(const sentence of entry.body.split(/(?<=[。！？；\n])/u)){
      if(text&&text.length+sentence.length>320){parts.push(text);text=''}
      for(const ch of sentence){
        if(text.length+ch.length>320){parts.push(text);text=''}
        text+=ch
      }
    }
    if(text)parts.push(text)
    for(const [part,text] of parts.entries()){
      const digest=hash(JSON.stringify([entry.id,entry.version,entry.productCode,entry.kind,entry.title,
        entry.article,entry.url,entry.tags,part,text,profile]))
      const id=[digest.slice(0,8),digest.slice(8,12),'5'+digest.slice(13,16),'8'+digest.slice(17,20),digest.slice(20,32)].join('-')
      chunks.push({id,digest,entry,part,text})
    }
  }
  if(new Set(chunks.map(p=>p.id)).size!==chunks.length)throw Error('条款片段重复')
  return chunks
}

export function eligible(product,scope){
  return catalog.entries.filter(e=>e.kind==='PUBLIC'?scope!=='sim':
    scope!=='public'&&e.productCode===product.productCode&&e.version===product.termsVersion)
}

// 中文按词切分并补充相邻汉字，稀疏向量的 IDF 由 Qdrant 根据集合维护。
export function sparse(text,document=false){
  const s=text.normalize('NFKC').toLowerCase()
  const tokens=[...segmenter.segment(s)].filter(w=>w.isWordLike).map(w=>w.segment)
  for(const match of s.matchAll(/(?=([\p{Script=Han}]{2}))/gu))tokens.push(match[1])
  const counts=new Map()
  for(const t of tokens){
    const id=parseInt(hash(t).slice(0,8),16)
    counts.set(id,(counts.get(id)??0)+1)
  }
  const indices=Array.from(counts.keys()).sort((a,b)=>a-b)
  // 固定参考长度使追加条款无需重写旧向量。k1=1.2，b=0.75。
  const norm=1.2*(.25+.75*tokens.length/64)
  return {indices,values:indices.map(id=>document?2.2*counts.get(id)/(counts.get(id)+norm):1)}
}

export function rrf(lists){
  const fused=new Map()
  for(const list of lists)list.forEach((item,i)=>{
    const prev=fused.get(item.id)
    fused.set(item.id,{...item,score:(prev?.score??0)+1/(60+i+1)})
  })
  return [...fused.values()].sort((a,b)=>b.score-a.score)
}

export const planSync=(parts,known)=>parts.filter(p=>!known.has(p.id))

function store(cfg,write=false){
  if(!cfg.q)throw Error('未配置向量数据库')
  const key=write?cfg.writeKey:cfg.readKey
  if(write && !cfg.writeKey && !['127.0.0.1','localhost','[::1]'].includes(new URL(cfg.q).hostname))
    throw Error('远程发布须单独配置写入密钥')
  const headers=key?{'api-key':key}:{}
  return async(path,body,method)=> (await request(cfg.q+'/collections/'+cfg.collection+path,body,headers,method)).result
}

export async function sync(cfg,apply=false,entries=catalog.entries){
  const parts=pieces(entries,cfg.fingerprint)
  const db=store(cfg,apply)
  const current=await db('',undefined,'GET').catch(e=>{if(e.status!==404)throw e})
  const known=new Set()
  if(current){
    if(!current.config.params.vectors?.semantic || !current.config.params.sparse_vectors?.bm25)
      throw Error('集合结构不匹配，请使用独立的投保知识库集合')
    for(let i=0;i<parts.length;i+=128){
      const existing=await db('/points',{ids:parts.slice(i,i+128).map(c=>c.id),with_payload:['digest'],with_vector:false})
      for(const p of existing)if(parts.some(c=>c.id===p.id&&c.digest===p.payload.digest))known.add(p.id)
    }
  }
  const changed=planSync(parts,known)
  const stats={total:parts.length,unchanged:known.size,pending:changed.length,written:0}
  if(!apply || !changed.length)return stats
  let size=current?.config.params.vectors.semantic.size
  for(let i=0;i<changed.length;i+=16){
    const batch=changed.slice(i,i+16)
    const dense=await embed(batch.map(({entry,text})=>entry.title+' '+entry.article+' '+text),cfg)
    if(!size){
      size=dense[0].length
      await db('',{vectors:{semantic:{size,distance:'Cosine'}},sparse_vectors:{bm25:{modifier:'idf'}}},'PUT')
      for(const field_name of ['kind','productCode','version','profile'])
        await db('/index?wait=true',{field_name,field_schema:'keyword'},'PUT')
    }
    if(size!==dense[0].length)throw Error('模型维度与集合不符，请更换新集合')
    const points=batch.map(({id,digest,entry,part,text},j)=>({
      id,vector:{semantic:dense[j],bm25:sparse([entry.title,entry.tags,text].join(' '),true)},
      payload:{profile:cfg.fingerprint,source:entry.id,version:entry.version,kind:entry.kind,
        productCode:entry.productCode??'',article:entry.article,part,text,digest,url:entry.url}
    }))
    const result=await db('/points?wait=true',{points},'PUT')
    if(result.status!=='completed')throw Error('向量写入未完成')
    stats.written+=points.length
  }
  stats.pending-=stats.written
  return stats
}

const match=(key,value)=>({key,match:{value}})
export async function search(text,product,scope,cfg,strategy='hybrid',limit=4){
  const allowed=pieces(eligible(product,scope),cfg.fingerprint)
  if(!allowed.length)return []
  const byId=new Map(allowed.map(c=>[c.id,c]))
  const sim={must:[match('kind','SIM'),match('productCode',product.productCode),match('version',product.termsVersion)]}
  const pub=match('kind','PUBLIC')
  const boundary=scope==='public'?pub:scope==='sim'?sim:{should:[sim,pub]}
  const filter={must:[boundary,match('profile',cfg.fingerprint),{has_id:[...byId.keys()]}]}
  const searches=[]
  const add=(using,query)=>searches.push({using,query,filter,limit:Math.max(limit,8),with_payload:['digest'],with_vector:false})
  if(strategy!=='bm25')add('semantic',(await embed([text],cfg,true))[0])
  if(strategy!=='dense'){
    const words=sparse(text)
    if(words.indices.length)add('bm25',words)
  }
  if(!searches.length)return []
  const batch=await store(cfg)('/points/query/batch',{searches})
  const lists=batch.map(({points})=>points.filter(p=>byId.get(p.id)?.digest===p.payload?.digest))
  const order=lists.length===1?lists[0]:rrf(lists)
  // 多段命中同一条款时仅引用一次。只展示审核资料正文，拒绝脏索引的正文和链接。
  const found=new Map()
  for(const hit of order){
    const {entry}=byId.get(hit.id)
    if(!found.has(entry.id)){
      const scoreFor=name=>lists[searches.findIndex(s=>s.using===name)]?.find(p=>p.id===hit.id)?.score
      found.set(entry.id,{...entry,score:hit.score,similarity:scoreFor('semantic'),lexical:scoreFor('bm25')})
    }
  }
  let rows=[...found.values()]
  const rerank=cfg.rerank
  if(strategy==='hybrid'&&rerank.base&&rerank.model&&rows.length>1){
    try{
      const {results}=await request(rerank.base+'/rerank',{model:rerank.model,query:text,
        documents:rows.map(e=>e.title+' '+e.body),top_n:rows.length},auth(rerank.key),'POST',3500)
      const ids=results.map(r=>r.index)
      if(new Set(ids).size===rows.length&&ids.length===rows.length&&ids.every(i=>Number.isInteger(i)&&rows[i]))
        rows=ids.map(i=>rows[i])
    }catch{ /* 重排不可用时沿用 RRF 排名。 */ }
  }
  return rows.slice(0,limit)
}
