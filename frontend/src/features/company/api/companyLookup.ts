import { COMPANY_DOMAINS } from '../data/company'
export const LOOKUP_FIELDS = ['name', 'region', 'industry', 'technology', 'founded'] as const
export type LookupField = typeof LOOKUP_FIELDS[number]
export type CompanyFact = { value: string | number; source: string; checkedAt: string; validUntil?: string }
export type CompanyLookup = { businessNumber: string; fields: Partial<Record<LookupField, CompanyFact>> }
export type LookupResult = { kind: 'found' | 'empty'; data: CompanyLookup } | { kind: 'unavailable' }
const object = (value: unknown): value is Record<string, unknown> => !!value && typeof value === 'object' && !Array.isArray(value)
export function readCompanyLookup(value: unknown, businessNumber: string, now = new Date()): CompanyLookup | undefined {
  if (!object(value) || value.businessNumber !== businessNumber || !object(value.fields) || !/^\d{10}$/.test(businessNumber)) return undefined
  const fields: CompanyLookup['fields'] = {}
  for (const field of LOOKUP_FIELDS) {
    const fact = value.fields[field]
    if (!object(fact) || (fact.status !== undefined && fact.status !== 'available') || typeof fact.source !== 'string' || !fact.source.trim() || typeof fact.checkedAt !== 'string' || !Number.isFinite(Date.parse(fact.checkedAt)) || Date.parse(fact.checkedAt) > now.getTime() + 86400000) continue
    if (fact.validUntil !== undefined && (typeof fact.validUntil !== 'string' || !Number.isFinite(Date.parse(fact.validUntil)) || fact.validUntil.slice(0, 10) < now.toISOString().slice(0, 10))) continue
    if (typeof fact.value !== 'string' && typeof fact.value !== 'number') continue
    if (field === 'founded' ? !Number.isInteger(Number(fact.value)) || Number(fact.value) < 1900 || Number(fact.value) > now.getFullYear() : typeof fact.value !== 'string' || !fact.value.trim()) continue
    fields[field] = { value: typeof fact.value === 'string' ? fact.value.trim().slice(0, 500) : fact.value, source: fact.source.trim().slice(0, 120), checkedAt: fact.checkedAt, ...(typeof fact.validUntil === 'string' ? { validUntil: fact.validUntil } : {}) }
  }
  return { businessNumber, fields }
}
export async function lookupCompany(businessNumber: string, options: { fetcher?: typeof fetch; signal?: AbortSignal; timeoutMs?: number } = {}): Promise<LookupResult> {
  if (!/^\d{10}$/.test(businessNumber)) return { kind: 'unavailable' }
  const controller = new AbortController(), abort = () => controller.abort()
  options.signal?.addEventListener('abort', abort, { once: true })
  if (options.signal?.aborted) controller.abort()
  const timeout = setTimeout(abort, options.timeoutMs ?? 10000)
  try {
    const response = await (options.fetcher ?? fetch)('/api/company-lookup', { method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json' }, credentials: 'same-origin', cache: 'no-store', body: JSON.stringify({ businessNumber, fields: LOOKUP_FIELDS }), signal: controller.signal })
    if (!response.ok) return { kind: 'unavailable' }
    const data = readCompanyLookup(await response.json(), businessNumber)
    return data ? { kind: Object.keys(data.fields).length ? 'found' : 'empty', data } : { kind: 'unavailable' }
  } catch { return { kind: 'unavailable' } }
  finally { clearTimeout(timeout); options.signal?.removeEventListener('abort', abort) }
}

/*
 * 가입 전 사업자 확인(API 6.3 POST /auth/business-lookups, 시연용 흉내).
 * 기업 이메일 인증을 마친 뒤에만 부른다(기업 열거 방지). 돌려주는 것은 사업자 상태 · 가린 회사명 · 예상 경로뿐이고,
 * 자동 확인 결과(관리자가 되는지)는 가입 응답에서만 알 수 있다. 공개 회사 정보는 가입 뒤 프로필 자동 구축(6.10)으로 채운다
 */
export type BusinessStatus = 'ACTIVE' | 'SUSPENDED' | 'CLOSED' | 'UNKNOWN'
/** 신규 회사 / 가입 승인(관리자 있음) / 관리자 확인(가입한 회사지만 확인된 관리자 없음) */
export type ExpectedPath = 'NEW_COMPANY' | 'JOIN_APPROVAL' | 'ADMIN_VERIFICATION'
export type BusinessLookup = {
  businessStatus: BusinessStatus
  existingCompany: boolean
  maskedCompanyName: string | null
  adminStatus: 'CONFIRMED_ADMIN_EXISTS' | 'NO_CONFIRMED_ADMIN' | null
  interestIndustriesRequired: boolean
  expectedPath: ExpectedPath
}
// error: 서버가 거절한 경우(회사명 불일치 · 이메일 인증 만료 등). message는 서버 문장 그대로, field는 고칠 칸
export type BusinessLookupResult = { kind: 'ok'; data: BusinessLookup } | { kind: 'failed'; code: 'BUSINESS_STATUS_LOOKUP_FAILED' } | { kind: 'error'; code: string; message: string; field?: 'company' | 'email' }

/** 사이42에 이미 가입한 회사(시연용). 관리자가 있는지는 COMPANY_DOMAINS.hasAdmin을 따른다 */
const REGISTERED: Record<string, string> = { '1234567890': '포티투마루', '2148611234': '한빛데이터' }
/**
 * 시연용 예약 번호: 휴업 · 폐업 · 국세청 미등록 · 국세청 조회 오류(502).
 * 개발 서버에서는 주소 ?lookup=suspended | closed | empty | error | slow 로도 같은 상황을 만든다
 */
export const RESERVED_BUSINESS_NUMBERS: Record<string, BusinessStatus | 'ERROR'> = { '9999900001': 'SUSPENDED', '9999900002': 'CLOSED', '9999900003': 'UNKNOWN', '9999900009': 'ERROR' }

/** 회사명 가리기: 첫 글자와 끝 글자만 보인다(API 예: 테***업) */
export const maskCompanyName = (name: string) => (name.length <= 2 ? `${name.slice(0, 1)}*` : `${name.slice(0, 1)}***${name.slice(-1)}`)
/** 가입한 회사의 실제 이름(시연용 가입 처리에서만 쓴다. 화면에는 가린 이름만 보인다) */
export const registeredCompanyName = (businessNumber: string) => REGISTERED[businessNumber.replace(/\D/g, '')]

export async function lookupBusiness(businessNumber: string, options: { mode?: string | null; delayMs?: number } = {}): Promise<BusinessLookupResult> {
  const number = businessNumber.replace(/\D/g, '')
  const mode = options.mode
  await new Promise(resolve => setTimeout(resolve, mode === 'slow' ? 2500 : options.delayMs ?? 500))
  const reserved = RESERVED_BUSINESS_NUMBERS[number]
  if (mode === 'error' || reserved === 'ERROR') return { kind: 'failed', code: 'BUSINESS_STATUS_LOOKUP_FAILED' }
  const forced = mode === 'suspended' ? 'SUSPENDED' : mode === 'closed' ? 'CLOSED' : mode === 'empty' ? 'UNKNOWN' : undefined
  const businessStatus: BusinessStatus = forced ?? (reserved as BusinessStatus | undefined) ?? 'ACTIVE'
  const registered = REGISTERED[number]
  const hasAdmin = !!registered && !!COMPANY_DOMAINS[number]?.hasAdmin
  return {
    kind: 'ok',
    data: {
      businessStatus,
      existingCompany: !!registered,
      maskedCompanyName: registered ? maskCompanyName(registered) : null,
      adminStatus: registered ? (hasAdmin ? 'CONFIRMED_ADMIN_EXISTS' : 'NO_CONFIRMED_ADMIN') : null,
      interestIndustriesRequired: !registered,
      expectedPath: !registered ? 'NEW_COMPANY' : hasAdmin ? 'JOIN_APPROVAL' : 'ADMIN_VERIFICATION',
    },
  }
}
