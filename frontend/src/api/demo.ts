// 本机交互预览数据，全部是模拟样本。不会访问团队 MySQL。
import type { Flight, Claim, Appeal, Transaction, Operation, Rate, Lookup } from './business'

const flag = 'flight-insurance-preview'
const requested = new URLSearchParams(location.search).get('demo')
if (requested !== null) sessionStorage.setItem(flag, requested === '1' ? '1' : '0')
export const demoMode = sessionStorage.getItem(flag) === '1'
export function switchDemo(enabled: boolean) {
  sessionStorage.setItem(flag, enabled ? '1' : '0')
  const url = new URL(location.href)
  url.searchParams.delete('demo')
  location.assign(url)
}

function date(days: number) { return new Date(Date.now() + days * 86400000).toISOString().slice(0, 10) }
const airports: Lookup[] = [
  { id:'12', code:'ATL', name:'亚特兰大' }, { id:'16', code:'MIA', name:'迈阿密' },
  { id:'21', code:'JFK', name:'纽约肯尼迪' }, { id:'31', code:'LAX', name:'洛杉矶' },
  { id:'41', code:'ORD', name:'芝加哥奥黑尔' }, { id:'51', code:'SFO', name:'旧金山' },
]
const carriers: Lookup[] = [{id:'1',code:'AA',name:'美国航空'},{id:'2',code:'DL',name:'达美航空'},{id:'3',code:'UA',name:'联合航空'},{id:'4',code:'WN',name:'西南航空'}]
function buildFlight(id: string, day: string, carrier: number, no: string, origin: number, destination: number, status: string, delay: number | null, hour = '09:20'): Flight {
  const a = airports[origin], b = airports[destination], c = carriers[carrier]
  return { flightId:id, flightDate:day, carrierId:c.id, carrierCode:c.code, flightNumber:no, originAirportId:a.id, originCode:a.code,
    destinationAirportId:b.id, destinationCode:b.code, scheduledDepartureAt:null, scheduledArrivalAt:null, scheduledDepartureLocal:day+' '+hour,
    scheduledDepartureHhmm:Number(hour.replace(':','')), scheduledArrivalHhmm:1145, actualDepartureAt:null, actualArrivalAt:null,
    arrivalDelayMinutes:delay, departureDelayMinutes:delay == null ? null : Math.max(0,delay-5), status, delayStatus:status==='ARRIVED'&&delay!=null?(delay>=15?'DELAYED':'ON_TIME'):'UNKNOWN',
    dataSource:'SIMULATED', version:0, originTimeZone:'America/New_York',destinationTimeZone:'America/New_York',carrierDelayMinutes:delay&&delay>=15?Math.floor(delay*.3):null, weatherDelayMinutes:delay&&delay>=15?Math.floor(delay*.4):null,
    nasDelayMinutes:delay&&delay>=15?Math.floor(delay*.2):null, securityDelayMinutes:0, lateAircraftDelayMinutes:delay&&delay>=15?Math.floor(delay*.1):null }
}
const previewFlights = [
  buildFlight('1024',date(3),0,'9901',0,1,'SCHEDULED',null,'09:00'),
  buildFlight('1025',date(4),0,'9902',1,0,'SCHEDULED',null,'13:20'),
  buildFlight('1026',date(5),0,'9903',0,1,'CANCELLED',null),
  buildFlight('1027',date(3),1,'1872',2,0,'SCHEDULED',null,'15:45'),
  ...Array.from({length:48},(_,i)=>{
    const del = [0,7,24,42,-8,126,11,0,68,3,18,0][i%12]
    return buildFlight(String(2000+i),'2025-12-'+String(i%25+1).padStart(2,'0'),i%4,String(410+i*7),i%8===0?0:i%6,i%8===0?1:(i+2)%6,i%17===0?'CANCELLED':i%19===0?'DIVERTED':'ARRIVED',i%17===0||i%19===0?null:del)
  })
]
const products = [
  {productId:'1',productCode:'BASIC',productName:'轻享版',termsVersion:'1.0',premiumAmount:'10.00',payoutAmount:'80.00',cancellationAmount:'80.00',cutoffMinutes:120,delayThresholdMinutes:180,coverageHours:48,exclusionText:'改降及缺少到达数据转人工核验。'},
  {productId:'2',productCode:'STD',productName:'标准版',termsVersion:'1.0',premiumAmount:'20.00',payoutAmount:'200.00',cancellationAmount:'200.00',cutoffMinutes:120,delayThresholdMinutes:120,coverageHours:48,exclusionText:'改降及缺少到达数据转人工核验。'},
  {productId:'3',productCode:'PLUS',productName:'安心版',termsVersion:'1.0',premiumAmount:'35.00',payoutAmount:'300.00',cancellationAmount:'300.00',cutoffMinutes:120,delayThresholdMinutes:60,coverageHours:48,exclusionText:'改降及缺少到达数据转人工核验。'}
].map(p=>({...p,status:'ACTIVE'}))
type Terms = typeof products[number]
type DemoPolicy = { policyId: string; flightId: string; productId: string; premiumAmount: string; status: string; termsSnapshot: Terms; effectiveAt: string; expiresAt: string }
const now = () => new Date().toISOString()
const policies: DemoPolicy[] = [{policyId:'9001',flightId:'2002',productId:'2',premiumAmount:'20.00',status:'EXPIRED',termsSnapshot:{...products[1]},effectiveAt:'2025-12-01T00:00:00Z',expiresAt:'2025-12-05T00:00:00Z'}]
const claims: Claim[] = [{claimId:'3101',policyId:'9001',flightId:'2002',eventId:'8101',status:'REJECTED',reasonCode:'BELOW_THRESHOLD',payoutAmount:'0.00',currency:'CNY',paidAt:null}]
const appeals: Appeal[] = []
const logs: Record<string, Operation[]> = {}
const entries: Transaction[] = [{transactionId:'1',policyId:'9001',businessType:'PREMIUM',direction:'IN',amount:'20.00',currency:'CNY',occurredAt:'2025-12-01T12:00:00Z'}]
let wallet = 48000, reserve = 10002000
const idempotency = new Map<string, unknown>()
const cents = (amount: string) => Math.round(Number(amount)*100)
const currency = (amount: number) => (amount/100).toFixed(2)
function ensure<T>(value: T | undefined, message = '没有找到对应记录'): T { if (value === undefined) throw new Error(message); return value }
function page<T>(items: T[], params: URLSearchParams) {
  const pageSize = Number(params.get('pageSize') || 20), page = Number(params.get('page') || 1)
  return { items:items.slice((page-1)*pageSize,page*pageSize), total:items.length, page, pageSize }
}
function filterFlights(params: URLSearchParams) {
  const keys = ['carrierId','originAirportId','destinationAirportId','flightNumber','status','delayStatus','dataSource'] as const
  return previewFlights.filter(f => (!params.get('dateFrom') || f.flightDate >= params.get('dateFrom')!) &&
    (!params.get('dateTo') || f.flightDate < params.get('dateTo')!) &&
    keys.every(k => !params.get(k) || params.get(k)===f[k]))
    .sort((a,b)=>a.flightDate.localeCompare(b.flightDate)||Number(a.flightId)-Number(b.flightId))
}
function rate(list: Flight[], groupKey = ''): Rate {
  const valid=list.filter(f=>f.status==='ARRIVED'&&f.arrivalDelayMinutes!=null), delayed=valid.filter(f=>f.arrivalDelayMinutes!>=15)
  const e=valid.length, d=delayed.length
  return { groupKey, totalFlights:list.length, eligibleFlights:e, onTimeFlights:e-d, delayedFlights:d, cancelledFlights:list.filter(f=>f.status==='CANCELLED').length,
    divertedFlights:list.filter(f=>f.status==='DIVERTED').length, onTimeRate:e?(e-d)/e:null, delayRate:e?d/e:null,
    averageArrivalDelayMinutes:e?valid.reduce((sum,f)=>sum+Math.max(0,f.arrivalDelayMinutes!),0)/e:null, lowSample:e<30 }
}
function groupFlights(list: Flight[], key:(f:Flight)=>string) {
  const groups = new Map<string, Flight[]>()
  list.forEach(f=>{ const k=key(f); if(!groups.has(k))groups.set(k,[]); groups.get(k)!.push(f) })
  return [...groups].map(([k,v])=>rate(v,k))
}
function addEntry(policy: DemoPolicy, businessType: string, amount: string, claimId?: string) {
  entries.unshift({transactionId:String(entries.length+1),policyId:policy.policyId,claimId,businessType,direction:businessType==='PREMIUM'?'IN':'OUT',amount,currency:'CNY',occurredAt:now()})
}
function payClaim(claim: Claim) {
  if (claim.status !== 'APPROVED') return
  const amount = cents(claim.payoutAmount)
  if (reserve < amount) throw new Error('模拟准备金余额不足')
  reserve -= amount; wallet += amount
  addEntry(ensure(policies.find(p=>p.policyId===claim.policyId)), 'PAYOUT', claim.payoutAmount, claim.claimId)
  claim.status='PAID'; claim.paidAt=now()
}
function evaluate(policy: DemoPolicy, flight: Flight, eventId: string) {
  if (!['ARRIVED','CANCELLED','DIVERTED'].includes(flight.status)) return
  if (claims.some(c=>c.policyId===policy.policyId)) return
  const terms=policy.termsSnapshot
  let status='PENDING', reasonCode='MANUAL_REVIEW', amount='0.00'
  if(flight.status==='CANCELLED'){status='APPROVED';reasonCode='CANCELLATION';amount=terms.cancellationAmount}
  else if(flight.status==='ARRIVED'&&flight.arrivalDelayMinutes!=null){
    const qualifies=flight.arrivalDelayMinutes>=terms.delayThresholdMinutes
    status=qualifies?'APPROVED':'REJECTED';reasonCode=qualifies?'DELAY':'BELOW_THRESHOLD';amount=qualifies?terms.payoutAmount:'0.00'
  }
  const claim={claimId:String(3101+claims.length),policyId:policy.policyId,flightId:flight.flightId,eventId,status,reasonCode,payoutAmount:amount,currency:'CNY',paidAt:null}
  claims.unshift(claim); payClaim(claim)
}

