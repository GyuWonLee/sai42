import { Search, X } from 'lucide-react'
import { useEffect, useMemo, useRef, useState } from 'react'
import { useSearchParams } from 'react-router'
import { Link } from '../../../shared/motion/NavigationMotion'
import { ApiError } from '../../../shared/api/httpClient'
import { NoticeAmountText } from '../components/NoticeApiState'
import { preNoticeApi, type OrderPlanSummary, type PreSpecSummary } from '../api/preNoticeApi'
import { formatNoticeDate } from '../api/noticeApi'
import { createNoticeListPager, NOTICE_FETCH_SIZE } from '../api/noticePaging'
import { useNoticeDeckRows } from '../hooks/useNoticeDeckRows'
import NoticeListResults, { NoticeListControls } from '../components/NoticeListResults'
import { opinionDue, planMonth, won, type NoticeKind } from '../lib/preNoticePresentation'
import '../styles/notices.css'
import '../styles/notice-api.css'

/*
 * 전체 공고 › 사전규격 · 발주계획 탭(NTC-009, 11-12). 서버는 검색어 · 커서만 받는다(필터 · 정렬 없음).
 * 판정 · 저장은 공고(입찰공고)에만 있어 이 목록에는 칸을 두지 않는다
 */
type Row = PreSpecSummary | OrderPlanSummary

export default function PreNoticeList({ kind, active, params, toolbar }: { kind: Exclude<NoticeKind, 'bid'>; active: boolean; params: URLSearchParams; toolbar: HTMLElement | null }) {
  const [, setParams] = useSearchParams()
  const keyword = (params.get('keyword') ?? '').trim()
  const [text, setText] = useState(keyword)
  const [syncedKeyword, setSyncedKeyword] = useState(keyword)
  if (syncedKeyword !== keyword) { setSyncedKeyword(keyword); if (text.trim() !== keyword) setText(keyword) }
  const timer = useRef<number | undefined>(undefined)
  useEffect(() => () => window.clearTimeout(timer.current), [active])
  const applyKeyword = (value: string) => {
    window.clearTimeout(timer.current)
    setParams(prev => { const next = new URLSearchParams(prev); next.delete('page'); next.delete('keyword'); if (value) next.set('keyword', value); return next }, { replace: true, preventScrollReset: true })
  }
  const typeKeyword = (value: string) => { setText(value); window.clearTimeout(timer.current); timer.current = window.setTimeout(() => applyKeyword(value.trim()), 400) }

  const pager = useMemo(() => {
    const fetchList = kind === 'pre-spec' ? preNoticeApi.preSpecs : preNoticeApi.orderPlans
    return createNoticeListPager<Row>((cursor, signal) => fetchList({ keyword, size: NOTICE_FETCH_SIZE }, cursor, signal), row => row.id)
  }, [kind, keyword])
  const state = useNoticeDeckRows(pager)
  const label = kind === 'pre-spec' ? '사전규격' : '발주계획'

  return <>
    <NoticeListControls host={toolbar}>
      <div className="notice-toolbar notice-api-toolbar" role="group" aria-label={`${label} 조회 조건`}>
        <form role="search" aria-label={`${label} 찾기`} className="notice-query" onSubmit={event => { event.preventDefault(); applyKeyword(text.trim()) }}>
          <label className="sr-only" htmlFor="pre-notice-keyword">사업명·기관명</label>
          <input id="pre-notice-keyword" name="keyword" value={text} onChange={event => typeKeyword(event.target.value)} maxLength={100} placeholder="사업명·기관명" autoComplete="off" />
          {text && <button type="button" aria-label="검색 조건 지우기" onClick={() => { setText(''); applyKeyword('') }}><X size={16} /></button>}
          <button type="submit" aria-label="검색"><Search size={16} /></button>
        </form>
      </div>
    </NoticeListControls>
    <NoticeListResults {...state} active={active}>
      <div className="notice-table pre-notice-table">

        <ul>{state.items.map(row => row.kind === 'PRE_SPEC' ? <PreSpecRow key={row.id} row={row} /> : <OrderPlanRow key={row.id} row={row} />)}</ul>
        {state.loading && <div role="status" className="notice-api-state">{label}을 불러오는 중</div>}
        {!state.loading && !state.hasResults && !state.error && <div className="notice-api-state"><p>조건에 맞는 {label}이 없습니다.</p>{keyword && <button type="button" onClick={() => { setText(''); applyKeyword('') }}>검색 초기화</button>}</div>}
      </div>
      {state.error && <div className="notice-api-state" role="alert"><p>{state.error instanceof ApiError ? state.error.message : '목록을 불러오지 못했습니다. 다시 시도해 주세요.'}</p><div><button type="button" onClick={state.retry}>다시 시도</button></div></div>}
    </NoticeListResults>
  </>
}

/** 본공고 칸: 이어진 공고가 있으면 첫 공고로, 없으면 '아직 없음' */
function Linked({ ids }: { ids: string[] }) {
  return <span className="pre-notice-linked">{ids.length ? <Link to={`/notices/${encodeURIComponent(ids[0])}`}>본공고 보기{ids.length > 1 ? ` 외 ${ids.length - 1}건` : ''}</Link> : <span>아직 없음</span>}</span>
}

function PreSpecRow({ row }: { row: PreSpecSummary }) {
  const due = opinionDue(row.opinionDeadlineAt)
  return <li className="notice-row pre-notice-row">
    <div className="notice-row-main">
      <p className="notice-row-title"><Link to={`/notices/pre-specs/${encodeURIComponent(row.id)}`} state={{ preNoticeFrom: 'list' }} className="notice-row-link"><span>{row.title || '사업명 확인 필요'}</span></Link></p>
      <p className="notice-row-meta">{row.noticeAgencyName || row.demandAgencyName || '기관 확인 필요'}</p>
    </div>
    <b className="notice-row-budget"><NoticeAmountText amount={won(row.assignedBudget)} /></b>
    <div className="notice-row-due">
      {due && <span className="notice-row-deadline-heading"><span data-urgent={due.urgent || undefined} className="pre-notice-dday">{due.text}</span></span>}
      {row.opinionDeadlineAt ? <b data-urgent={due?.urgent || undefined}><time dateTime={row.opinionDeadlineAt}>{formatNoticeDate(row.opinionDeadlineAt)}</time></b> : <span>마감 확인 필요</span>}
    </div>
    <Linked ids={row.linkedNoticeIds} />
  </li>
}

function OrderPlanRow({ row }: { row: OrderPlanSummary }) {
  const meta = [row.demandAgencyName || '수요기관 확인 필요', row.contractMethodName].filter(Boolean).join(' · ')
  return <li className="notice-row pre-notice-row">
    <div className="notice-row-main">
      <p className="notice-row-title"><Link to={`/notices/order-plans/${encodeURIComponent(row.id)}`} state={{ preNoticeFrom: 'list' }} className="notice-row-link"><span>{row.businessName || '사업명 확인 필요'}</span></Link></p>
      <p className="notice-row-meta">{meta}</p>
    </div>
    <b className="notice-row-budget pre-notice-month">{planMonth(row.planYear, row.planMonth) ?? '확인 필요'}</b>
    <b className="notice-row-due pre-notice-total"><NoticeAmountText amount={won(row.totalAmount)} /></b>
    <Linked ids={row.linkedNoticeIds} />
  </li>
}
