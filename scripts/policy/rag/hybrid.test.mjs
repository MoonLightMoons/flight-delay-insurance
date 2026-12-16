import test from 'node:test'
import assert from 'node:assert/strict'
import {catalog, pieces, sparse, rrf, eligible, planSync, settings, embed} from './retrieval.mjs'
import {answer, validate, trialFor} from './answer.mjs'

const product=catalog.review.find(p=>p.productCode==='STD')
const get=id=>catalog.entries.find(e=>e.id===id)
const terms=get('STD-1.0-3')
const fn=id=>({id,score:1})
test('分片保留条号和版本，修改一条仅向量化一条，重复同步为空',()=>{
  const a=pieces(catalog.entries,'model-1')
  const known=new Set(a.map(p=>p.id))
  assert.equal(a.length,25)
  assert.equal(planSync(a,known).length,0)
  const b=pieces(catalog.entries.map(e=>e===terms?{...e,body:e.body+'修订。'}:e),'model-1')
  assert.equal(planSync(b,known).length,1)
  assert.equal(planSync(pieces(catalog.entries,'model-2'),known).length,25)
  const long=pieces([{...terms,body:'分段条款。'.repeat(150)}],'model-1')
  assert.ok(long.length>1)
  assert.equal(long.map(p=>p.text).join(''),'分段条款。'.repeat(150))
  assert.ok(long.every(p=>p.entry.version==='1.0'&&p.entry.article===terms.article))
})
test('分词去重，RRF 取两路共同前排的候选，产品及快照版本隔离',()=>{
  const s=sparse('到达延误 延误')
  assert.equal(new Set(s.indices).size,s.indices.length)
  assert.deepEqual(s.indices,[...s.indices].sort((a,b)=>a-b))
  const result=rrf([[fn('a'),fn('b')],[fn('c'),fn('b')]])
  assert.equal(result[0].id,'b')
  assert.equal(eligible(product,'sim').length,7)
  assert.equal(eligible(product,'mixed').length,11)
  assert.equal(eligible({...product,termsVersion:'0.9'},'sim').length,0)
})
test('试算只由规则返回，即使金额和方向相同也不采用模型文案',()=>{
  const trial=trialFor(120,product)
  const good={answer:'到达时晚了120分钟，满足保障期内的理赔条件，可获赔200元。',citations:[terms.id],direction:'PAY',amount:'200.00'}
  assert.ok(!validate(good,[terms],trial,product))
  for(const bad of [{direction:'NO_PAY'},{amount:'300.00'},{citations:['PLUS-1.0-3']},
    {answer:'无法获得200元赔偿。'},{answer:'到达延误120分钟，不能赔付200元。'},
    {answer:'到达延误120分钟，可获赔300元。'},{answer:'到达延误120分钟，满60分钟可获赔200元。'}]){
    assert.ok(!validate({...good,...bad},[terms],trial,product))
  }
})
test('没有召回证据就拒答，比较句不送给模型，模型故障回退到条款',async()=>{
  const ask=(question,rows)=>answer({...product,question},{search:async()=>rows,generate:async()=>{throw Error('unavailable')}})
  assert.equal((await ask('保费多少钱',[])).mode,'NO_EVIDENCE')
  assert.equal((await ask('到达延误不到120分钟赔吗',[terms])).mode,'CLARIFICATION')
  assert.equal((await ask('到达延误120分钟赔吗',[terms])).trial.direction,'PAY')
  assert.equal((await ask('到达延误120分钟赔吗',[get('PLUS-1.0-3')])).mode,'NO_EVIDENCE')
})
test('向量地址与聊天地址分开，拒绝把密钥随明文请求外传',async()=>{
  assert.throws(()=>settings({POLICY_CHAT_BASE_URL:'http://public.example.org/v1'}))
  const cfg=settings({POLICY_EMBEDDING_BASE_URL:'https://embedding.example.org/v1',POLICY_EMBEDDING_MODEL:'custom',POLICY_CHAT_BASE_URL:'https://chat.example.org/v1',POLICY_CHAT_MODEL:'chat'})
  await assert.rejects(()=>embed(['a','b'],cfg,false,async()=>({data:[{index:0,embedding:[1,2]}]})))
})

