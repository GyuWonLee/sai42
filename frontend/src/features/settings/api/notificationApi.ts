import { api } from '../../../shared/api/httpClient'

/*
 * 알림 설정(API 6.22, BE1 11-09 · 수신 동의 11-10). 사람마다 하나, 처음 바꿀 때 만든다(그 전엔 기본값 · version 0).
 * 설정과 수신 동의는 따로다: 동의가 없으면 설정이 켜져 있어도 메일을 보내지 않는다. 아직 메일 발송은 시작 전이다
 */
export type EmailConsent = { agreed: boolean; decidedAt: string | null; agreedPolicyDocumentVersionId: string | null; currentPolicyDocumentVersionId: string | null }
export type NotificationPreferences = {
  morningDigestEnabled: boolean
  deadlineAlertEnabled: boolean
  noticeCorrectionEnabled: boolean
  /** "HH:mm", 06:00~22:00 30분 단위 */
  morningSendTime: string
  /** 0~30(0이면 마감 당일) */
  deadlineDaysBefore: number
  version: number
  emailConsent: EmailConsent
}
export type PreferenceChange = Partial<Pick<NotificationPreferences, 'morningDigestEnabled' | 'deadlineAlertEnabled' | 'noticeCorrectionEnabled' | 'morningSendTime' | 'deadlineDaysBefore'>>

const PATH = '/users/me/notification-preferences'
export const getNotificationPreferences = () => api<NotificationPreferences>('GET', PATH).then(({ data }) => data)
/** 바꿀 칸만 + 조회 때 받은 version. 그사이 바뀌었으면 412 VERSION_CONFLICT */
export const updateNotificationPreferences = (change: PreferenceChange, version: number) =>
  api<NotificationPreferences>('PATCH', PATH, { body: { ...change, version } }).then(({ data }) => data)
/** 수신 동의(지금 알림 메일 약관 버전과 함께) · 철회. 약관이 바뀌었으면 422 POLICY_VERSION_OUTDATED */
export const changeEmailConsent = (agreed: boolean, policyDocumentVersionId?: string | null) =>
  api<EmailConsent>('PUT', `${PATH}/email-consent`, { body: agreed ? { agreed, policyDocumentVersionId } : { agreed } }).then(({ data }) => data)
