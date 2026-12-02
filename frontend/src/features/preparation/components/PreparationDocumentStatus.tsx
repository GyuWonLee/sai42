import type { LinkedDocument } from '../api/preparationApi'

/** Server judgement only: dates and review state never change links or checklist completion. */
export default function PreparationDocumentStatus({ document, hasDeadline, compact = false }: { document: LinkedDocument; hasDeadline: boolean; compact?: boolean }) {
  const basis = hasDeadline ? '마감일 기준' : '오늘 기준'
  const validity = document.validity ?? 'UNKNOWN'
  const label = validity === 'VALID' ? `${basis} 유효`
    : validity === 'EXPIRED' ? `${basis} 만료`
    : validity === 'NOT_YET_VALID' ? `${basis} 유효기간 시작 전`
    : '유효기간 확인 필요'
  if (compact) return <span className="be2-document-brief">
    {document.linkStatus === 'CONFIRMED' && <span>연결됨</span>}
    {document.reviewPending === true && <span className="is-warning">재확인 대기</span>}
    {validity !== 'VALID' && <span className="is-warning">{label}</span>}
    {document.validUntil && <time dateTime={document.validUntil}>유효기간 {document.validUntil}</time>}
  </span>
  return <>
    <span className="be2-document-status">
      <span className="be2-tag">{document.linkStatus === 'PROPOSED' ? '추천 · 확인 전' : '연결됨'}</span>
      {document.reviewPending === true && <span className="be2-tag" data-warning>재확인 대기</span>}
      <span className="be2-tag" data-warning={validity !== 'VALID'}>{label}</span>
    </span>
    {document.validUntil && <span className="be2-muted be2-document-date">유효기간 끝 <time dateTime={document.validUntil}>{document.validUntil}</time></span>}
    {document.reviewPending === true && <span className="be2-muted be2-document-note">관리자 변경으로 새 관리자의 서류 재확인을 기다리고 있습니다.</span>}
  </>
}
