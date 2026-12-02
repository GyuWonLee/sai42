import { useEffect, useRef, useState } from 'react'
import { ApiError } from '../../../shared/api/httpClient'
import { Link } from '../../../shared/motion/NavigationMotion'
import { Button, buttonClass } from '../../../shared/ui/Button'
import { showToast } from '../../../shared/ui/Toast'
import { showVerifyPrompt } from '../../auth/lib/verificationPrompt'
import { isJobDone, noticeAnalysisApi } from '../api/noticeAnalysisApi'
import { failedVerdict, requestListAnalysis, type ListAnalysis, type Verdict } from '../lib/listNoticeAnalysis'
import { verdictLabel } from './NoticeTopVerdict'

type Props = {
  companyId: string; candidate: boolean; row: ListAnalysis; noticeId: string; title: string
  onUpdate: (targetId: string, verdict: Verdict) => void
}

export default function NoticeListVerdict({ companyId, candidate, row, noticeId, title, onUpdate }: Props) {
  const [submitting, setSubmitting] = useState(false)
  const pending = useRef<AbortController | null>(null)
  useEffect(() => () => pending.current?.abort(), [])
  const failed = row !== 'choose-unit' && failedVerdict(row.verdict)
  const actionLabel = failed ? '분석 재시도' : '분석하기'
  const group = row !== 'choose-unit' && (row.verdict.currentValidity === 'CURRENT' || row.verdict.currentValidity === 'REVIEW_REQUIRED') && row.verdict.recommendationGroup
  const groupLabel = group && verdictLabel(group)
  const previousGroup = groupLabel && <span className="notice-row-verdict" data-group={group}><span className="sr-only">판정 </span>{groupLabel}</span>
  if (row === 'choose-unit' && !candidate) return <Link className={buttonClass('line', 'sm')} to={`/notices/${encodeURIComponent(noticeId)}?tab=restrictions`} aria-label={`${title} 분석하기 · 신청 단위 선택`}>분석하기</Link>
  if (row !== 'choose-unit') {
    const v = row.verdict
    if (!isJobDone(v.jobStatus)) return <div className="notice-row-analysis-status">{previousGroup}<span className="notice-row-verdict" role="status">{v.jobStatus === 'QUEUED' ? '분석 대기 중' : '분석 중'}</span></div>
    if (previousGroup && !failed) return previousGroup
    if (!failed && (v.currentValidity !== 'NO_RESULT' || v.requestable === false)) return null
  }
  const request = async () => {
    if (candidate) return showVerifyPrompt('분석하기')
    if (row === 'choose-unit' || pending.current) return
    const controller = new AbortController()
    pending.current = controller
    setSubmitting(true)
    try {
      const verdict = await requestListAnalysis(noticeAnalysisApi, companyId, row.targetId, controller.signal, failed)
      if (controller.signal.aborted) return
      onUpdate(row.targetId, verdict)
      if (verdict.requestable === false && verdict.currentValidity === 'NO_RESULT' && isJobDone(verdict.jobStatus)) showToast('지금은 이 공고를 분석할 수 없습니다.')
    } catch (error) {
      if (controller.signal.aborted) return
      if (error instanceof ApiError && error.code === 'AFFILIATION_VERIFICATION_REQUIRED') showVerifyPrompt('분석하기')
      else showToast(error instanceof ApiError && error.code === 'STATE_CONFLICT' ? '지금은 이 공고를 분석할 수 없습니다. 공고 상태를 확인해 주세요.' : '분석을 요청하지 못했습니다. 잠시 후 다시 시도해 주세요.')
    } finally {
      if (!controller.signal.aborted) { pending.current = null; setSubmitting(false) }
    }
  }
  const button = <Button variant="line" size="sm" disabled={submitting} aria-busy={submitting} aria-label={`${title} ${actionLabel}`} onClick={request}>
    {submitting ? '요청 중' : actionLabel}
  </Button>
  return failed ? <div className="notice-row-analysis-status">
    {previousGroup}<span className="notice-row-verdict">분석 실패</span>
    {!candidate && row.verdict.requestable === true && button}
  </div> : button
}
