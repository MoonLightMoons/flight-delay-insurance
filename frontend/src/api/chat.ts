import { clearSession, token } from './session'
import { ApiError } from './http'
import type { AgentReply } from './business'

export type ChatReply = AgentReply & {
  mode?: string
  claimRecord?: string
  trials?: { arrivalDelayMinutes:number; direction:string; payoutAmount:string }[]
  citations?: { id:string; title:string; article:string; body:string; url?:string; kind:string }[]
}
type Packet = {
  phase?:string; tool?:string; ms?:number; rowCount?:number; citations?:number; errorType?:string
  parameters?:Record<string,string>; truncated?:boolean; delta?:string
  error?:string; status?:number; result?:ChatReply; previous?:string
}

export async function converse(body:object, signal:AbortSignal, receive:(event:Packet)=>void) {
  const response = await fetch('/api/ai/chat', {
    method:'POST', signal, cache:'no-store',
    headers:{'Content-Type':'application/json', Authorization:'Bearer '+token.value},
    body:JSON.stringify(body)
  })
  if(response.status===401) clearSession()
  if(!response.ok || !response.body || !response.headers.get('content-type')?.includes('text/event-stream')) {
    const data = await response.json().catch(()=>null)
    throw new ApiError(response.status, data?.message || '对话服务不可用，请检查后端版本和网络')
  }
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader()
  let pending = ''
  try {
    while(true) {
      const part = await reader.read()
      if(part.done) throw new Error('响应中断，请重新发送问题')
      pending += part.value
      const events = pending.split(/\r?\n\r?\n/)
      pending = events.pop() || ''
      for(const event of events) {
        if(!event.startsWith('data:')) continue
        const packet:Packet = JSON.parse(event.slice(5))
        if(packet.error) throw new ApiError(packet.status || 500, packet.error)
        if(packet.result) return { reply:packet.result, previous:packet.previous }
        receive(packet)
      }
    }
  } finally { await reader.cancel().catch(()=>{}) }
}
