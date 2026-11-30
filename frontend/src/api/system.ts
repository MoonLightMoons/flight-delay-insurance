import { request } from './http'

export interface HealthStatus {
  service: string
  status: string
}

export function getHealth() {
  return request<HealthStatus>('/health')
}
