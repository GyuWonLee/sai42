import { publishedSummary, type NoticeApiDetail } from '../api/noticeApi'
import { displayTaskNames } from '../lib/noticeTaskText'
import NoticeTaskText from './NoticeTaskText'

/** Only the current published summary and supplied tasks have source data. There is no purpose field. */
export default function NoticeApiSummary({ notice }: { notice: NoticeApiDetail }) {
  const summary = publishedSummary(notice)?.trim()
  const tasks = displayTaskNames(notice.basicSummary?.majorTasks)
  if (!summary && !tasks.length) return null
  return <section id="detail-scope" className="notice-rfp-summary" aria-labelledby="notice-rfp-title" data-reading-scene="사업 요약 · 주요 과업">
    <h2 id="notice-rfp-title" className="sr-only">사업 내용 요약</h2>
    <div className={`notice-business-summary${!summary || !tasks.length ? ' is-single' : ''}`}>
      {summary && <section aria-labelledby="notice-summary-title">
        <h3 id="notice-summary-title" className="notice-scene-title">사업 요약</h3>
        <p className="notice-purpose"><span className="notice-purpose-lead">{summary}</span></p>
      </section>}
      {tasks.length > 0 && <section aria-labelledby="notice-tasks-title">
        <h3 id="notice-tasks-title" className="notice-scene-title">주요 과업</h3>
        <ol className="notice-summary-tasks">{tasks.map((task, index) => <li key={`${index}:${task}`}><NoticeTaskText text={task} label="주요 과업" /></li>)}</ol>
      </section>}
    </div>
  </section>
}
