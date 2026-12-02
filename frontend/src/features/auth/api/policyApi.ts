import { api } from '../../../shared/api/httpClient'

/*
 * 약관(API 6.23, BE1 11-10). 종류마다 지금 적용 중인 버전 하나. 본문은 마크다운이고 버전마다 고정이다.
 * 가입(6.2)은 동의한 버전 ID를 agreedPolicyDocumentVersionIds로 보낸다. 아직 넣은 약관이 없으면 목록이 비어 있다
 */
export type PolicyType = 'TERMS' | 'PRIVACY' | 'COMPANY_DATA_AI' | 'EMAIL_NOTIFICATION'
export type PolicyDocument = { policyDocumentVersionId: string; policyType: PolicyType; version: string; title: string; required: boolean; effectiveAt: string; contentHash: string }
export type PolicyDocumentContent = PolicyDocument & { content: string }
export type ConsentEvent = { policyDocumentVersionId: string; policyType: PolicyType; version: string; title: string; decision: 'AGREED' | 'WITHDRAWN' | 'ACKNOWLEDGED'; occurredAt: string }

/** 지금 적용 중인 약관(로그인 없음). 필수 먼저, 같은 필수끼리는 이용약관 · 개인정보 · 기업정보 · 알림 메일 순 */
const ORDER: PolicyType[] = ['TERMS', 'PRIVACY', 'COMPANY_DATA_AI', 'EMAIL_NOTIFICATION']
export const listPolicies = () =>
  api<PolicyDocument[]>('GET', '/policy-documents').then(({ data }) =>
    [...data].sort((a, b) => Number(b.required) - Number(a.required) || ORDER.indexOf(a.policyType) - ORDER.indexOf(b.policyType)))
/** 버전 하나의 본문(은퇴한 버전도 준다) */
export const getPolicy = (policyDocumentVersionId: string) =>
  api<PolicyDocumentContent>('GET', `/policy-documents/${encodeURIComponent(policyDocumentVersionId)}`).then(({ data }) => data)
/** 내 동의 이력, 최근순 */
export const listMyConsents = () => api<ConsentEvent[]>('GET', '/users/me/consents').then(({ data }) => data)
