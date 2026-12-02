import { ApiError, DEMO_MODE } from '../../../shared/api/httpClient'
import { loadInterestCatalog } from '../../company/api/interestApi'
import { lookupBusiness, registeredCompanyName, type BusinessLookup, type BusinessLookupResult } from '../../company/api/companyLookup'
import { isSyncRunning, writeSync } from '../../company/api/profileSyncApi'
import { challengeFromServer, confirmEmailCode, mockSignup, rememberAccount, requestEmailCode, resendEmailCode, signupPayload, type EmailChallenge } from '../lib/signupFlow'
import type { AutoCheck, Verification } from '../lib/verification'
import { AUTO_CHECK_REASON, confirmEmailCode as confirmOnServer, issueEmailCode, lookupBusinessOnServer, resendEmailCode as resendOnServer, signUp, verificationOf } from './authApi'
import { listPolicies, type PolicyDocument } from './policyApi'

/*
 * 회원가입 데이터 통로(11-12): 화면(SignupPage)은 아래 함수만 부르고 시연인지 묻지 않는다.
 * 서버는 API 6.1~6.3 · 6.23, 시연(dev:demo)은 이 브라우저 흉내(signupFlow)로 같은 결과 모양을 돌려준다.
 * 실패는 서버와 같은 ApiError(코드)로 던져서 화면의 오류 처리를 하나로 둔다
 */
const fail = (status: number, code: string, message: string) => new ApiError(status, code, message)
const CODE_MESSAGE: Record<string, string> = {
  EMAIL_ALREADY_EXISTS: '이미 가입된 이메일입니다.', RESEND_TOO_SOON: '코드는 60초에 한 번만 받을 수 있습니다.',
  EMAIL_VERIFICATION_LOCKED: '인증 요청이 잠겼습니다.', EMAIL_VERIFICATION_CODE_INVALID: '코드가 맞지 않습니다.', EMAIL_VERIFICATION_EXPIRED: '인증 코드가 만료되었습니다.',
}
const codeFail = (code: string) => fail(code === 'EMAIL_ALREADY_EXISTS' ? 409 : 422, code, CODE_MESSAGE[code] ?? '이메일 인증을 처리하지 못했습니다.')

/** 인증 코드 안내에 붙일 이름(코드를 화면에 보여 주는 개발 · 시연용) */
export const CODE_HINT_LABEL = DEMO_MODE ? '시연용 코드' : '개발 서버 코드'
/** 남은 시도 횟수를 알 수 있는지(서버는 알려 주지 않는다) */
export const KNOWS_REMAINING_TRIES = DEMO_MODE

/** 약관 목록(6.23). 빈 목록이면 화면 초안 약관으로 받는다(시연에는 서버 약관이 없다) */
// 서버가 빈 목록을 주면 실패로 본다(동의한 버전 ID 없이는 가입이 거절돼 초안으로 받을 수 없음)
export const loadSignupPolicies = (): Promise<PolicyDocument[]> => DEMO_MODE ? Promise.resolve([])
  : listPolicies().then(list => { if (!list.length) throw new Error('약관 목록이 비어 있습니다'); return list })
/** 관심 분야 코드표(받으면 칩을 다시 그린다). 시연은 앱에 든 코드표 */
export const loadSignupCatalog = (): Promise<unknown> => DEMO_MODE ? Promise.resolve() : loadInterestCatalog()

/** 인증 코드 받기: 처음 · 잠긴 뒤에는 새 요청, 그 밖에는 재발송 */
export async function sendEmailCode(email: string, previous: EmailChallenge | null): Promise<EmailChallenge> {
  const fresh = !previous || previous.locked
  if (!DEMO_MODE) {
    const { data } = fresh ? await issueEmailCode(email.trim()) : await resendOnServer(previous.id, previous.email)
    return challengeFromServer(data, email, fresh ? null : previous)
  }
  const result = fresh ? requestEmailCode(email, previous) : resendEmailCode(previous)
  if ('error' in result) throw codeFail(result.error)
  return result.challenge
}

/** 인증 코드 확인: 성공하면 증명(proof)과 만료 시각이 붙은 인증 */
export async function confirmCode(challenge: EmailChallenge, typed: string): Promise<EmailChallenge> {
  if (!DEMO_MODE) {
    const { data } = await confirmOnServer(challenge.id, challenge.email, typed)
    return { ...challenge, proof: data.emailVerificationProof, proofExpiresAt: Date.parse(data.proofExpiresAt) }
  }
  const result = confirmEmailCode(challenge, typed)
  if (result.error) throw codeFail(result.error)
  return result.challenge
}

