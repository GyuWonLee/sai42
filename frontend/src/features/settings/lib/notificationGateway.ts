import { DEMO_MODE } from '../../../shared/api/httpClient'
import { changeEmailConsent, getNotificationPreferences, updateNotificationPreferences, type NotificationPreferences } from '../api/notificationApi'

/*
 * 알림 설정 데이터 통로(11-11): 서버는 API 6.22, 시연(dev:demo)은 같은 응답 모양을 이 브라우저에 둔다.
 * 화면(설정 > 알림)은 이 값만 쓰고 시연인지 묻지 않는다
 */
export type NotificationGateway = { get: typeof getNotificationPreferences; update: typeof updateNotificationPreferences; consent: typeof changeEmailConsent }
const serverNotifications: NotificationGateway = { get: getNotificationPreferences, update: updateNotificationPreferences, consent: changeEmailConsent }
const DEMO_NOTIFICATION_KEY = 'sai42-demo-notifications'
const demoRead = (): NotificationPreferences => {
  const base: NotificationPreferences = { morningDigestEnabled: false, deadlineAlertEnabled: false, noticeCorrectionEnabled: false, morningSendTime: '09:00', deadlineDaysBefore: 3, version: 0,
    emailConsent: { agreed: false, decidedAt: null, agreedPolicyDocumentVersionId: null, currentPolicyDocumentVersionId: 'demo-policy' } }
  try { return { ...base, ...JSON.parse(localStorage.getItem(DEMO_NOTIFICATION_KEY) ?? '{}') } } catch { return base }
}
const demoWrite = (next: NotificationPreferences) => { try { localStorage.setItem(DEMO_NOTIFICATION_KEY, JSON.stringify(next)) } catch { /* 저장 못 해도 화면은 그대로 */ } return next }
const demoNotifications: NotificationGateway = {
  get: async () => demoRead(),
  update: async (change) => { const now = demoRead(); return demoWrite({ ...now, ...change, version: now.version + 1 }) },
  consent: async (agreed, policyId) => {
    const now = demoRead()
    const emailConsent = { ...now.emailConsent, agreed, decidedAt: new Date().toISOString(), agreedPolicyDocumentVersionId: agreed ? policyId ?? null : null }
    demoWrite({ ...now, emailConsent })
    return emailConsent
  },
}


export const notificationGateway: NotificationGateway = DEMO_MODE ? demoNotifications : serverNotifications
