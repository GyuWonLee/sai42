import { Search, SlidersHorizontal, X } from 'lucide-react'
import { useEffect, useMemo, useRef, useState } from 'react'
import { useSearchParams } from 'react-router'
import AgencyIdentity from '../../../shared/brand/AgencyIdentity'
import { Link } from '../../../shared/motion/NavigationMotion'
import { Dropdown } from '../../../shared/ui/Dropdown'
import { NoticeAmountText, NoticeQueryError, useNoticeGateway } from '../components/NoticeApiState'
import { noticeSort, type NoticeState, type NoticeScope } from '../api/noticeApi'
import { createNoticePager, NOTICE_FETCH_SIZE } from '../api/noticePaging'
import { useNoticeDeckRows } from '../hooks/useNoticeDeckRows'
import NoticeListResults, { NoticeListControls } from '../components/NoticeListResults'
import { noticePageHref } from '../api/noticeRuntime'
import NoticeFilters from '../components/NoticeFilters'
import ServerNoticeActions from '../components/ServerNoticeActions'
import { NoticeListTitle } from '../components/NoticeReadState'
import NoticeServiceScope from '../components/NoticeServiceScope'
import { BidNoticeHead } from '../components/NoticeListHead'
import NoticeListDeadline from '../components/NoticeListDeadline'
import NoticeListVerdict from '../components/NoticeListVerdict'
import { listNoticeKey } from '../lib/listNoticeAnalysis'
import { useNoticeVerdicts } from '../hooks/useNoticeVerdicts'
import '../styles/notices.css'
import '../styles/notice-api.css'

