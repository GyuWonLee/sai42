import { useEffect, useState } from 'react'
import { Link } from '../../../shared/motion/NavigationMotion'
import { preNoticeApi, type LinkedPreNotices } from '../api/preNoticeApi'
import { NoticeAmountText } from './NoticeApiState'
import { dayText, opinionDue, planMonth, won } from '../lib/preNoticePresentation'

/*
 * 이 공고가 나오기 전의 사전규격 · 발주계획(GET /notices/{id}/pre-notices, 11-12).
 * 일정 탭에는 날짜 줄만, 원문 · 첨부 탭에는 연결된 사전규격 · 발주계획 목록을 둔다. 없으면 아무것도 그리지 않는다
 */
export function useLinkedPreNotices(noticeId: string) {
  const [linked, setLinked] = useState<{ id: string; value: LinkedPreNotices } | null>(null)
  useEffect(() => {
    const controller = new AbortController()
    preNoticeApi.forNotice(noticeId, controller.signal).then(value => setLinked({ id: noticeId, value })).catch(() => { /* 연결 정보는 보조 정보라 실패하면 줄을 두지 않는다 */ })
    return () => controller.abort()
  }, [noticeId])
  return linked?.id === noticeId ? linked.value : null
}

/** 일정 탭에 더할 날짜 줄(공개 · 의견등록 마감) */
export function preNoticeScheduleRows(linked: LinkedPreNotices | null): { key: string; at: string; label: string }[] {
  if (!linked) return []
  return [
    ...linked.orderPlans.flatMap(plan => plan.publishedAt ? [{ key: `plan-${plan.id}`, at: plan.publishedAt, label: '발주계획 공개' }] : []),
    ...linked.preSpecs.flatMap(spec => [
      ...(spec.registeredAt ?? spec.receivedAt ? [{ key: `spec-${spec.id}`, at: (spec.registeredAt ?? spec.receivedAt)!, label: '사전규격 공개' }] : []),
      ...(spec.opinionDeadlineAt ? [{ key: `spec-due-${spec.id}`, at: spec.opinionDeadlineAt, label: '사전규격 의견등록 마감' }] : []),
    ]),
  ]
}

/** 원문 · 첨부 탭: 이 공고 앞 단계 */
export function NoticePreNoticeLinks({ linked }: { linked: LinkedPreNotices | null }) {
  if (!linked || (!linked.preSpecs.length && !linked.orderPlans.length)) return null
  return <section className="be2-panel notice-prenotices" data-reading-scene="발주계획·사전규격">
    <h2 className="notice-scene-title">발주계획·사전규격</h2>
    <ul>
      {linked.orderPlans.map(plan => <li key={plan.id}>
        <div>
          <p className="notice-prenotice-kind">발주계획</p>
          <p className="notice-prenotice-title">{plan.businessName || '사업명 확인 필요'}</p>
          <dl>
            <div><dt>발주 예정</dt><dd>{planMonth(plan.planYear, plan.planMonth) ?? '확인 필요'}</dd></div>
            <div><dt>총액</dt><dd><NoticeAmountText amount={won(plan.totalAmount)} /></dd></div>
            {plan.contractMethodName && <div><dt>계약 방법</dt><dd>{plan.contractMethodName}</dd></div>}
          </dl>
        </div>
        <Link className="notice-prenotice-open" state={{ preNoticeFrom: 'detail' }} to={`/notices/order-plans/${encodeURIComponent(plan.id)}`}>발주계획 보기</Link>
      </li>)}
      {linked.preSpecs.map(spec => {
        const due = opinionDue(spec.opinionDeadlineAt)
        return <li key={spec.id}>
          <div>
            <p className="notice-prenotice-kind">사전규격</p>
            <p className="notice-prenotice-title">{spec.title || '사업명 확인 필요'}</p>
            <dl>
              <div><dt>배정예산</dt><dd><NoticeAmountText amount={won(spec.assignedBudget)} /></dd></div>
              <div><dt>의견등록 마감</dt><dd>{dayText(spec.opinionDeadlineAt) ?? '확인 필요'}{due?.past && ' · 지남'}</dd></div>
            </dl>
          </div>
          <Link className="notice-prenotice-open" state={{ preNoticeFrom: 'detail' }} to={`/notices/pre-specs/${encodeURIComponent(spec.id)}`}>사전규격 보기</Link>
        </li>
      })}
    </ul>
  </section>
}
