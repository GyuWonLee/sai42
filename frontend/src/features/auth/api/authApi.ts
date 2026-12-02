import { api } from '../../../shared/api/httpClient'
import { getCompanyInterests } from '../../company/api/interestApi'
import type { BusinessLookup } from '../../company/api/companyLookup'
import type { AutoCheckFailure, Verification } from '../lib/verification'

/*
 * 가입 API(BE1 FE 연동 안내 11-03 2.1, 백엔드 코드 11-05 기준). 모두 로그인 없이 부른다.
 * 안내 문서와 다른 점: 사업자 확인에도 email을 보낸다. 회사명이 등록된 상호와 다르면 422 COMPANY_NAME_MISMATCH
 */

/** 인증 코드 발급 · 재발송 응답. devCode는 local 서버만 준다(메일 대신 화면에 보인다) */
export type IssuedCode = { challengeId: string; codeExpiresAt: string; resendAvailableAt: string; devCode?: string | null }
export const issueEmailCode = (email: string) => api<IssuedCode>('POST', '/auth/email-verifications', { body: { email } })
export const resendEmailCode = (challengeId: string, email: string) => api<IssuedCode>('POST', `/auth/email-verifications/${challengeId}/resends`, { body: { email } })
export const confirmEmailCode = (challengeId: string, email: string, code: string) =>
  api<{ emailVerificationProof: string; proofExpiresAt: string }>('POST', `/auth/email-verifications/${challengeId}/confirmations`, { body: { email, code } })

export type BusinessLookupInput = { businessRegistrationNumber: string; companyName: string; email: string; challengeId: string; emailVerificationProof: string }
/** 사업자 확인. 계속사업자가 아니면 나머지 값이 null로 온다 */
export async function lookupBusinessOnServer(input: BusinessLookupInput): Promise<BusinessLookup> {
  const { data } = await api<{ [K in keyof BusinessLookup]: BusinessLookup[K] | null }>('POST', '/auth/business-lookups', { body: input })
  return {
    businessStatus: data.businessStatus ?? 'UNKNOWN',
    existingCompany: !!data.existingCompany,
    maskedCompanyName: data.maskedCompanyName ?? null,
    adminStatus: data.adminStatus ?? null,
    interestIndustriesRequired: !!data.interestIndustriesRequired,
    expectedPath: data.expectedPath ?? 'NEW_COMPANY',
  }
}

export type CompanyRole = 'ADMIN' | 'MEMBER' | 'ADMIN_CANDIDATE' | 'NONE'
export type ConnectionStatus = 'UNLINKED' | 'AFFILIATION_REQUIRED' | 'AFFILIATION_IN_PROGRESS' | 'JOIN_APPROVAL_PENDING' | 'CONNECTED' | 'REJECTED'
export type Membership = { serviceRole: 'USER' | 'OPERATOR'; companyRole: CompanyRole; connectionStatus: ConnectionStatus; displayStatus: string; domainVerified: boolean }
export type SignupResponse = {
  userId: string
  companyId: string | null
  companyCreated: boolean
  membership: Membership
  /** 홈페이지 자동 확인. 관리자가 있는 기업에 가입했으면 null */
  autoVerification: { result: 'PASSED' | 'FAILED'; reason: 'MATCHED' | AutoCheckFailure } | null
  affiliationVerificationId: string | null
  joinRequestId: string | null
  profileSync: { syncId: string; jobStatus: string } | null
  nextAction: 'START_SERVICE' | 'SUBMIT_AFFILIATION_DOCUMENTS' | 'WAIT_FOR_JOIN_APPROVAL'
  accessToken: string | null
  accessTokenExpiresAt: string | null
}
export type SignupBody = {
  email: string; password: string; name: string; challengeId: string; emailVerificationProof: string
  businessRegistrationNumber: string; companyName: string; interestIndustries?: string[]
  /** 동의한 약관 버전 ID(6.23 목록, 11-10). 서버에 약관이 없으면 보내지 않는다 */
  agreedPolicyDocumentVersionIds?: string[]
}
export const signUp = (body: SignupBody, idempotencyKey: string) => api<SignupResponse>('POST', '/auth/signup', { body, idempotencyKey })

/*
 * 로그인 · 로그아웃 · 내 정보(6.21 · 6.22). 로그인 응답에는 이름 · 회사 이름이 없어서 내 정보와 회사 프로필로 채운다
 */
export type LoginUser = Membership & { userId: string; companyId: string | null }
export const logIn = (email: string, password: string) => api<{ accessToken: string; accessTokenExpiresAt: string; user: LoginUser }>('POST', '/auth/login', { body: { email, password } })
/** refresh 쿠키를 지운다(204). 이미 받은 access 토큰은 화면이 바로 버린다 */
export const logOut = () => api<void>('POST', '/auth/logout', { retryExpired: false })

