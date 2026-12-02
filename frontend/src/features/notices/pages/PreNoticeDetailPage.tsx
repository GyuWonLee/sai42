import { ArrowLeft } from 'lucide-react'
import { useEffect, useState, type ReactNode } from 'react'
import { useLocation, useParams } from 'react-router'
import { Link, useNavigate } from '../../../shared/motion/NavigationMotion'
import { ApiError } from '../../../shared/api/httpClient'
import { useAssistantPage } from '../../chat/components/Assistant'
import { NoticeAmountText } from '../components/NoticeApiState'
import { formatNoticeDate, originalNoticeUrl } from '../api/noticeApi'
import { preNoticeApi, preSpecAttachmentState, type OrderPlanDetail, type PreNoticeLink, type PreSpecDetail } from '../api/preNoticeApi'
import { dayText, opinionDue, planMonth, PROCUREMENT_METHOD, won } from '../lib/preNoticePresentation'
import '../styles/notice-api.css'

/*
 * 사전규격 · 발주계획 상세(NTC-009, 11-12). 서버 값만 보여 주고 판정 · 회사 정보 질문은 없다(본공고가 나오면 그 공고에서 판정).
 * 의견 등록은 나라장터에서 한다
 */
type Kind = 'pre-spec' | 'order-plan'
type Loaded = { kind: 'pre-spec'; data: PreSpecDetail } | { kind: 'order-plan'; data: OrderPlanDetail }

export default function PreNoticeDetail({ kind }: { kind: Kind }) {
  const { id = '' } = useParams()
  const navigate = useNavigate()
  const from = useLocation().state?.preNoticeFrom
  const [attempt, retry] = useState(0)
  const [result, setResult] = useState<{ key: string; value: Loaded | null; error: string | null } | null>(null)
  const key = `${kind}:${id}:${attempt}`
  useEffect(() => {
    const controller = new AbortController()
    const load: Promise<Loaded> = kind === 'pre-spec'
      ? preNoticeApi.preSpec(id, controller.signal).then(data => ({ kind, data }))
      : preNoticeApi.orderPlan(id, controller.signal).then(data => ({ kind, data }))
    load.then(value => setResult({ key, value, error: null })).catch(error => {
      if (controller.signal.aborted) return
      setResult({ key, value: null, error: error instanceof ApiError ? error.message : '불러오지 못했습니다. 다시 시도해 주세요.' })
    })
    return () => controller.abort()
  }, [kind, id, key])
  const current = result?.key === key ? result : null
  const label = kind === 'pre-spec' ? '사전규격' : '발주계획'
  const title = current?.value ? current.value.kind === 'pre-spec' ? current.value.data.summary.title : current.value.data.summary.businessName : null
  useAssistantPage({ key: `pre-notice-${kind}-${id}`, label: title ? `${label} · ${title}` : label, suggestions: [] })

  return <div className="workspace-page pre-notice-detail mx-auto max-w-6xl px-5 pb-32 pt-8 sm:px-8">
    <button type="button" className="notice-api-back" onClick={() => from === 'detail' || from === 'list' ? navigate(-1) : navigate(`/notices?kind=${kind}`, { replace: true })}><ArrowLeft size={16} aria-hidden />{from === 'detail' ? '공고 상세로 돌아가기' : `${label} 목록`}</button>
    {!current ? <div role="status" className="notice-api-state">{label}을 불러오는 중</div>
      : current.error ? <div className="notice-api-state" role="alert"><p>{current.error}</p><div><button type="button" onClick={() => retry(value => value + 1)}>다시 시도</button></div></div>
      : current.value?.kind === 'pre-spec' ? <PreSpecBody data={current.value.data} />
      : current.value ? <OrderPlanBody data={current.value.data} /> : null}
  </div>
}

function Head({ kind, title, agency, facts }: { kind: string; title: string | null; agency: string; facts: { label: string; value: ReactNode; sub?: ReactNode; hot?: boolean }[] }) {
  return <header className="pre-notice-head">
    <p className="pre-notice-kind">{kind}</p>
    <h1 className="page-title pre-notice-title">{title || '사업명 확인 필요'}</h1>
    {agency && <p className="pre-notice-agency">{agency}</p>}
    <dl className="pre-notice-facts">{facts.map(fact => <div key={fact.label}><dt>{fact.label}</dt><dd className={fact.hot ? 'is-hot' : undefined}>{fact.value}</dd>{fact.sub && <dd className="pre-notice-fact-sub">{fact.sub}</dd>}</div>)}</dl>
  </header>
}

