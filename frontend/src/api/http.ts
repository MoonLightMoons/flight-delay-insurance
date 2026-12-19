import { demoMode, demoRequest } from './demo'
import { token, clearSession } from './session'

interface ApiResponse<T> {
  code: number
  message: string
  data: T
}
export class ApiError extends Error {
  constructor(public status:number,message:string){super(message);this.name='ApiError'}
}

export async function request<T>(path: string, options?: RequestInit): Promise<T> {
  if (demoMode) return await demoRequest(path, options) as T
  const headers=new Headers(options?.headers)
  if(token.value&&path!=='/auth/login')headers.set('Authorization','Bearer '+token.value)
  const response = await fetch('/api' + path, {...options,headers,cache:'no-store'})
  if(response.status===401)clearSession()
  const contentType = response.headers.get('content-type') ?? ''

  if (!contentType.includes('application/json')) {
    throw new ApiError(response.status,'HTTP ' + response.status)
  }

  const result: ApiResponse<T> = await response.json()
  if (!response.ok || result.code !== 0) {
    throw new ApiError(response.status,result.message || 'HTTP ' + response.status)
  }

  return result.data
}
