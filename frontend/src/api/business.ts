import { request } from './http'

export type Page<T> = { items: T[]; total: number; page: number; pageSize: number }
export type Lookup = { id: string; code: string; name?: string }
export type Flight = {
  flightId: string; flightDate: string; carrierId: string; carrierCode: string; flightNumber: string
  originAirportId: string; originCode: string; destinationAirportId: string; destinationCode: string
  scheduledDepartureAt: string | null; scheduledArrivalAt: string | null
  scheduledDepartureLocal?: string; scheduledDepartureHhmm?: number; scheduledArrivalHhmm?: number
  originTimeZone?: string|null; destinationTimeZone?: string|null
  actualDepartureAt: string | null; actualArrivalAt: string | null
  departureDelayMinutes?: number | null; arrivalDelayMinutes: number | null
  status: string; delayStatus: string; dataSource: string; version: number
  carrierDelayMinutes?: number | null; weatherDelayMinutes?: number | null; nasDelayMinutes?: number | null
  securityDelayMinutes?: number | null; lateAircraftDelayMinutes?: number | null
}
export type Operation = { eventId: string; version: number; previousStatus: string; status: string; occurredAt: string; operatorRef?: string; changeDetail?: unknown }
export type Claim = { claimId: string; policyId: string; eventId: string; status: string; reasonCode: string; payoutAmount: string; currency: string; paidAt?: string | null; flightId?: string; newerEvent?:boolean|number; latestVersion?:number; version?:number; flightStatus?:string; arrivalDelayMinutes?:number|string|null; termsVersion?:string; delayThresholdMinutes?:string|number }
export type Appeal = { appealId: string; claimId: string; status: string; reason: string; evidenceRef?: string; reviewNote?: string; submittedAt?: string }
export type Account = { walletId?: string; reserveId?: string; balanceAmount: string; currency: string }
export type Transaction = { transactionId: string; policyId: string; claimId?: string; businessType: string; direction: string; amount: string; currency: string; occurredAt: string }
export type Reconciliation = { openingSource?:'DERIVED'|'SNAPSHOT'|'MISSING'; closingSource?:'LIVE'|'DERIVED'|'SNAPSHOT'|'MISSING'; openingAnchor?:string; closingAnchor?:string; opening: string | null; income: string; expense: string; expected: string | null; closing: string | null; difference: string | null; currency: string }
export type Rate = { groupKey?: string; group?: string; carrierCode?: string; date?: string; period?:string; route?: string; originCode?: string; destinationCode?: string; totalFlights: number; eligibleFlights: number; onTimeFlights: number; delayedFlights: number; cancelledFlights: number; divertedFlights: number; onTimeRate: number | null; delayRate: number | null; averageArrivalDelayMinutes: number | null; lowSample?: boolean }
export type Cause = { causeType: string; causeMinutes: number; causeShare: number | null }
export type CauseReport = { items?: Cause[]; causes?: Cause[]; causeCoverageRate: number | null; causeKnownFlights: number; delayedFlights: number }
export type AgentResult = { tool: string; dataAsOf: string; rowCount: number; truncated?: boolean; warnings: string[]; rows: Record<string, unknown>[]; columns: { key: string; label: string; type: string; unit: string }[]; parameters?: Record<string, string> }
export type AgentChart = { range?: string; type: 'BAR' | 'LINE' | 'PIE' | 'TABLE'; title?: string; categoryKey?: string; valueKey?: string; unit?: string; note?: string; rowCount?: number; series?: { label: string; value: number | null }[] }
export type AgentReply = { status: string; answer?: string; message?: string; clarification?: string; tool?: string; rows?: Record<string, unknown>[]; data?: unknown; chart?: AgentChart; charts?: AgentChart[]; results?: AgentResult[]; facts?: string[]; warnings?: string[]; model?: string; dataAsOf?: string; rowCount?: number; latencyMs?: number; toolCalls?: { tool: string; rowCount?: number; truncated?: boolean; ms?: number; error?: string; errorType?: string }[] }

