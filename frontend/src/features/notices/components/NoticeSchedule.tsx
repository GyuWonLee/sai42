import { formatNoticeDate, type NoticeApiDetail } from '../api/noticeApi'

const SCHEDULE_LABEL: Record<string, string> = {
  APPLICATION: '신청', DOCUMENT_SUBMISSION: '서류 제출', REGISTRATION: '참가 등록', BRIEFING: '설명회',
  PRESENTATION: '발표', PRE_SPEC_OPINION: '의견 등록', BID_PARTICIPATION_REGISTRATION: '입찰 참가 등록',
  BID_SUBMISSION: '입찰서 제출', OTHER: '기타 일정', UNKNOWN: '일정 유형 확인 필요',
}
const SOURCE_LABEL: Record<string, string> = { bidBeginDt: '입찰서 제출 시작', bidClseDt: '입찰 마감', opengDt: '개찰' }

/** 일정 한 줄 이름(공고 요약의 공고 일정에서도 쓴다) */
export function scheduleLabel(schedule: Pick<NoticeApiDetail['schedules'][number], 'sourceField' | 'type'>) {
  return SOURCE_LABEL[schedule.sourceField] || SCHEDULE_LABEL[schedule.type] || '공고 일정'
}

export default function NoticeSchedule({ notice }: { notice: NoticeApiDetail }) {
  return <section className="notice-schedule-scene" aria-label="주요 일정">
    <h3 className="notice-preparation-heading">주요 일정</h3>
    <ol className="notice-schedule-timeline">{notice.schedules.map((schedule, index) => <li
      key={schedule.itemId || index} className="notice-timeline-event" data-deadline={schedule.role === 'DEADLINE_CANDIDATE' || undefined} data-reading-block>
      <span className="notice-timeline-marker" aria-hidden />
      <h4>{SOURCE_LABEL[schedule.sourceField] || SCHEDULE_LABEL[schedule.type] || '공고 일정'}</h4>
      <p>
        {schedule.startsAt && <time dateTime={schedule.startsAt}>{formatNoticeDate(schedule.startsAt)}</time>}
        {schedule.startsAt && schedule.endsAt && <span> ~ </span>}
        {schedule.endsAt && <time dateTime={schedule.endsAt}>{formatNoticeDate(schedule.endsAt)}</time>}
        {!schedule.startsAt && !schedule.endsAt && (schedule.raw || '일정 확인 필요')}
      </p>
      <span className="notice-timeline-kind">{schedule.role === 'DEADLINE_CANDIDATE' ? '마감 일정' : schedule.role === 'NON_CANDIDATE' ? '참고 일정' : '일정 확인 필요'}</span>
    </li>)}</ol>
    {notice.schedules.length === 0 && <p className="notice-review-empty">세부 일정이 제공되지 않았습니다. 대표 마감과 원문을 확인해 주세요.</p>}
  </section>
}