test('保单取实际延误和生效区间，超期或无记录只列规则',async()=>{
  const ask=coveredEvent=>answer({...product,question:'我的保单这班能赔吗',context:{
    source:'POLICY',policyStatus:'EXPIRED',flightStatus:'ARRIVED',coveredEvent,arrivalDelayMinutes:127}},
    {search:async()=>[terms],generate:async()=>null})
  const ok=await ask(true)
  assert.equal(ok.trial.direction,'PAY')
  assert.equal(ok.trial.payoutAmount,'200.00')
  assert.match(ok.context,/已到期.*127分钟/)
  assert.equal((await ask(false)).trial,undefined)
})

test('实际问答保留两条互斥依据，缺失任何一条时不猜测',async()=>{
  const run=rows=>answer({...product,question:'取消和延误能叠加吗'},
    {search:async()=>rows,generate:async()=>null})
  const result=await run([terms,get('STD-1.0-4')])
  assert.deepEqual(result.citations.map(r=>r.id),['STD-1.0-4','STD-1.0-3'])
  assert.equal((await run([terms])).mode,'NO_EVIDENCE')
})

test('读航班预览关联机场 UTC 时间并在服务端计算北京时间',async()=>{
  const result=await answer({...product,question:'最晚什么时候能投保',context:{
    source:'PREVIEW',flightStatus:'SCHEDULED',departureUtc:'2026-12-30T19:00:00Z'}},
    {search:async()=>[get('STD-1.0-2')],generate:async()=>null})
  assert.match(result.context,/2026\/12\/31 01:00:00/)
})

test('独立服务可返回自然改述，不能把模型伪造的来源交给前端',async()=>{
  const ask=citations=>answer({...product,question:'保费多少钱'},{
    search:async()=>[get('STD-1.0-1')],generate:async()=>({
      answer:'这款保险每份收取20元保费。',direction:'REFERENCE',amount:null,citations
    })})
  assert.equal((await ask(['STD-1.0-1'])).mode,'GROUNDED_GENERATION')
  assert.equal((await ask(['STD-1.0-7'])).mode,'CITED_EXTRACT')
})

test('通过兼容接口发送经筛选的条款，模型返回值不包含身份信息',async t=>{
  const {createServer}=await import('node:http')
  const received=[]
  const server=createServer(async(req,res)=>{
    let body=''
    for await(const chunk of req)body+=chunk
    received.push({url:req.url,key:req.headers.authorization,data:JSON.parse(body)})
    res.setHeader('content-type','application/json')
    res.end(JSON.stringify({choices:[{message:{content:JSON.stringify({
      answer:'这份保险的保费为20元。',citations:['STD-1.0-1'],direction:'REFERENCE',amount:null})}}]}))
  })
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve))
  t.after(()=>server.close())
  const cfg=settings({POLICY_CHAT_BASE_URL:'http://127.0.0.1:'+server.address().port+'/v1',
    POLICY_CHAT_MODEL:'unit-chat',POLICY_CHAT_API_KEY:'unit-key'})
  const result=await answer({...product,question:'保费多少钱',passengerId:'private-marker',
    context:{source:'POLICY',flightStatus:'SCHEDULED',walletId:'private-marker'}},
    {cfg,search:async()=>[get('STD-1.0-1')]})
  assert.equal(result.mode,'GROUNDED_GENERATION')
  assert.equal(received[0].url,'/v1/chat/completions')
  assert.equal(received[0].key,'Bearer unit-key')
  assert.equal(received[0].data.model,'unit-chat')
  assert.doesNotMatch(JSON.stringify(received[0].data),/private-marker|unit-key/)
})

test('跨来源问题分开召回公共规定和保单条款，两边都有证据才回答',async()=>{
  const q={...product,question:'中国规定和标准版延误门槛有何不同'}
  const r=await answer(q,{search:async(_,p,scope)=>scope==='sim'?[terms]:[get('CN-03')],generate:async()=>null})
  assert.deepEqual(r.citations.map(x=>x.id),['CN-03','STD-1.0-3'])
  assert.ok(r.answer.includes('超过15分钟')&&r.answer.includes('120分钟'))
})

test('只有向量相近但缺乏主题证据时拒答，不向模型提交无关问题',async()=>{
  let count=0
  const deps={search:async()=>[{...get('STD-1.0-6'),similarity:.82,lexical:0.2}],generate:async()=>{count++}}
  for(const question of ['怎么做红烧肉','今天中午吃什么','一加一等于多少']){
    const result=await answer({...product,question},deps)
    assert.equal(result.mode,'NO_EVIDENCE')
    assert.equal(result.citations.length,0)
  }
  assert.equal(count,0)
})

