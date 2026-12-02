/*
 * 서버 공통 호출(BE1 FE 연동 안내 11-03 1장). 모든 API가 같은 응답 모양을 쓴다:
 * 성공 { success: true, data, warnings, meta } · 실패 { success: false, error: { code, message, fieldErrors, retryable, details }, meta }.
 * access 토큰은 메모리에만 둔다(localStorage 금지). refresh는 HttpOnly 쿠키라 credentials: 'include'로 보낸다
 */
export const API_BASE = (import.meta.env?.VITE_API_BASE_URL || '/api/v1').replace(/\/$/, '')

/**
 * 실행 모드(11-06): 시연용과 서버용을 완전히 나눈다.
 * 시연 모드 = npm run dev:demo(--mode demo) · 공유용 빌드(--mode share): 서버를 부르지 않고 가짜 데이터만. 시연 입구(역할별로 둘러보기 · 예시 값 · DevBar · ?dev=)가 열린다.
 * 서버 모드 = npm run dev · 배포 빌드: 늘 실제 서버. 시연 입구는 닫힌다
 */
export const DEMO_MODE = import.meta.env?.MODE === 'demo' || import.meta.env?.MODE === 'share'
export const USE_SERVER = !DEMO_MODE

/**
 * 데이터 통로(11-11): 화면 코드는 하나, 시연은 이 자리에 가짜 서버(같은 응답 모양)를 넣는다(main.tsx).
 * 서버 모드는 늘 진짜 fetch
 */
let defaultFetcher: typeof fetch = (...args) => fetch(...args)
export function setDefaultFetcher(fetcher: typeof fetch) { defaultFetcher = fetcher }

let accessToken: string | null = null
export const getAccessToken = () => accessToken
export const setAccessToken = (token: string | null) => { accessToken = token }

export type ApiWarning = { code: string; message: string }
export type FieldError = { field: string; reason: string }

export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly fieldErrors: FieldError[]
  readonly retryable: boolean
  readonly details: Record<string, unknown>
  /** 429 · 503의 Retry-After(초) */
  readonly retryAfter: number | null
  readonly requestId: string | null
  constructor(status: number, code: string, message: string, extra: Partial<Pick<ApiError, 'fieldErrors' | 'retryable' | 'details' | 'retryAfter' | 'requestId'>> = {}) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.fieldErrors = extra.fieldErrors ?? []
    this.retryable = extra.retryable ?? false
    this.details = extra.details ?? {}
    this.retryAfter = extra.retryAfter ?? null
    this.requestId = extra.requestId ?? null
  }
}

/** 같은 시도(재시도 포함)는 같은 키를 쓴다. 입력을 바꿔 다시 보낼 때만 새로 만든다 */
export const newIdempotencyKey = () => crypto.randomUUID()

// 세션이 끝났을 때(refresh까지 실패) 화면이 할 일. AppLayout이 로그아웃 처리로 채운다
let sessionExpired: (() => void) | null = null
export const onSessionExpired = (handler: (() => void) | null) => { sessionExpired = handler }

/**
 * access 토큰 다시 받기(본문 없이 refresh 쿠키만 보낸다). 세션이 없으면 null.
 * 11-13 BE1 유예: 마지막 갱신 뒤 20초 안에 직전 refresh 쿠키가 다시 오면 서버가 같은 refresh 쿠키와 새 access를 준다.
 * 그래서 여러 탭이 동시에 갱신해도 로그아웃되지 않고(탭끼리 맞추지 않음), 응답을 못 받은 갱신은 한 번 다시 보내도 안전하다.
 * 한 탭 안에서는 여전히 한 번만 보내고 나머지는 같은 결과를 기다린다(single-flight, 서버 부담을 줄이려고)
 */
const REFRESH_RETRY_DELAY_MS = 1000
let refreshing: Promise<string | null> | null = null
export function refreshAccessToken(): Promise<string | null> {
  refreshing ??= (async () => {
    try {
      const send = () => api<{ accessToken: string }>('POST', '/auth/token/refresh', { retryExpired: false })
      // 연결 끊김(응답 유실)만 1초 뒤 한 번 더. 서버가 이미 바꿨더라도 유예 안이라 같은 쿠키를 다시 받는다. 503 등은 그대로 '다시 시도'로
      const { data } = await send().catch(async (error: unknown) => {
        if (!(error instanceof ApiError) || error.status !== 0) throw error
        await new Promise(resolve => setTimeout(resolve, REFRESH_RETRY_DELAY_MS))
        return send()
      })
      accessToken = data.accessToken
      return accessToken
    } catch (error) {
      // 세션이 끝난 401만 토큰을 지운다. 503 · 연결 끊김은 지금 토큰을 그대로 둬서, 서버가 돌아온 뒤 다시 시도할 때 인증이 빠지지 않게 한다(11-13)
      if (error instanceof ApiError && error.status === 401) { accessToken = null; return null }
      throw error
    } finally {
      refreshing = null
    }
  })()
  return refreshing
}

// retryExpired: access 토큰이 만료(401 TOKEN_EXPIRED)되면 한 번 다시 받아 같은 요청을 다시 보낸다
type Options = { body?: unknown; idempotencyKey?: string; signal?: AbortSignal; fetcher?: typeof fetch; retryExpired?: boolean }

