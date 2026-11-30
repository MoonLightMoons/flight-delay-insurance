interface ApiResponse<T> {
  code: number
  message: string
  data: T
}

export async function request<T>(path: string, options?: RequestInit): Promise<T> {
  const response = await fetch('/api' + path, options)
  const contentType = response.headers.get('content-type') ?? ''

  if (!contentType.includes('application/json')) {
    throw new Error('HTTP ' + response.status)
  }

  const result: ApiResponse<T> = await response.json()
  if (!response.ok || result.code !== 0) {
    throw new Error(result.message || 'HTTP ' + response.status)
  }

  return result.data
}