function Notices({ links }: { links: PreNoticeLink[] }) {
  return <section className="pre-notice-section">
    <h2>본공고</h2>
    {links.length ? <ul className="pre-notice-links">{links.map(link => <li key={link.noticeId}><Link to={`/notices/${encodeURIComponent(link.noticeId)}`}>{link.noticeNo ? `공고번호 ${link.noticeNo}` : '본공고 보기'}</Link></li>)}</ul>
      : <p className="pre-notice-none">아직 나오지 않음</p>}
  </section>
}

function PreSpecBody({ data }: { data: PreSpecDetail }) {
  const s = data.summary
  const due = opinionDue(s.opinionDeadlineAt)
  // 공고기관 · 수요기관이 같거나 하나뿐이면 이름만
  const agency = s.noticeAgencyName && s.demandAgencyName && s.noticeAgencyName !== s.demandAgencyName
    ? `공고기관 ${s.noticeAgencyName} · 수요기관 ${s.demandAgencyName}` : s.noticeAgencyName || s.demandAgencyName || ''
  return <>
    <Head kind="사전규격" title={s.title} agency={agency} facts={[
      { label: '배정예산', value: <NoticeAmountText amount={won(s.assignedBudget)} /> },
      { label: '의견등록 마감', value: due && !due.past ? due.text : formatNoticeDate(s.opinionDeadlineAt), sub: due && !due.past ? formatNoticeDate(s.opinionDeadlineAt) : due?.past ? '지남' : undefined, hot: !!due?.urgent },
      { label: '사업 구분', value: s.businessDivisionName || '확인 필요' },
      { label: '등록일', value: dayText(s.registeredAt) ?? '확인 필요', sub: s.changedAt && s.changedAt !== s.registeredAt ? `변경 ${dayText(s.changedAt)}` : undefined },
    ]} />
    <section className="pre-notice-section">
      <h2>첨부</h2>
      {data.attachments.length ? <ul className="pre-notice-files">{data.attachments.map(file => {
        const view = preSpecAttachmentState(file)
        return <li key={file.seq}>{view.sourceUrl ? <a href={view.sourceUrl} target="_blank" rel="noreferrer">첨부 {file.seq}</a> : <span>첨부 {file.seq}</span>}<span className="pre-notice-file-state">{view.label}</span></li>
      })}</ul> : <p className="pre-notice-none">제공된 첨부가 없습니다.</p>}
    </section>
    <Notices links={data.notices} />
  </>
}

function OrderPlanBody({ data }: { data: OrderPlanDetail }) {
  const s = data.summary
  const source = originalNoticeUrl(s.detailUrl)
  const method = [s.contractMethodName, PROCUREMENT_METHOD[s.procurementMethod]].filter(Boolean).join(' · ')
  return <>
    <Head kind="발주계획" title={s.businessName} agency={s.demandAgencyName ?? ''} facts={[
      { label: '발주 예정', value: planMonth(s.planYear, s.planMonth) ?? '확인 필요' },
      { label: '총액', value: <NoticeAmountText amount={won(s.totalAmount)} /> },
      { label: '계약 방법', value: method || '확인 필요' },
      { label: '공개일', value: dayText(s.publishedAt) ?? '확인 필요', sub: s.changedAt && s.changedAt !== s.publishedAt ? `변경 ${dayText(s.changedAt)}` : undefined },
    ]} />
    {(data.specificationText || data.usageText || data.remarks) && <section className="pre-notice-section">
      <h2>사업 내용</h2>
      <dl className="pre-notice-text">
        {data.specificationText && <div><dt>규격</dt><dd>{data.specificationText}</dd></div>}
        {data.usageText && <div><dt>용도</dt><dd>{data.usageText}</dd></div>}
        {data.remarks && <div><dt>비고</dt><dd>{data.remarks}</dd></div>}
      </dl>
    </section>}
    <Notices links={data.notices} />
    {source && <p className="pre-notice-source"><a href={source} target="_blank" rel="noreferrer">나라장터 원문</a></p>}
  </>
}
