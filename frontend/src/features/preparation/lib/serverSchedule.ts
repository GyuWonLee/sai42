import type { PreparationSummary } from '../api/preparationApi'
import type { SavedNotice } from '../../notices/api/savedNoticeApi'
import type { ScheduleItem } from '../components/PreparationSchedule'
import { koreanDate, PREPARATION_STATUS_LABEL } from './serverPreparation'
import { NOTICE_API_STATUS_LABEL } from '../../notices/api/noticeApi'

export function serverSchedule(preparations: PreparationSummary[], saved: SavedNotice[]): ScheduleItem[] {
  const companyAnnouncements = new Set(preparations.map(p => p.announcementId))
  const savedAnnouncements = new Set(saved.filter(s => s.currentCompany).map(s => s.noticeId))
  return [
    ...preparations.map((p): ScheduleItem => ({
      id: `preparation:${p.preparationId}`,
      saved: savedAnnouncements.has(p.announcementId),
      description: `${p.checklistVerificationStatus === 'RECONFIRMATION_REQUIRED' || p.reconfirmationCount > 0 ? '재확인 필요' : PREPARATION_STATUS_LABEL[p.status]} · 필수 ${p.completedRequiredCount}/${p.requiredCount} · ${p.noticeCancelled ? '취소' : p.noticeStatus ? NOTICE_API_STATUS_LABEL[p.noticeStatus] : '공고 상태 확인 필요'}${p.representativeDeadline?.provisional ? ' · 마감(잠정)' : ''}${p.corrected ? ' · 정정' : ''}`,
      lifecycle: p.status === 'COMPLETED' ? 'completed' : p.status === 'STOPPED' ? 'stopped' : 'preparing',
      reviewRequired: p.checklistVerificationStatus === 'RECONFIRMATION_REQUIRED' || p.reconfirmationCount > 0,
      notice: { id: p.announcementId, title: p.title || '공고명 확인 필요', agency: p.organization ?? '', stage: '본공고', posted: null, preparationStarted: koreanDate(p.startedAt), deadline: koreanDate(p.representativeDeadline?.at), noticeStatus: p.noticeCancelled ? 'CANCELLED' : p.noticeStatus, serverStatus: true },
    })),
    ...saved.filter(s => s.accessible && s.notice && (!s.currentCompany || !companyAnnouncements.has(s.noticeId))).map((s): ScheduleItem => ({
      id: `saved:${s.savedNoticeId}`, saved: true, lifecycle: 'saved',
      description: `${s.currentCompany ? '개인 저장' : '이전 소속에서 저장'} · ${s.notice!.cancelled ? '취소' : NOTICE_API_STATUS_LABEL[s.notice!.status]}${s.notice!.representativeDeadline?.provisional ? ' · 마감(잠정)' : ''}${s.notice!.corrected ? ' · 정정' : ''}`,
      notice: { id: s.noticeId, title: s.notice!.title || '공고명 확인 필요', agency: s.notice!.organization ?? '', stage: '본공고', posted: null, savedOn: koreanDate(s.savedAt), deadline: koreanDate(s.notice!.representativeDeadline?.at), noticeStatus: s.notice!.cancelled ? 'CANCELLED' : s.notice!.status, serverStatus: true },
    })),
  ]
}
