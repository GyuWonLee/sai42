import type { AnalysisSubmissionItem } from '../api/noticeAnalysisApi'
import { formatNoticeDate } from '../api/noticeApi'

export function submissionRequiredLabel(item: AnalysisSubmissionItem) {
  if (item.requiredness === 'CONDITIONAL') return '조건부 필수'
  if (item.requiredness === 'MANDATORY') return '필수'
  if (item.requiredness === 'OPTIONAL') return '선택'
  return '필수 여부 확인 필요'
}

export default function NoticeSubmissionDetails({ items }: { items: AnalysisSubmissionItem[] | null | undefined }) {
  if (!items?.length) return null
  return <section id="detail-submission" className="notice-submission-scene notice-detail-extra" aria-label="제출 서류" data-reading-scene="제출 서류">
    <h2 className="notice-scene-title">제출 서류</h2>
    <table className="notice-reading-table notice-submission-table" aria-label="제출 서류 목록">
      <colgroup><col /><col /><col /><col /></colgroup>
      <thead><tr><th scope="col">제출 서류</th><th scope="col">구분</th><th scope="col">제출 기한</th><th scope="col">형식</th></tr></thead>
      <tbody>{items.map(item => <tr key={item.submissionItemId} data-reading-block>
        <th scope="row"><strong>{item.name}</strong>{item.description && <p className="notice-table-detail">{item.description}</p>}{item.requiredCondition && <p className="notice-submission-condition">{item.requiredCondition}</p>}</th>
        <td className="notice-submission-required" data-label="구분"><span data-requiredness={item.requiredness}>{submissionRequiredLabel(item)}</span></td>
        <td className="notice-submission-deadline" data-label="제출 기한">{item.deadline ? <time dateTime={item.deadline}>{formatNoticeDate(item.deadline)}</time> : <span className="notice-table-missing" aria-label="제출 기한 미제공">—</span>}</td>
        <td className="notice-submission-format" data-label="형식">{item.formats?.length ? item.formats.join(' · ') : <span className="notice-table-missing" aria-label="파일 형식 미제공">—</span>}</td>
      </tr>)}</tbody>
    </table>
  </section>
}