export async function demoRequest(path: string, options?: RequestInit): Promise<unknown> {
  const url = new URL(path,'http://localhost'), p=url.searchParams, route=url.pathname, method=options?.method||'GET'
  const body=options?.body?JSON.parse(String(options.body)):{}
  const key=new Headers(options?.headers).get('Idempotency-Key')
  if(key && idempotency.has(key)) return structuredClone(idempotency.get(key))
  const parts=route.split('/').filter(Boolean)
  let result: unknown
  if(route==='/health') result={status:'UP',service:'本机演示'}
  else if(route==='/carriers') result=page(carriers.map(c=>({...c,carrierId:c.id,carrierCode:c.code})),p)
  else if(route==='/airports') result=page(airports.map(a=>({...a,airportId:a.id,airportCode:a.code})),p)
  else if(route==='/flights'&&method==='POST'){
    const ci=carriers.findIndex(a=>a.id===body.carrierId), oi=airports.findIndex(a=>a.id===body.originAirportId), di=airports.findIndex(a=>a.id===body.destinationAirportId)
    if(ci<0||oi<0||di<0||oi===di)throw new Error('请选择有效航司和不同的起降机场')
    const dep=new Date(body.scheduledDepartureAt),arr=new Date(body.scheduledArrivalAt)
    if(!Number.isFinite(dep.getTime())||!Number.isFinite(arr.getTime())||arr<=dep)throw new Error('请检查计划起降时刻')
    const local=(d:Date)=>new Intl.DateTimeFormat('en-CA',{timeZone:'America/New_York',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hourCycle:'h23'}).formatToParts(d)
    const from=Object.fromEntries(local(dep).map(p=>[p.type,p.value])),to=Object.fromEntries(local(arr).map(p=>[p.type,p.value])),day=from.year+'-'+from.month+'-'+from.day,hour=from.hour+':'+from.minute
    if(previewFlights.some(f=>f.flightDate===day&&f.carrierId===body.carrierId&&f.flightNumber===body.flightNumber&&f.originAirportId===body.originAirportId&&f.destinationAirportId===body.destinationAirportId&&f.scheduledDepartureHhmm===Number(hour.replace(':',''))))throw new Error('相同航班已经存在')
    const flight=buildFlight(String(Math.max(...previewFlights.filter(f=>Number(f.flightId)<2000).map(f=>Number(f.flightId)))+1),day,ci,String(body.flightNumber),oi,di,'SCHEDULED',null,hour)
    flight.scheduledDepartureAt=dep.toISOString();flight.scheduledArrivalAt=arr.toISOString();flight.scheduledArrivalHhmm=Number(to.hour+to.minute);previewFlights.push(flight);result=flight
  } else if(route==='/flights') result=page(filterFlights(p),p)
  else if(parts[0]==='flights'){
    const f=ensure(previewFlights.find(x=>x.flightId===parts[1]))
    if(parts[2]==='operations'){
      if(method==='PATCH'){
        if(f.version!==Number(body.version))throw new Error('航班版本已变化，请刷新')
        if(!['SCHEDULED','DEPARTED','ARRIVED','CANCELLED','DIVERTED'].includes(body.status))throw new Error('航班状态无效')
        const previousStatus=f.status
        const allowed=previousStatus==='SCHEDULED'?['DEPARTED','CANCELLED']:previousStatus==='DEPARTED'?['ARRIVED','DIVERTED']:['ARRIVED','CANCELLED','DIVERTED']
        if(!allowed.includes(body.status)||(['ARRIVED','CANCELLED','DIVERTED'].includes(previousStatus)&&!body.correctionReason))throw new Error('航班状态流转不合法，终态更正须提供依据')
        const occurred=String(body.occurredAt||now())
        f.status=body.status; f.version++; f.arrivalDelayMinutes=body.status==='ARRIVED'?(body.arrivalDelayMinutes??(f.scheduledArrivalAt?Math.trunc((Date.parse(occurred)-Date.parse(f.scheduledArrivalAt))/60000):null)):null
        if(f.status==='DEPARTED')f.actualDepartureAt=occurred
        if(f.status==='ARRIVED')f.actualArrivalAt=occurred
        f.departureDelayMinutes=body.departureDelayMinutes??null
        f.delayStatus=f.status==='ARRIVED'&&f.arrivalDelayMinutes!=null?(f.arrivalDelayMinutes>=15?'DELAYED':'ON_TIME'):'UNKNOWN'
        for(const k of ['actualDepartureAt','actualArrivalAt','carrierDelayMinutes','weatherDelayMinutes','nasDelayMinutes','securityDelayMinutes','lateAircraftDelayMinutes'] as const)
          if(k in body) Object.assign(f,{[k]:body[k]})
        const event:Operation={eventId:'81'+String(Object.values(logs).flat().length+2).padStart(2,'0'),version:f.version,previousStatus,status:f.status,occurredAt:occurred,operatorRef:'本机运控员',changeDetail:body}
        ;(logs[f.flightId]??=[]).unshift(event)
        policies.filter(x=>x.flightId===f.flightId&&x.status==='ACTIVE').forEach(x=>evaluate(x,f,event.eventId))
        result={event,claims:{pending:false}}
      }else result=page(logs[f.flightId]||[],p)
    }else result=f
  }
  else if(route==='/aircraft')result=page([],p)
  else if(route==='/internal/claim-events')result={pending:false,processed:0}
  else if(route==='/policy-demo'){
    result={ flights:previewFlights.filter(f=>Number(f.flightId)<2000&&f.status==='SCHEDULED').map(f=>({...f,flightNo:f.carrierCode+f.flightNumber,origin:f.originCode,destination:f.destinationCode,
      originName:airports.find(a=>a.id===f.originAirportId)?.name,destinationName:airports.find(a=>a.id===f.destinationAirportId)?.name,departure:f.scheduledDepartureLocal,arrival:String(f.scheduledArrivalHhmm).padStart(4,'0'),
      scheduledDepartureUtc:f.scheduledDepartureAt||new Date(f.flightDate+'T14:00:00Z').toISOString(),originTimeZone:'America/New_York'})),
      account:{name:'模拟旅客',balance:currency(wallet),reserve:currency(reserve),entries:entries.filter(e=>e.businessType==='PREMIUM').length}}
  } else if(route==='/insurance-products'&&method==='POST'){
    if(products.some(x=>x.productCode===body.productCode&&x.termsVersion===body.termsVersion))throw new Error('产品版本已经存在')
    const product={...body,productId:String(products.length+1),status:'DRAFT'};products.push(product);result=product
  } else if(parts[0]==='insurance-products'&&method==='PATCH'){
    const product=ensure(products.find(x=>x.productId===parts[1]))
    if(!((product.status==='DRAFT'&&body.status==='ACTIVE')||(product.status==='ACTIVE'&&body.status==='INACTIVE')))throw new Error('产品版本或状态不允许此操作')
    product.status=body.status;result=product
  } else if(route==='/insurance-products') result=page(products.filter(x=>p.get('includeInactive')==='true'||x.status==='ACTIVE'),p)
  else if(route==='/policies'&&method==='POST'){
    if(policies.some(x=>x.flightId===body.flightId))throw new Error('同一旅客同一航班只能购买一份保单')
    const f=ensure(previewFlights.find(x=>x.flightId===body.flightId&&x.status==='SCHEDULED'),'航班不可投保')
    const terms=ensure(products.find(x=>x.productId===body.productId&&x.status==='ACTIVE'),'产品已下架'), amount=cents(terms.premiumAmount)
    if(wallet<amount)throw new Error('模拟钱包余额不足')
    wallet-=amount;reserve+=amount
    const policy={policyId:String(9001+policies.length),flightId:f.flightId,productId:terms.productId,premiumAmount:terms.premiumAmount,status:'ACTIVE',termsSnapshot:{...terms},effectiveAt:now(),expiresAt:new Date(Date.parse(f.flightDate+'T14:00:00Z')+terms.coverageHours*3600000).toISOString()}
    policies.unshift(policy);addEntry(policy,'PREMIUM',terms.premiumAmount);result=policy
  }else if(route==='/policies')result=page(policies,p)
  else if(parts[0]==='policies')result=ensure(policies.find(x=>x.policyId===parts[1]))
  else if(route==='/policy-questions'){
    const policy=policies.find(x=>x.policyId===body.policyId), terms=policy?.termsSnapshot||products.find(x=>x.productId===body.productId)||products[1]
    const question=String(body.question||'')
    const matched=/延误|取消|赔|投保|保障|免责/.test(question)
    result={mode:matched?'CITED_EXTRACT':'NO_EVIDENCE',context:'本机演示 · 按模拟产品条款进行规则核对',answer:matched?`本方案到达延误达到 ${terms.delayThresholdMinutes} 分钟赔付 ${terms.payoutAmount} 元，取消赔付 ${terms.cancellationAmount} 元，两项互斥。计划起飞前 ${terms.cutoffMinutes} 分钟截止投保。`:'当前演示条款未覆盖这个问题。',citations:matched?[{id:terms.productCode+'-1',title:terms.productName+'模拟条款',article:'延误与取消责任',kind:'SIM',body:'按所选产品阈值计算，单保单仅赔付一次。',url:''}]:[]}
  }else if(route==='/claims') result=page(claims.filter(c=>(!p.get('status')||c.status===p.get('status'))&&(!p.get('policyId')||c.policyId===p.get('policyId'))),p)
  else if(parts[0]==='claims'){
    const claim=ensure(claims.find(c=>c.claimId===parts[1]))
    if(parts[2]==='appeals'&&method==='POST'){
      if(claim.status!=='REJECTED')throw new Error('仅拒赔案件可以申诉')
      if(appeals.some(a=>a.claimId===claim.claimId&&['SUBMITTED','REVIEWING'].includes(a.status)))throw new Error('该案件已有处理中申诉')
      if(!String(body.reason||'').trim())throw new Error('请填写申诉理由')
      const appeal={appealId:String(5101+appeals.length),claimId:claim.claimId,status:'SUBMITTED',reason:body.reason,evidenceRef:body.evidenceRef,submittedAt:now()}
      appeals.unshift(appeal);result=appeal
    }else if(method==='PATCH'){
      if(claim.status!=='PENDING')throw new Error('仅待核验案件可审核')
      if(body.decision==='APPROVED'){
        const policy=ensure(policies.find(x=>x.policyId===claim.policyId)), flight=ensure(previewFlights.find(x=>x.flightId===policy.flightId))
        if(flight.status!=='CANCELLED'&&!(flight.status==='ARRIVED'&&flight.arrivalDelayMinutes!=null&&flight.arrivalDelayMinutes>=policy.termsSnapshot.delayThresholdMinutes))throw new Error('当前航班事实不足以核准赔付')
        claim.status='APPROVED';claim.payoutAmount=flight.status==='CANCELLED'?policy.termsSnapshot.cancellationAmount:policy.termsSnapshot.payoutAmount;payClaim(claim)
      }else claim.status='REJECTED'
      result=claim
    }else result=claim
  }else if(route==='/appeals') result=page(appeals.filter(a=>!p.get('status')||a.status===p.get('status')),p)
  else if(parts[0]==='appeals'&&method==='PATCH'){
    const a=ensure(appeals.find(x=>x.appealId===parts[1])), next=String(body.status)
    if(!(a.status==='SUBMITTED'&&next==='REVIEWING')&&!(a.status==='REVIEWING'&&['ACCEPTED','REJECTED'].includes(next)))throw new Error('申诉状态已变化')
    a.status=next;a.reviewNote=body.reviewNote
    if(next==='ACCEPTED')ensure(claims.find(x=>x.claimId===a.claimId)).status='PENDING'
    result=a
  }else if(parts[0]==='wallets')result={walletId:'1',balanceAmount:currency(wallet),currency:'CNY'}
  else if(route==='/reserves')result=page([{reserveId:'1',currency:'CNY',balanceAmount:currency(reserve)}],p)
  else if(route==='/fund-transactions'||route==='/finance/reconciliation'){
    const isWallet=!!p.get('walletId')
    const all=entries.filter(e=>(!p.get('from')||e.occurredAt>=p.get('from')!)&&(!p.get('to')||e.occurredAt<p.get('to')!))
      .map(e=>({...e,direction:isWallet?(e.direction==='IN'?'OUT':'IN'):e.direction}))
    if(route==='/fund-transactions')result=page(all.filter(e=>!p.get('businessType')||e.businessType===p.get('businessType')),p)
    else{
      const income=all.filter(e=>e.direction==='IN').reduce((s,e)=>s+cents(e.amount),0), expense=all.filter(e=>e.direction==='OUT').reduce((s,e)=>s+cents(e.amount),0)
      const closing=isWallet?wallet:reserve, opening=closing-income+expense
      result={opening:currency(opening),income:currency(income),expense:currency(expense),expected:currency(closing),closing:currency(closing),difference:'0.00',currency:'CNY'}
    }
  }else if(parts[0]==='analytics'){
    // 统计只对固定的模拟历史日期样本进行演示，不将其标为真实 BTS 数据。
    const list=filterFlights(p).filter(f=>Number(f.flightId)>=2000)
    if(parts[1]==='on-time-rates')result={items:groupFlights(list,f=>p.get('groupBy')==='DAY'?f.flightDate:p.get('groupBy')==='MONTH'?f.flightDate.slice(0,7):f.carrierCode)}
    else if(parts[1]==='route-delay-rates'){
      const groups=groupFlights(list,f=>f.originCode+' → '+f.destinationCode)
      result={items:groups.map(x=>({...x,route:x.groupKey})).sort((a,b)=>(b.delayRate||0)-(a.delayRate||0))}
    }else if(parts[1]==='severe-weather-routes'){
      const threshold=Number(p.get('weatherThresholdMinutes')||120)
      const groups=new Map<string,Flight[]>()
      list.filter(f=>f.status==='ARRIVED'&&f.arrivalDelayMinutes!=null).forEach(f=>{const r=f.originCode+' → '+f.destinationCode;groups.set(r,[...(groups.get(r)||[]),f])})
      result={items:[...groups].map(([route,flights])=>{const known=flights.filter(f=>f.arrivalDelayMinutes!<15||f.weatherDelayMinutes!=null), severe=known.filter(f=>(f.weatherDelayMinutes||0)>threshold).length
        return {route,eligibleFlights:flights.length,weatherKnownFlights:known.length,severeWeatherFlights:severe,severeWeatherDelayRate:known.length?severe/known.length:null,weatherCoverageRate:known.length/flights.length}
      }).sort((a,b)=>(b.severeWeatherDelayRate||0)-(a.severeWeatherDelayRate||0)).slice(0,10)}
    }else if(parts[1]==='route-risk')result={...rate(list),averageDelayedFlightMinutes:null,weatherDelayRate:null}
    else if(parts[1]==='delay-causes'){
      const delayed=list.filter(f=>f.status==='ARRIVED'&&(f.arrivalDelayMinutes||0)>=15)
      const fields=['carrierDelayMinutes','weatherDelayMinutes','nasDelayMinutes','securityDelayMinutes','lateAircraftDelayMinutes'] as const
      const sums=fields.map(k=>delayed.reduce((s,f)=>s+(f[k]||0),0)), total=sums.reduce((a,b)=>a+b,0)
      result={items:['CARRIER','WEATHER','NAS','SECURITY','LATE_AIRCRAFT'].map((causeType,i)=>({causeType,causeMinutes:sums[i],causeShare:total?sums[i]/total:null})),causeCoverageRate:delayed.length?1:null,causeKnownFlights:delayed.length,delayedFlights:delayed.length}
    }else if(parts[1]==='agent'){
      const text=String(body.question||'')
      const samples=groupFlights(previewFlights.filter(f=>Number(f.flightId)>=2000),f=>f.carrierCode)
      result=/航班|航司|延误|准点/.test(text)?{status:'SUCCESS',answer:'本机演示：下表为固定模拟历史样本的航司准点率。',rows:samples.map(s=>({航司:s.groupKey,有效航班:s.eligibleFlights,准点率:s.onTimeRate==null?'—':(s.onTimeRate*100).toFixed(1)+'%'}))}:{status:'NEED_CLARIFICATION',answer:'请提出关于航班、航司或延误的具体统计问题。'}
    }else if(parts[1]==='settlement-ratios'){
      const period=entries.filter(e=>e.occurredAt.slice(0,10)>=(p.get('dateFrom')||'')&&e.occurredAt.slice(0,10)<(p.get('dateTo')||'9999-12-31'))
      const premium=period.filter(e=>e.businessType==='PREMIUM'), payout=period.filter(e=>e.businessType==='PAYOUT')
      const premiumTotal=premium.reduce((s,e)=>s+cents(e.amount),0), payoutTotal=payout.reduce((s,e)=>s+cents(e.amount),0)
      result={items:[{groupKey:p.get('dateFrom')||'当前区间',premiumCount:premium.length,premiumAmount:currency(premiumTotal),payoutCount:payout.length,payoutAmount:currency(payoutTotal),cashPayoutRatio:premiumTotal?payoutTotal/premiumTotal:null,currency:'CNY',dataSource:'SIMULATED'}]}
    }
  }
  if(result===undefined)throw new Error('本机演示暂不支持该请求')
  if(key)idempotency.set(key,result)
  return structuredClone(result)
}
