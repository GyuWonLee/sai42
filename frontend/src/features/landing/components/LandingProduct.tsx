import { Building2, Check, CircleHelp, Database, FileText, Link2 } from 'lucide-react'
import { contractsById } from '../../company/data/company'
import { NOTICES, type Notice } from '../../notices/data/notices'

export const LANDING_NOTICES = ['n2', 'n1', 'n5'].map(id => NOTICES.find(n => n.id === id)!)
export const FEATURED_NOTICE = LANDING_NOTICES[1]

export function CompanyPreview() {
  const records = contractsById(['klri-search', 'moj-qa'])
  return <div className="lp-company-product">
    <header>
      <span className="lp-product-symbol"><Building2 size={20}/></span>
      <div><span>포티투마루</span><strong>우리 회사의 경험</strong></div>
      <span className="lp-example">예시</span>
    </header>
    <h3 className="lp-record-heading">수행 실적 <span>{records.length}</span></h3>
    <ul className="lp-hero-records">{records.map(record =>
      <li key={record.id}>
        <div className="lp-record-description">
          <span className="lp-record-title">{record.title}</span>
          <span className="lp-record-meta">{record.year} · {record.agency}</span>
        </div>
        <span className="lp-record-check"><Check size={16}/>{record.field}</span>
      </li>
    )}</ul>
    <footer><Database size={13}/><span>나라장터 계약·낙찰 정보</span></footer>
  </div>
}

export function EvidencePreview({ notice }: { notice: Notice }) {
  const task = notice.tasks[0]
  if (!task) return null
  const records = contractsById(task.recordIds ?? [])
  return <div className="lp-evidence-product" data-linked={records.length > 0}>
    <div className="lp-evidence-pair">
      <article className="lp-task-card">
        <header><span className="lp-product-symbol"><FileText size={20}/></span><span>공고의 주요 과업</span></header>
        <p className="lp-preview-task">{task.task}</p>
        <p>{task.evidence}</p>
      </article>
      <span className="lp-evidence-join" aria-hidden="true">
        <svg className="lp-link-trace" viewBox="0 0 80 24" fill="none"><path d="M4 12H76" pathLength="1"/><circle cx="4" cy="12" r="3"/><circle cx="76" cy="12" r="3"/></svg>
        {records.length ? <Link2 size={24}/> : <CircleHelp size={24}/>}
      </span>
      <article className="lp-record-card">
        <header><span className="lp-product-symbol"><Database size={20}/></span><span>우리 회사의 관련 실적</span><span className="lp-evidence-count">{records.length}건</span></header>
        <div className="lp-matched-content">{records.length
          ? <ul>{records.map(record => <li key={record.id}><strong>{record.title}</strong><span>{record.year} · {record.agency}</span></li>)}</ul>
          : <p>연결된 실적이 없습니다.</p>}
        </div>
      </article>
    </div>
  </div>
}