const STATES: NoticeState[] = ['OPEN', 'CLOSED', 'CANCELLED', 'UNKNOWN']
const FILTER_KEYS = ['status', 'industry', 'region', 'scope', 'deadlineFrom', 'deadlineTo'] as const
export default function NoticeApiList({ active, params, toolbar }: { active: boolean; params: URLSearchParams; toolbar: HTMLElement | null }) {
  const [, setParams] = useSearchParams()
  const [filtersOpen, setFiltersOpen] = useState(false)
  const filterCount = ['status', 'industry', 'region', 'scope'].reduce((count, key) => count + params.getAll(key).filter(Boolean).length, 0) + (params.get('deadlineFrom') || params.get('deadlineTo') ? 1 : 0)
  const { gateway, preview } = useNoticeGateway()
  const sort = noticeSort(params.get('sort'))
  const keyword = (params.get('keyword') ?? params.get('q') ?? '').trim()
  // 11-12: Enter 없이도 입력이 멈추고 0.4초 뒤에 검색한다. Enter·검색 단추는 기다리지 않고 바로
  const [text, setText] = useState(keyword)
  const [syncedKeyword, setSyncedKeyword] = useState(keyword)
  if (syncedKeyword !== keyword) {
    setSyncedKeyword(keyword)
    if (text.trim() !== keyword) setText(keyword)
  }
  const searchTimer = useRef<number | undefined>(undefined)
  useEffect(() => () => window.clearTimeout(searchTimer.current), [active])
  const changeQuery = (next: URLSearchParams, value = text.trim()) => {
    window.clearTimeout(searchTimer.current)
    for (const key of ['cursor', 'page', 'q']) next.delete(key)
    if (value) next.set('keyword', value)
    else next.delete('keyword')
    if (next.toString() !== params.toString()) setParams(next, { replace: true, preventScrollReset: true })
  }
  const applyKeyword = (value: string) => changeQuery(new URLSearchParams(params), value)
  const typeKeyword = (value: string) => {
    setText(value)
    window.clearTimeout(searchTimer.current)
    searchTimer.current = window.setTimeout(() => applyKeyword(value.trim()), 400)
  }
  const filterKey = new URLSearchParams([...params].filter(([key]) => FILTER_KEYS.some(filter => filter === key))).toString()
  const pager = useMemo(() => {
    const values = new URLSearchParams(filterKey)
    return createNoticePager(gateway, { keyword, sort, status: values.getAll('status').filter((value): value is NoticeState => STATES.includes(value as NoticeState)), industry: values.getAll('industry'), region: values.getAll('region'), scope: values.getAll('scope').filter((value): value is NoticeScope => ['IN_SERVICE_SCOPE', 'OUT_OF_SERVICE_SCOPE', 'REVIEW_REQUIRED'].includes(value)), deadlineFrom: values.get('deadlineFrom') || undefined, deadlineTo: values.get('deadlineTo') || undefined, size: NOTICE_FETCH_SIZE })
  }, [gateway, keyword, sort, filterKey])
  const result = useNoticeDeckRows(pager)
  const verdicts = useNoticeVerdicts(result.items, gateway, preview, active)
  const applyFilters = (filters: URLSearchParams) => {
    const next = new URLSearchParams(params)
    for (const key of FILTER_KEYS) {
      next.delete(key)
      for (const value of filters.getAll(key)) next.append(key, value)
    }
    changeQuery(next)
    setFiltersOpen(false)
  }
  return <>
    <NoticeListControls host={toolbar}>
      <div className="notice-toolbar notice-api-toolbar" role="group" aria-label="공고 조회 조건">
        <button type="button" className="notice-filter-trigger" aria-haspopup="dialog" aria-expanded={filtersOpen} onClick={() => setFiltersOpen(true)}>
          <SlidersHorizontal size={16} aria-hidden /><span>필터</span>
          {filterCount > 0 && <b>{filterCount}<span className="sr-only">개 조건 적용</span></b>}
        </button>
        <span className="notice-sort"><Dropdown label="정렬" value={sort} onChange={value => {
          const next = new URLSearchParams(params)
          next.set('sort', value)
          changeQuery(next)
        }} options={[
          { value: 'PUBLISHED_DESC', label: '최신 공고순' },
          { value: 'DEADLINE_ASC', label: '마감 임박순' },
          { value: 'AMOUNT_DESC', label: '추정가격 큰 순' },
        ]} /></span>
        <form role="search" aria-label="공고 찾기" className="notice-query" onSubmit={event => { event.preventDefault(); applyKeyword(text.trim()) }}>
          <label className="sr-only" htmlFor="notice-api-keyword">공고명·기관명</label>
          <input id="notice-api-keyword" name="keyword" value={text} onChange={event => typeKeyword(event.target.value)} maxLength={100} placeholder="공고명·기관명" autoComplete="off" />
          {text && <button type="button" aria-label="검색 조건 지우기" onClick={() => { setText(''); applyKeyword('') }}><X size={16} /></button>}
          <button type="submit" aria-label="검색"><Search size={16} /></button>
        </form>
      </div>
    </NoticeListControls>
    {filtersOpen && <NoticeFilters initial={params} preview={preview} onApply={applyFilters} onClose={() => setFiltersOpen(false)} />}
    <NoticeListResults {...result} active={active}>
      <div className="notice-table notice-bid-table">
        <table aria-label="입찰공고 목록">
          <BidNoticeHead />
          <tbody>{result.items.map(notice => {
          const issuer = notice.organization?.trim()
          const rowKey = listNoticeKey(notice)
          const row = verdicts.known[rowKey]
          return <tr key={notice.noticeId} className="notice-row" data-notice-status={notice.status}>
            <td className="bid-issuer">
              <div className="notice-row-issuer">
                {issuer ? <AgencyIdentity name={issuer} size="compact" /> : <span>발주기관 확인 필요</span>}
              </div>
            </td>
            <td className="bid-title">
              <p className="notice-row-title"><Link to={noticePageHref(`/notices/${notice.noticeId}`, params)} className="notice-row-link">
                <NoticeListTitle noticeId={notice.noticeId} versionId={notice.currentVersionId} disabled={preview} unread={notice.unread}>{notice.title || '공고명 확인 필요'}</NoticeListTitle>
              </Link></p>
              <p className="notice-row-meta">
                <NoticeServiceScope scope={notice.serviceScope} />
              </p>
            </td>
            <td className="bid-analysis">
              {verdicts.companyId && row && <NoticeListVerdict key={`${verdicts.scope}:${rowKey}`} noticeId={notice.noticeId} title={notice.title || '이 공고'} companyId={verdicts.companyId} candidate={verdicts.candidate} row={row} onUpdate={(targetId, verdict) => verdicts.update(rowKey, targetId, verdict)} />}
            </td>
            <td className="bid-budget"><span className="notice-row-budget"><NoticeAmountText amount={notice.amount} /></span></td>
            <NoticeListDeadline notice={notice} />
            <td className="bid-save"><div className="notice-row-save"><ServerNoticeActions noticeId={notice.noticeId} compact disabled={preview} listedSaved={notice.saved} /></div></td>
          </tr>
        })}</tbody>
        </table>
        {result.loading && <div role="status" className="notice-api-state">공고를 불러오는 중</div>}
        {!result.loading && !result.hasResults && !result.error && <div className="notice-api-state"><p>조건에 맞는 공고가 없습니다.</p>{keyword && <button type="button" onClick={() => { setText(''); applyKeyword('') }}>검색 초기화</button>}</div>}
      </div>
      {result.error && <NoticeQueryError error={result.error} retry={result.retry} />}
    </NoticeListResults>
  </>
}