export async function api<T>(method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE', path: string, options: Options = {}): Promise<{ data: T; warnings: ApiWarning[] }> {
  const { body, idempotencyKey, signal, fetcher = defaultFetcher, retryExpired = true } = options
  const headers: Record<string, string> = { Accept: 'application/json' }
  // 파일 올리기(FormData)는 Content-Type(경계값 포함)을 브라우저가 만든다. 직접 넣지 않는다
  const form = typeof FormData !== 'undefined' && body instanceof FormData
  if (body !== undefined && !form) headers['Content-Type'] = 'application/json'
  if (accessToken) headers.Authorization = `Bearer ${accessToken}`
  if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey
  let response: Response
  try {
    response = await fetcher(`${API_BASE}${path}`, { method, credentials: 'include', headers, signal, body: body === undefined ? undefined : form ? body as FormData : JSON.stringify(body) })
  } catch (error) {
    if ((error as Error)?.name === 'AbortError') throw error
    throw new ApiError(0, 'NETWORK_ERROR', '서버에 연결하지 못했습니다. 잠시 후 다시 시도해 주십시오.', { retryable: true })
  }
  // 본문 없는 성공(204, 예: 로그아웃)
  if (response.status === 204) return { data: undefined as T, warnings: [] }
  // 본문을 받다가 연결이 끊기면(TypeError) 연결 끊김과 같게 본다(11-13: 그래야 refresh가 한 번 더 시도한다). JSON이 아닌 본문은 예전처럼 null
  const json = await response.json().catch((error: unknown) => {
    if ((error as Error)?.name === 'AbortError') throw error
    if (error instanceof TypeError) throw new ApiError(0, 'NETWORK_ERROR', '서버에 연결하지 못했습니다. 잠시 후 다시 시도해 주십시오.', { retryable: true })
    return null
  })
  const requestId = json?.meta?.requestId ?? response.headers.get('X-Request-Id')
  if (response.ok && json?.success === true) return { data: json.data as T, warnings: json.warnings ?? [] }
  const error = json?.error
  // refresh가 401일 때만 로그아웃한다. 503 · 연결 끊김은 refresh의 오류를 그대로 던져 화면이 '다시 시도'를 보이게 한다(11-13)
  if (response.status === 401 && error?.code === 'TOKEN_EXPIRED' && retryExpired) {
    if (await refreshAccessToken()) return api<T>(method, path, { ...options, retryExpired: false })
    sessionExpired?.()
  }
  const retryAfter = Number(response.headers.get('Retry-After'))
  throw new ApiError(response.status, error?.code ?? 'UNKNOWN', error?.message ?? '요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주십시오.', {
    fieldErrors: error?.fieldErrors, retryable: error?.retryable, details: error?.details, requestId,
    retryAfter: Number.isFinite(retryAfter) && retryAfter > 0 ? retryAfter : null,
  })
}

/** Authenticated document content uses a binary success body and the normal JSON error envelope. */
export async function apiBlob(path: string, options: Pick<Options, 'signal' | 'fetcher' | 'retryExpired'> = {}): Promise<Blob> {
  const { signal, fetcher = defaultFetcher, retryExpired = true } = options
  let response: Response
  try { response = await fetcher(`${API_BASE}${path}`, { credentials: 'include', signal, headers: { Accept: 'application/pdf,image/png,image/jpeg,application/octet-stream,application/json', ...(accessToken ? { Authorization: `Bearer ${accessToken}` } : {}) } }) }
  catch (error) {
    if ((error as Error)?.name === 'AbortError') throw error
    throw new ApiError(0, 'NETWORK_ERROR', '파일에 연결하지 못했습니다.', { retryable: true })
  }
  if (response.ok) return response.blob()
  const json = await response.json().catch(() => null)
  const error = json?.error
  if (response.status === 401 && error?.code === 'TOKEN_EXPIRED' && retryExpired) {
    if (await refreshAccessToken()) return apiBlob(path, { ...options, retryExpired: false })
    sessionExpired?.()
  }
  throw new ApiError(response.status, error?.code ?? 'UNKNOWN', error?.message ?? '파일을 열지 못했습니다.', { details: error?.details, fieldErrors: error?.fieldErrors, requestId: json?.meta?.requestId ?? response.headers.get('X-Request-Id') })
}

/** POST SSE shares the JSON client's base URL, session and single-flight refresh.
 * Only an explicit authentication rejection may be retried, before the stream opens.
 * A dropped/failed stream must be recovered through conversation history, never resent here.
 */
export async function apiEventStream(path: string, body: unknown, options: Pick<Options, 'signal' | 'fetcher' | 'retryExpired'> = {}): Promise<Response> {
  const { signal, fetcher = fetch, retryExpired = true } = options
  let response: Response
  try {
    response = await fetcher(`${API_BASE}${path}`, {
      method: 'POST', credentials: 'include', signal,
      headers: { Accept: 'text/event-stream', 'Content-Type': 'application/json', ...(accessToken ? { Authorization: `Bearer ${accessToken}` } : {}) },
      body: JSON.stringify(body),
    })
  } catch (error) {
    if ((error as Error)?.name === 'AbortError') throw error
    throw new ApiError(0, 'NETWORK_ERROR', '대화 연결을 확인해 주세요.')
  }
  if (response.ok && response.headers.get('Content-Type')?.toLowerCase().includes('text/event-stream') && response.body) return response
  const json = await response.json().catch(() => null)
  const error = json?.error
  if (response.status === 401 && error?.code === 'TOKEN_EXPIRED' && retryExpired) {
    if (await refreshAccessToken()) {
      signal?.throwIfAborted()
      return apiEventStream(path, body, { ...options, retryExpired: false })
    }
    sessionExpired?.()
  }
  throw new ApiError(response.status, error?.code ?? 'INVALID_STREAM', error?.message ?? '답변 상태를 확인해 주세요.', {
    fieldErrors: error?.fieldErrors, details: error?.details, retryable: error?.retryable,
    requestId: json?.meta?.requestId ?? response.headers.get('X-Request-Id'),
  })
}