export type Me = Membership & {
  userId: string; email: string; name: string; companyId: string | null; lastLoginAt: string | null
  /** 가입 승인 대기 · 반려일 때만 온다 */
  joinRequest: { requestId: string; status: 'PENDING' | 'APPROVED' | 'REJECTED' | 'CANCELLED'; requestedAt: string; reviewedAt: string | null; rejectionReason: string | null } | null
  /** 내가 낸 진행 중 소속 확인 · 이의제기(BE1, 11-10). 기업과 상관없이 최근순, 없으면 빈 배열. 예전 서버는 주지 않는다 */
  openVerifications?: { verificationId: string; requestType: 'AFFILIATION' | 'ADMIN_CLAIM'; companyId: string; status: string }[]
}
export const getMe = () => api<Me>('GET', '/users/me')

/** 서버 상태(companyRole + connectionStatus) → 화면이 쓰는 확인 상태 넷 */
export const verificationOf = (m: Pick<Membership, 'companyRole' | 'connectionStatus'>): Verification =>
  m.connectionStatus === 'CONNECTED' ? 'verified' : m.companyRole === 'ADMIN_CANDIDATE' ? 'candidate' : m.connectionStatus === 'JOIN_APPROVAL_PENDING' ? 'joining' : 'detached'

/**
 * 로그인 · 새로고침 뒤 화면 사용자 만들기: 내 정보 + 회사 프로필(회사 이름 · 사업자번호).
 * 프로필은 연결된 회원 · 관리자 후보만 볼 수 있어 승인 대기 · 연결 없음은 같은 계정의 이전 값(가입 때 쓴 회사 이름)을 이어 쓴다.
 * lastCompanyId: 요청을 취소해 연결이 끊기면 서버가 companyId를 null로 주는데(lastMembership은 backend 병합 전), 같은 회사에 다시 요청하려면 필요해서 남겨 둔다
 */
export async function loadServerUser(previous?: { id: string; company?: string; bizNo?: string; companyId?: string | null; lastCompanyId?: string } | null) {
  const { data: me } = await getMe()
  const same = previous?.id === me.userId
  let company = same ? previous?.company ?? '' : '', bizNo = same ? previous?.bizNo ?? '' : ''
  const lastCompanyId = me.companyId ?? (same ? previous?.companyId ?? previous?.lastCompanyId : undefined)
  let interests: Awaited<ReturnType<typeof getCompanyInterests>> | null = null
  if (me.companyId && (me.connectionStatus === 'CONNECTED' || me.companyRole === 'ADMIN_CANDIDATE')) {
    // 관심 분야도 같이 받는다(맞춤 공고 · 회사 정보가 바로 쓴다). 못 받으면 비워 두고 들어간다
    interests = await getCompanyInterests(me.companyId).catch(() => null)
    try {
      const { data } = await api<{ businessRegistrationNo: string | null; sections: { code: string; items: { field: string; value: unknown }[] }[] }>('GET', `/companies/${me.companyId}/profile`)
      bizNo = (data.businessRegistrationNo ?? '').replace(/^(\d{3})(\d{2})(\d{5})$/, '$1-$2-$3')
      const name = data.sections.find(s => s.code === 'BASIC')?.items.find(i => i.field === 'companyName')?.value
      if (typeof name === 'string') company = name
    } catch { /* 회사 이름 없이도 들어간다 */ }
  }
  const verification = verificationOf(me)
  return {
    me,
    interests,
    profile: { id: me.userId, name: me.name, email: me.email, company, bizNo, example: false, verification, server: true, companyId: me.companyId, ...(lastCompanyId ? { lastCompanyId } : {}), role: me.companyRole === 'MEMBER' || verification === 'joining' ? '멤버' as const : '관리자' as const },
  }
}

/** 자동 확인 실패 이유(서버 reason 코드 → 화면 문장) */
export const AUTO_CHECK_REASON: Record<AutoCheckFailure, string> = {
  FREE_EMAIL: '개인 무료 메일이라 회사 홈페이지 도메인과 맞춰 볼 수 없습니다',
  HOMEPAGE_NOT_FOUND: '공개 자료에 회사 홈페이지 도메인이 등록되어 있지 않습니다',
  DOMAIN_MISMATCH: '이메일 도메인이 회사 홈페이지 도메인과 다릅니다',
  API_ERROR: '공개 자료를 조회하지 못해 자동 확인을 마치지 못했습니다',
}

/*
 * 로그인 전 비밀번호 재설정(API 6.19B, BE1 11-12). 가입 여부를 드러내지 않아 없는 이메일도 같은 응답을 준다.
 * 완료(204) 뒤에는 모든 로그인 세션이 끊긴다. 오류: 422 PASSWORD_POLICY_VIOLATION · EMAIL_VERIFICATION_CODE_INVALID · EXPIRED, 409 LOCKED, 429 TOO_MANY_REQUESTS
 */
export const requestPasswordReset = (email: string) => api<IssuedCode>('POST', '/auth/password-resets', { body: { email } })
export const resendPasswordReset = (challengeId: string, email: string) => api<IssuedCode>('POST', `/auth/password-resets/${challengeId}/resends`, { body: { email } })
export const completePasswordReset = (challengeId: string, email: string, code: string, newPassword: string) =>
  api<void>('POST', `/auth/password-resets/${challengeId}/completions`, { body: { email, code, newPassword } })