/** 사업자 확인(6.1). 이메일 인증 증명이 없거나 만료되면 EMAIL_VERIFICATION_REQUIRED · EXPIRED 오류 결과 */
export async function lookupCompany(challenge: EmailChallenge | null, businessNumber: string, company: string): Promise<BusinessLookupResult> {
  const expired = { kind: 'error' as const, code: 'EMAIL_VERIFICATION_REQUIRED', message: '이메일 인증이 만료되었습니다. 이전 단계에서 코드를 다시 받아 인증해 주십시오.', field: 'email' as const }
  if (DEMO_MODE) {
    // 개발 서버에서 ?lookup=suspended | closed | empty | error | slow로 상태를 바꿔 본다
    const mode = import.meta.env.DEV && typeof location !== 'undefined' ? new URLSearchParams(location.search).get('lookup') : null
    return lookupBusiness(businessNumber, { mode })
  }
  if (!challenge?.proof) return expired
  try {
    return { kind: 'ok', data: await lookupBusinessOnServer({ businessRegistrationNumber: businessNumber.replace(/\D/g, ''), companyName: company.trim(), email: challenge.email, challengeId: challenge.id, emailVerificationProof: challenge.proof }) }
  } catch (error) {
    if (!(error instanceof ApiError)) throw error
    if (error.code === 'BUSINESS_STATUS_LOOKUP_FAILED' || error.code === 'EXTERNAL_API_UNAVAILABLE') return { kind: 'failed', code: 'BUSINESS_STATUS_LOOKUP_FAILED' }
    if (error.code === 'EMAIL_VERIFICATION_REQUIRED' || error.code === 'EMAIL_VERIFICATION_EXPIRED') return { ...expired, code: error.code }
    return { kind: 'error', code: error.code, message: error.message, ...(error.code === 'COMPANY_NAME_MISMATCH' ? { field: 'company' as const } : {}) }
  }
}

export type SignupOutcome = {
  userId: string; companyId: string | null; company: string; verification: Verification; check: AutoCheck
  /** 계정은 만들어졌지만 자동 로그인만 실패(AUTO_LOGIN_FAILED) */
  autoLoginFailed: boolean
  accessToken: string | null
  /** 서버 계정인지(화면에 쓰는 계정 표시) */
  server: boolean
}

/** 가입(6.2). 연결 결과(확인됨 · 관리자 후보 · 승인 대기)와 자동 확인 결과가 여기서 처음 나온다 */
export async function register(payload: ReturnType<typeof signupPayload>, challenge: EmailChallenge, lookup: BusinessLookup, idempotencyKey: string, rememberAs: (outcome: SignupOutcome) => { email: string }): Promise<SignupOutcome> {
  if (!DEMO_MODE) {
    const { data, warnings } = await signUp(payload, idempotencyKey)
    // 가입 때 시작된 회사 정보 수집(BE1 profileSync). 홈이 이 ID로 6.10을 보며 '회사 정보를 모으고 있습니다'를 띄운다
    if (data.companyId && data.profileSync && isSyncRunning(data.profileSync.jobStatus)) writeSync(data.companyId, data.profileSync.syncId)
    const verification = verificationOf(data.membership)
    const hasAdmin = verification === 'joining'
    // 자동 확인은 관리자가 있는 기업에 가입하면 하지 않는다(null). 그때는 이메일 도메인 일치(domainVerified)만 보인다
    const auto = data.autoVerification
    const check: AutoCheck = auto && auto.reason !== 'MATCHED' ? { passed: false, code: auto.reason, reason: AUTO_CHECK_REASON[auto.reason], hasAdmin }
      : auto || data.membership.domainVerified ? { passed: true, domain: '', source: '', hasAdmin }
      : { passed: false, code: 'DOMAIN_MISMATCH', reason: AUTO_CHECK_REASON.DOMAIN_MISMATCH, hasAdmin }
    return { userId: data.userId, companyId: data.companyId, company: payload.companyName, verification, check, autoLoginFailed: !data.accessToken || warnings.some(w => w.code === 'AUTO_LOGIN_FAILED'), accessToken: data.accessToken ?? null, server: true }
  }
  const result = mockSignup(payload, challenge, lookup)
  if (!result.ok) throw fail(result.code === 'EMAIL_ALREADY_EXISTS' ? 409 : 422, result.code, result.code === 'BUSINESS_NOT_ACTIVE' ? '휴업 · 폐업한 사업자는 가입할 수 없습니다.' : result.code === 'INTEREST_INDUSTRIES_REQUIRED' ? '기술 분야를 하나 이상 골라 주십시오.' : CODE_MESSAGE[result.code] ?? '이메일 인증을 다시 해 주십시오.')
  // 이미 가입한 회사면 등록된 이름을 쓴다(화면에는 가린 이름만 보인다)
  const outcome: SignupOutcome = { userId: payload.email, companyId: null, company: registeredCompanyName(payload.businessRegistrationNumber) ?? payload.companyName, verification: result.verification, check: result.check, autoLoginFailed: result.warnings.includes('AUTO_LOGIN_FAILED'), accessToken: null, server: false }
  // 이 브라우저에서 가입한 계정으로 남겨 다음 로그인에 쓴다
  rememberAccount(rememberAs(outcome))
  return outcome
}

/** 시연 도구 '예시 값 채우기': 이메일 단계에서 코드까지 받아 둔다(시연만, 서버는 칸만 채우고 null) */
export function prefillEmailCode(email: string): EmailChallenge | null {
  if (!DEMO_MODE) return null
  const result = requestEmailCode(email)
  return 'error' in result ? null : result.challenge
}
