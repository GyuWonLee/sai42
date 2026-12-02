import { useSearchParams } from 'react-router'
import type { Notice, PendingCorrection } from '../data/notices'

/**
 * 정정 공고 예정 안내(11-08 BE3 회신, API 8.2 pendingNoticeCorrection).
 * 정정 공고가 올라온 것을 알았지만 아직 확정 · 분석 전이면, 게시 중인 결과는 그대로 두고(흐리게 하지 않는다) 공고 상세에만 한 줄 알린다.
 * 카드에는 바뀐 항목과 상관없이 마감 옆에 '정정 예정'(11-08 C안, useCardCorrection). 확정되면 신호가 사라지고 '공고 내용이 바뀌어 다시 분석 중'으로 넘어간다.
 * 바뀐 항목은 코드로 받아 화면 이름으로 바꾼다(BE 내부 이름 · 나라장터 항목명을 그대로 쓰지 않는다). 모르는 코드는 '기타 항목'
 */
export const CORRECTION_FIELD_LABEL: Record<string, string> = {
  BUDGET: '사업예산',
  DEADLINE: '입찰 마감',
  SCHEDULE: '제출 일정',
  QUALIFICATION: '참가자격',
  TASK: '과업 내용',
  EVALUATION: '평가 기준',
  CONTRACT_METHOD: '계약 방법',
  ATTACHMENT: '첨부파일',
}

export function correctionFieldNames(codes: string[]) {
  const names = codes.map(code => CORRECTION_FIELD_LABEL[code] ?? '기타 항목')
  return [...new Set(names)]
}

/** 확정 전 정정(서버 값). 시연: 주소에 ?correction=pending (뒤에 ':n3'처럼 공고 id를 붙이면 그 공고만). 취소 공고는 없음 */
export function usePendingCorrection(n: Notice): PendingCorrection | undefined {
  const forced = useForced(n)
  return n.cancelled ? undefined : forced ?? n.pendingCorrection
}

/** 카드(11-08 C안): 확정 전 정정이 있으면 바뀐 항목과 상관없이 '정정 예정' */
export function useCardCorrection(n: Notice) {
  return !!usePendingCorrection(n)
}

export const CorrectionMark = () => <small className="correction-mark" title="정정 공고가 올라왔습니다. 확정 전 값입니다.">정정 예정</small>

function useForced(n: Notice): PendingCorrection | undefined {
  const [params] = useSearchParams()
  const [kind, only] = (params.get('correction') ?? '').split(':')
  if (kind !== 'pending' || (only && only !== n.id)) return undefined
  return { order: String(Number(n.order || 0) + 1).padStart(3, '0'), detectedAt: '2026-11-08T09:00:00+09:00', changedFields: ['BUDGET', 'DEADLINE'] }
}

export default function PendingCorrectionNote({ notice, className = '' }: { notice: Notice; className?: string }) {
  const pending = usePendingCorrection(notice)
  if (!pending) return null
  const names = correctionFieldNames(pending.changedFields)
  return (
    <div className={`analysis-note ${className}`} data-kind="correction" role="status">
      <strong>정정 공고 확인 중</strong>
      <span className="analysis-note-text">정정 공고가 올라왔습니다. 지금 보이는 내용과 검토 결과는 정정 전 공고 기준입니다.{names.length > 0 && <> 바뀐 항목: {names.join(', ')}</>}</span>
    </div>
  )
}