export const query = (path: string, params: Record<string, string | number | undefined> = {}) => {
  const search = new URLSearchParams()
  Object.entries(params).forEach(([key, value]) => { if ((value !== ''||key==='cursor') && value !== undefined) search.set(key, String(value)) })
  return path + (search.size ? '?' + search : '')
}
export const get = <T>(path: string, params?: Record<string, string | number | undefined>) => request<T>(query(path, params))
export const write = <T>(path: string, method: 'POST' | 'PATCH', body: unknown, key?: string) =>
  request<T>(path, { method, headers: { 'Content-Type': 'application/json', ...(key ? { 'Idempotency-Key': key } : {}) }, body: JSON.stringify(body) })

export const labels: Record<string, string> = {
  SCHEDULED: '计划中', DEPARTED: '已起飞', ARRIVED: '已到达', CANCELLED: '已取消', DIVERTED: '已改降',
  ON_TIME: '准点', DELAYED: '延误', UNKNOWN: '待确定', BTS: 'BTS 历史', SIMULATED: '模拟航班',
  ACTIVE: '已生效', INACTIVE:'已下架', DRAFT:'草稿', EXPIRED: '已到期', PAID: '已赔付', APPROVED: '待付款', REJECTED: '已拒赔', PENDING: '待核验',
  SUBMITTED: '待受理', REVIEWING: '审核中', ACCEPTED: '已受理', PREMIUM: '保费', PAYOUT: '赔款', IN: '收入', OUT: '支出',
  CARRIER: '航司原因', WEATHER: '天气原因', NAS: '空管系统', SECURITY: '安检原因', LATE_AIRCRAFT: '前序飞机',
  BELOW_THRESHOLD: '未达到赔付门槛', DELAY: '符合延误责任', CANCELLATION: '航班取消', MANUAL_REVIEW: '需要人工核验'
}
export const label = (value?: string | null) => value ? labels[value] ?? value : '—'
export const percent = (value?: number | null) => value == null ? '—' : (value * 100).toFixed(1) + '%'
export const number = (value?: number | null) => value == null ? '—' : value.toLocaleString('zh-CN')
export const money = (value?: string | null) => value == null ? '—' : '¥' + value
export const minutes = (value?: number | null) => value == null ? '—' : value > 0 ? '+' + value + ' 分钟' : value + ' 分钟'
export const time = (value?: string | null) => value ? value.replace('T', ' ').replace(/Z$/, ' UTC').replace(/\.\d+/, '') : '—'
export const dateOffset = (days = 0) => new Date(Date.now() + days * 86400000).toISOString().slice(0, 10)
export function localToUtc(local:string,zone?:string|null):string|undefined{
  if(!zone)return
  const value=local.replace(' ','T').slice(0,16),guess=Date.parse(value+':00Z')
  if(!Number.isFinite(guess))return
  try{
    const fmt=new Intl.DateTimeFormat('en-CA',{timeZone:zone,year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hourCycle:'h23'})
    const wall=(ms:number)=>{
      const parts=Object.fromEntries(fmt.formatToParts(new Date(ms)).map(p=>[p.type,p.value]))
      return parts.year+'-'+parts.month+'-'+parts.day+'T'+parts.hour+':'+parts.minute
    }
    const offsets=new Set([-86400000,0,86400000].map(delta=>Date.parse(wall(guess+delta)+':00Z')-(guess+delta)))
    const candidates=[...offsets].map(offset=>guess-offset).filter(ms=>wall(ms)===value)
    if(candidates.length===1)return new Date(candidates[0]).toISOString()
  }catch{return}
}
export function localClock(value?:string|null,zone?:string|null){
  if(!value||!zone)return '—'
  try{return new Intl.DateTimeFormat('zh-CN',{timeZone:zone,hour:'2-digit',minute:'2-digit',hourCycle:'h23'}).format(new Date(value))}catch{return '—'}
}