test('未命中标签的问法可由高置信语义和稀疏检索共同支持',async()=>{
  const run=(similarity,lexical)=>answer({...product,question:'这款要交几块钱'},{
    search:async()=>[{...get('STD-1.0-1'),similarity,lexical}],generate:async()=>null})
  assert.equal((await run(.94,.7)).citations[0]?.id,'STD-1.0-1')
  assert.equal((await run(.94,0)).mode,'NO_EVIDENCE')
  assert.equal((await run(.82,.7)).mode,'NO_EVIDENCE')
})

test('多条引用不能把保费和赔付金额互换，也不能把到达分钟数当作门槛',()=>{
  const premium=get('STD-1.0-1')
  const data={answer:'保费为200元，到达延误满120分钟时可赔20元。',direction:'REFERENCE',
    amount:null,citations:[premium.id,terms.id]}
  assert.ok(!validate(data,[premium,terms],null,product))
  assert.ok(validate({...data,answer:'保费为20元，到达延误满120分钟时可赔200元。'},[premium,terms],null,product))
  assert.ok(!validate({answer:'到达延误150分钟，已达到150分钟的门槛，可获赔200元。',
    direction:'PAY',amount:'200.00',citations:[terms.id]},[terms],trialFor(150,product),product))
})

test('119 分钟反例、否定与双重否定都不能替换服务端试算',async()=>{
  const cases=[
    [119,'到达延误119分钟，未达到120分钟门槛，但仍可理赔。'],
    [119,'到达延误119分钟，不赔付的说法不正确，依然可以申请理赔。'],
    [119,'到达延误119分钟，未达到120分钟门槛，并非不能获赔。'],
    [120,'到达延误120分钟，可获赔200元，不过不会支付。'],
    [120,'到达延误120分钟，虽可获赔200元，实际拒绝理赔。']
  ]
  let calls=0
  for(const [minutes,text] of cases){
    const trial=trialFor(minutes,product)
    const forged={answer:text,direction:trial.direction,amount:trial.payoutAmount,citations:[terms.id]}
    const result=await answer({...product,question:'到达延误'+minutes+'分钟赔吗'},{
      search:async()=>[terms],generate:async()=>{calls++;return forged}})
    assert.equal(result.mode,'CITED_EXTRACT')
    assert.equal(result.answer,minutes===119?'按保障期内正常到达计算，延误119分钟未达到120分钟门槛，不赔付。':
      '按保障期内正常到达计算，延误120分钟达到120分钟门槛，赔付200元。')
    assert.deepEqual(result.trial,trial)
    assert.equal(result.citations[0].id,terms.id)
  }
  assert.equal(calls,0)
})
test('本人保单按实际事件试算，模型不能改写结论',async()=>{
  let calls=0
  for(const minutes of [119,120]){
    const context={source:'POLICY',policyStatus:'ACTIVE',flightStatus:'ARRIVED',
      coveredEvent:true,arrivalDelayMinutes:minutes}
    const result=await answer({...product,question:'我的保单这班能赔吗',context},{
      search:async()=>[terms],generate:async()=>{calls++}})
    assert.equal(result.trial.direction,minutes===119?'NO_PAY':'PAY')
    assert.equal(result.trial.payoutAmount,minutes===119?'0.00':'200.00')
  }
  assert.equal(calls,0)
})
test('上下文称呼不能给无关问题提供证据，同时保留有效的保单咨询',async()=>{
  let calls=0
  const ctx={source:'POLICY',policyStatus:'ACTIVE',flightStatus:'SCHEDULED'}
  const ask=question=>answer({...product,question,context:ctx},{
    search:async()=>[{...terms,similarity:.97,lexical:4}],generate:async()=>{calls++}})
  for(const question of ['这班怎么做红烧肉','我的保单推荐一部电影','这班航班今天吃什么','我的航班一加一等于几',
    '这张保单','我的保单和这班航班','本次帮我写一首诗','当前航班怎么修电脑']){
    const r=await ask(question)
    assert.equal(r.mode,'NO_EVIDENCE',question)
    assert.deepEqual(r.citations,[])
    assert.equal(r.context,undefined)
  }
  assert.equal(calls,0)
  assert.equal((await ask('我的保单这班能赔吗')).citations[0].id,terms.id)
  assert.equal((await ask('这班的延误门槛是多少')).citations[0].id,terms.id)
})
