import { computed, ref } from 'vue'
import { demoMode } from './demo'

export type Role = 'PASSENGER' | 'OPERATIONS' | 'INSURER'
export type Actor = {userId:string;role:Role;passengerId:string|null;walletId:string|null}
export type LoginResult = {accessToken:string;expiresIn:number;user:Actor}
export const roleNames:Record<Role,string>={PASSENGER:'旅客',OPERATIONS:'航司运控员',INSURER:'保险管理员'}
const storageKey='flight-business-session'
function readStored():{token:string;expires:number}|null{
  try{
    const stored=JSON.parse(sessionStorage.getItem(storageKey)||'null')
    if(!stored||typeof stored.token!=='string'||typeof stored.expires!=='number'||stored.expires<=Date.now())return null
    return stored
  }catch{return null}
}
const stored=readStored()
export const token=ref(stored?.token||'')
export const actor=ref<Actor>()
export const authMode=ref<'checking'|'business'|'legacy'|'demo'>(demoMode?'demo':'checking')
export const isBusiness=computed(()=>authMode.value==='business')
export const isPassenger=computed(()=>isBusiness.value?actor.value?.role==='PASSENGER':true)
export const isOperator=computed(()=>isBusiness.value?actor.value?.role==='OPERATIONS':demoMode)
export const isAdmin=computed(()=>isBusiness.value?actor.value?.role==='INSURER':true)
let legacyData:unknown
export function saveLegacyPreview(value:unknown){legacyData=value}
export function takeLegacyPreview<T>():T|undefined{const value=legacyData as T|undefined;legacyData=undefined;return value}
export function acceptSession(result:LoginResult){
  token.value=result.accessToken;actor.value=result.user
  sessionStorage.setItem(storageKey,JSON.stringify({token:result.accessToken,expires:Date.now()+result.expiresIn*1000}))
}
export function clearSession(){
  token.value='';actor.value=undefined;sessionStorage.removeItem(storageKey)
}
