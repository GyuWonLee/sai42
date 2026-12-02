import { Check, ChevronDown } from 'lucide-react'
import { useEffect, useState, type ReactNode } from 'react'
import { ApiError } from '../../../shared/api/httpClient'
import { Button, buttonClass } from '../../../shared/ui/Button'
import { NavLink } from 'react-router'
import { showToast } from '../../../shared/ui/Toast'
import { Dropdown } from '../../../shared/ui/Dropdown'
import type { SubmittedDocumentType } from '../../auth/api/verificationApi'
import type { AutoCheckFailure } from '../../auth/lib/verification'
import type { AffiliationStatus } from '../../auth/lib/verificationRequests'
import { AFFILIATION_REJECT_REASONS, CLAIM_REJECT_REASONS, RESUBMIT_REASONS } from '../data/admin'
import {
  decideAdminClaim, decideAffiliation, fetchOperatorDocument, getOperatorRequest, getOperatorSummary, getStructuringStatus, listAuditLogs, listOperatorCompanies, listOperatorRequests, listReanalysisDispatches, requeueReanalysisDispatch, retryDisposal,
  type AuditLog, type ClaimantConnection, type Disposal, type DispatchStatus, type OperatorCompany, type OperatorDetail, type OperatorListItem, type ReanalysisDispatch, type RequestType, type StructuringStatus,
} from '../api/operatorApi'

/*
 * 운영자 화면 — 서버(BE1 운영자 API, 11-08). 요약 · 소속 확인 · 이의제기 · 가입 회사.
 * 목록에서 [열기]를 누르면 상세를 받으면서 그 요청을 내가 맡는다(다른 운영자가 맡았으면 409, 열 수 없음).
 * 서류는 누르면 새 탭에서 원본을 연다(내려받기 없음, 연 기록은 서버 감사 로그에 남는다).
 * 처리는 상세의 version으로 보내고, 그사이 바뀌었으면 412라 상세를 다시 받는다
 */
const STATUS_LABEL: Record<AffiliationStatus, string> = { DOCUMENTS_REQUIRED: '서류 제출 대기', OPERATOR_REVIEW_PENDING: '검토 대기', RESUBMISSION_REQUIRED: '재제출 요청', APPROVED: '승인', REJECTED: '반려', WITHDRAWN: '철회', SUPERSEDED: '대체됨', EXPIRED: '만료' }
// 상태 묶음 3개(11-09): 지금 처리할 것 · 신청자를 기다리는 것 · 끝난 것. 서버는 상태를 하나씩만 걸러서 묶음마다 상태별로 받아 합친다
type Filter = 'pending' | 'waiting' | 'ended'
// 이름(11-09 1안): 대기 = 운영자가 볼 차례 · 보완 = 신청자가 서류를 다시 낼 차례 · 종료 = 승인 · 반려 · 철회 · 만료 · 대체
const FILTERS: { value: Filter; label: string; empty: string; statuses: AffiliationStatus[] }[] = [
  { value: 'pending', label: '대기', empty: '대기 중인', statuses: ['OPERATOR_REVIEW_PENDING'] },
  { value: 'waiting', label: '보완', empty: '보완 중인', statuses: ['RESUBMISSION_REQUIRED', 'DOCUMENTS_REQUIRED'] },
  { value: 'ended', label: '종료', empty: '종료된', statuses: ['APPROVED', 'REJECTED', 'WITHDRAWN', 'EXPIRED', 'SUPERSEDED'] },
]
const DISPOSAL_LABEL: Record<Disposal['status'], string> = { NOT_REQUIRED: '파기 대상 아님', PENDING: '파기 대기', PROCESSING: '파기 중', SUCCEEDED: '파기 완료', FAILED: '파기 실패' }
const DOC_LABEL: Record<SubmittedDocumentType, string> = { BUSINESS_LICENSE: '사업자등록증', EMPLOYMENT_EVIDENCE: '재직 증빙' }
// 신청자가 이 회사와 어떤 사이인지(이의제기 상세 '회사 소속')
const CONNECTION_LABEL: Record<ClaimantConnection, string> = { MEMBER: '회원', JOIN_APPROVAL_PENDING: '가입 승인 대기', JOIN_REJECTED: '가입 반려됨', UNLINKED: '없음', ADMIN: '이미 관리자', OTHER_COMPANY: '다른 회사 회원', OTHER: '그 밖의 연결' }
// 사업자번호 220-81-62517(대기 상세의 제출 서류 줄에서만 서류와 대조)
const bizNo = (no: string) => (/^\d{10}$/.test(no) ? `${no.slice(0, 3)}-${no.slice(3, 5)}-${no.slice(5)}` : no)
// 가입 회사 표의 '관리자' 칸. 있음이 아닌 것(후보만 · 없음)만 굵게
const COMPANY_STATUS: Record<OperatorCompany['verificationStatus'], string> = { ADMIN_CONFIRMED: '있음', CANDIDATE_ONLY: '후보만', NO_ADMIN: '없음', NO_MEMBER: '회원 없음' }
const day = (iso: string) => new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', month: 'long', day: 'numeric' }).format(new Date(iso))
const kst = (iso: string | null | undefined) => (iso ? new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', month: 'long', day: 'numeric', hour: '2-digit', minute: '2-digit', hour12: false }).format(new Date(iso)) : '')
// 운영자 화면용 짧은 이유(11-09). 가입하는 사람이 보는 긴 문장(AUTO_CHECK_REASON)은 그대로 둔다
const AUTO_SHORT: Record<AutoCheckFailure, string> = { FREE_EMAIL: '개인 메일', HOMEPAGE_NOT_FOUND: '회사 홈페이지 정보 없음', DOMAIN_MISMATCH: '이메일과 홈페이지 도메인 다름', API_ERROR: '공공 자료 조회 오류' }
const autoReason = (code: string | null | undefined) => (code ? AUTO_SHORT[code as AutoCheckFailure] ?? code : '')
// 주 동작(승인 · 인정 · 보내기 · 다시 보내기)도 공통 단추로(옆의 재제출 요청 · 반려와 글자 크기 · 모서리를 맞춘다)
const primary = buttonClass('fill', 'md')
const failText = (error: unknown, fallback: string) => (error instanceof ApiError ? error.message : fallback)

export type OperatorSection = 'aff' | 'claim' | 'companies' | 'reanalysis' | 'structuring'
const MENU: { group: string; items: { to: string; section: OperatorSection; label: string }[] }[] = [
  { group: '요청 처리', items: [{ to: '/admin', section: 'aff', label: '소속 확인' }, { to: '/admin/claims', section: 'claim', label: '이의제기' }] },
  { group: '회사', items: [{ to: '/admin/companies', section: 'companies', label: '가입 회사' }, { to: '/admin/reanalysis', section: 'reanalysis', label: '재분석 요청' }] },
  { group: '공고', items: [{ to: '/admin/structuring', section: 'structuring', label: '처리 현황' }] },
]

/**
 * 운영자 화면(11-09 1안): 왼쪽 메뉴에서 요청 처리(소속 확인 · 이의제기)와 회사(가입 회사)를 묶음 이름으로 나눈다.
 * 소속 확인 · 이의제기 옆 숫자는 그 종류의 대기 수. 요약 API는 두 종류를 합쳐 세서(11-09) 목록 API로 따로 센다.
 * 휴대폰에서는 메뉴가 위에 가로 한 줄로 온다(묶음 이름은 숨김)
 */
export default function OperatorServer({ section }: { section: OperatorSection }) {
  const [pending, setPending] = useState<{ aff?: number; claim?: number }>({})
  const [disposalFailed, setDisposalFailed] = useState(0)
  const load = () => {
    void Promise.all([listOperatorRequests({ status: 'OPERATOR_REVIEW_PENDING' }, 'AFFILIATION'), listOperatorRequests({ status: 'OPERATOR_REVIEW_PENDING' }, 'ADMIN_CLAIM')])
      .then(([aff, claim]) => setPending({ aff: aff.length, claim: claim.length })).catch(() => undefined)
    void getOperatorSummary().then((s) => setDisposalFailed(s.disposalFailed)).catch(() => undefined)
  }
  // 메뉴를 옮길 때마다 다시 센다(처음 한 번만 세면 그사이 들어온 요청이 숫자에 안 잡힘)
  useEffect(load, [section]) // eslint-disable-line react-hooks/exhaustive-deps
  return (
    <div className="flex flex-col gap-6 md:flex-row md:gap-10">
      {/* 휴대폰: 메뉴가 화면보다 길면 글자를 꺾지 않고 옆으로 밀어 본다 */}
      <nav aria-label="운영 메뉴" className="-mx-5 flex gap-1 overflow-x-auto px-5 sm:-mx-8 sm:px-8 md:mx-0 md:w-44 md:shrink-0 md:flex-col md:gap-0 md:overflow-visible md:px-0">
        {MENU.map((m, i) => (
          <div key={m.group} className="contents md:block">
            {/* 묶음 이름은 굵고 진하게(제목), 그 아래 항목은 한 단계 들여쓰고 한 단계 작게(11-09). 묶음 사이는 넓게 */}
            <p className={`hidden px-3 pb-1.5 text-[15px] font-bold text-ink md:block ${i ? 'md:mt-8' : ''}`}>{m.group}</p>
            {m.items.map((it) => {
              const count = it.section === 'aff' ? pending.aff : it.section === 'claim' ? pending.claim : undefined
              return (
                <NavLink key={it.to} to={it.to} end className={({ isActive }) => `flex shrink-0 items-center justify-between gap-3 whitespace-nowrap rounded-md px-3 py-2 text-[15px] md:ml-3 md:text-[14px] ${isActive ? 'bg-mist font-semibold text-ink' : 'text-muted hover:text-ink'}`}>
                  {it.label}{count !== undefined && <span className="tabular-nums">{count}</span>}
                </NavLink>
              )
            })}
          </div>
        ))}
      </nav>
      <div className="min-w-0 flex-1">
        {/* 파기 실패는 서버가 다시 시도하니 평소엔 숨기고, 있을 때만 한 줄 */}
        {(section === 'aff' || section === 'claim') && disposalFailed > 0 && <p role="status" className="mb-4 text-[14px] text-hot">서류 파기 실패 {disposalFailed}건 · 서버가 다시 파기하고 있습니다. 계속되면 저장소를 확인합니다.</p>}
        {section === 'companies' ? <Companies /> : section === 'reanalysis' ? <Reanalysis /> : section === 'structuring' ? <Structuring /> : <Requests key={section} type={section === 'aff' ? 'AFFILIATION' : 'ADMIN_CLAIM'} onChanged={load} onPending={(n) => setPending((p) => ({ ...p, [section]: n }))} />}
      </div>
    </div>
  )
}

// 이의제기는 승인 · 반려 대신 인정 · 기각이라 부른다
const statusLabel = (type: RequestType, s: AffiliationStatus) => (type === 'ADMIN_CLAIM' && s === 'APPROVED' ? '인정' : type === 'ADMIN_CLAIM' && s === 'REJECTED' ? '기각' : STATUS_LABEL[s])
const ALL_STATUSES = FILTERS.flatMap((f) => f.statuses)
// 요청 표 칸: 신청자 · 회사 · 날짜 · 상태 · 꺽쇠
const REQUEST_COLS = 'md:grid-cols-[minmax(0,1.1fr)_minmax(0,1fr)_132px_minmax(0,1.5fr)_20px] md:gap-x-10'
const OPEN_STATUSES: AffiliationStatus[] = ['OPERATOR_REVIEW_PENDING', 'RESUBMISSION_REQUIRED', 'DOCUMENTS_REQUIRED']
// 승인 사유: 자동 확인 통과(MATCHED)면 자동 확인, 아니면 운영자가 서류를 보고 승인한 것. 이의제기 인정은 늘 서류라 붙이지 않는다
const approvedBy = (type: RequestType, it: OperatorListItem) => (type === 'AFFILIATION' && it.status === 'APPROVED' ? (it.autoResultReason === 'MATCHED' ? '자동 확인' : '서류 확인') : null)
// 종료 까닭을 목록 줄에(11-10: closeReason. 예전 서버면 상태로 가름)
const CLOSE_NOTE: Record<string, string> = { FIRST_ADMIN_CONFIRMED: '다른 후보가 관리자로 확인됨', ADMIN_CLAIM_ACCEPTED: '다른 이의제기가 인정됨', ADMIN_CHANGED: '대상 관리자가 바뀜', SUBMISSION_DEADLINE_PASSED: '제출 기한 지남', USER_WITHDRAWN: '신청자 탈퇴' }
const endNote = (type: RequestType, it: OperatorListItem) => (it.closeReason ? CLOSE_NOTE[it.closeReason] ?? null : it.status === 'SUPERSEDED' ? (type === 'AFFILIATION' ? '다른 후보가 관리자로 확인됨' : '다른 이의제기가 인정됨') : it.status === 'EXPIRED' ? '제출 기한 지남' : null)
// '날짜' 칸(11-10): 상태별로 그 상태가 된 때. 대기 = 제출, 보완 = 기한(+재제출 요청한 날), 종료 = 끝난 날
const dateNote = (it: OperatorListItem) => {
  if (it.status === 'OPERATOR_REVIEW_PENDING') return it.submittedAt ? `${day(it.submittedAt)} 제출` : '–'
  if (it.status === 'RESUBMISSION_REQUIRED') return [it.documentsDueAt && `${day(it.documentsDueAt)}까지 제출`, it.reviewedAt && `${day(it.reviewedAt)} 재제출 요청`].filter(Boolean).join(' · ') || '–'
  if (it.status === 'DOCUMENTS_REQUIRED') return it.documentsDueAt ? `${day(it.documentsDueAt)}까지 제출` : '–'
  const end = it.closedAt ?? it.reviewedAt
  // 끝난 결과(승인 · 반려 …)는 상태 칸에 굵게 쓰고 여기는 날짜만
  return end ? day(end) : it.submittedAt ? `${day(it.submittedAt)} 제출` : '–'
}
// 끝난 요청은 줄에 다 보여서 펼치지 않는다. 서류를 아직 못 지운 건만 펼친다('지금 다시 지우기')
const expandable = (it: OperatorListItem) => OPEN_STATUSES.includes(it.status) || it.disposalStatus === 'PENDING' || it.disposalStatus === 'FAILED'

function Requests({ type, onChanged, onPending }: { type: RequestType; onChanged: () => void; onPending: (count: number) => void }) {
  const [filter, setFilter] = useState<Filter>('pending')
  // 종료 안 세부 상태(승인 · 반려 · 철회 · 만료 · 대체됨). null = 종료 전체
  const [endedStatus, setEndedStatus] = useState<AffiliationStatus | null>(null)
  // 상태별 목록을 한 번에 받아 두고 숫자 · 거르기는 화면에서 한다(서버는 상태를 하나씩만 거름)
  const [byStatus, setByStatus] = useState<Partial<Record<AffiliationStatus, OperatorListItem[]>> | null>(null)
  const [failed, setFailed] = useState<string | null>(null)
  // 펼친 요청들(여러 개를 같이 펼칠 수 있다, 11-09)
  const [opened, setOpened] = useState<string[]>([])
  const toggle = (id: string) => setOpened((o) => (o.includes(id) ? o.filter((x) => x !== id) : [...o, id]))
  const group = FILTERS.find((f) => f.value === filter)!
  const count = (statuses: AffiliationStatus[]) => statuses.reduce((n, st) => n + (byStatus?.[st]?.length ?? 0), 0)
  // 날짜 칸과 같은 기준으로 최근 순: 진행 중은 제출(없으면 제출 기한), 끝난 건 끝난 날
  const at = (it: OperatorListItem) => (OPEN_STATUSES.includes(it.status) ? null : it.closedAt ?? it.reviewedAt) ?? it.submittedAt ?? it.documentsDueAt ?? ''
  const shown = filter === 'ended' && endedStatus ? [endedStatus] : group.statuses
  const items = byStatus && shown.flatMap((st) => byStatus[st] ?? []).sort((x, y) => at(y).localeCompare(at(x)))
  const load = () => {
    setFailed(null)
    return Promise.all(ALL_STATUSES.map((status) => listOperatorRequests({ status }, type).then((list) => [status, list] as const)))
      // 목록을 받은 김에 왼쪽 메뉴의 대기 수도 같은 값으로 맞춘다
      .then((pairs) => { setByStatus(Object.fromEntries(pairs)); onPending(pairs.find(([st]) => st === 'OPERATOR_REVIEW_PENDING')?.[1].length ?? 0) })
      .catch((e) => setFailed(failText(e, '목록을 불러오지 못했습니다.')))
  }
  useEffect(() => { setByStatus(null); void load() }, [type]) // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => { setOpened([]) }, [filter, endedStatus])
  // 반려 · 기각 사유는 목록의 reason(11-10). 상세를 따로 열지 않아 감사 기록에 열람이 쌓이지 않는다
  const changed = () => { void load(); onChanged() }
  // 종료 세부(B안, 11-09): 바탕 없이 글자만. 고른 것만 진하고 굵게(왼쪽 메뉴의 바탕 선택과 겹치지 않게). 대체됨도 늘 보인다
  const sub = (on: boolean) => `text-[13px] ${on ? 'font-semibold text-ink' : 'text-faint hover:text-muted'}`
  return (
    <section>
      <div role="radiogroup" aria-label="상태" className="flex flex-wrap gap-1.5">
        {FILTERS.map((f) => (
          <button key={f.value} type="button" role="radio" aria-checked={filter === f.value} onClick={() => { setFilter(f.value); setEndedStatus(null) }} className={`h-8 rounded-md border px-3 text-[13px] font-semibold ${filter === f.value ? 'border-ink bg-ink text-white' : 'border-line bg-white text-muted hover:text-ink'}`}>
            {f.label}{byStatus && <span className="ml-1.5 tabular-nums">{count(f.statuses)}</span>}
          </button>
        ))}
      </div>
      {/* 종료를 고르면 그 안을 한 단계 작은 글자 버튼으로 거른다 */}
      {filter === 'ended' && (
        <div role="radiogroup" aria-label="종료 종류" className="mt-3 flex flex-wrap items-center gap-x-2 gap-y-1">
          {([null, ...group.statuses] as (AffiliationStatus | null)[]).map((st, i) => (
            <span key={st ?? 'all'} className="flex items-center gap-x-2">
              {i > 0 && <span aria-hidden className="text-[13px] text-faint">·</span>}
              <button type="button" role="radio" aria-checked={endedStatus === st} onClick={() => setEndedStatus(st)} className={sub(endedStatus === st)}>{st ? statusLabel(type, st) : '전체'} <span className="tabular-nums">{count(st ? [st] : group.statuses)}</span></button>
            </span>
          ))}
        </div>
      )}
      {/* 11-09: 자료함과 같은 장부 모양(카드 · 둥근 상자 없이 굵은 머리줄, 줄 사이 가는 선) */}
      <div className="ledger-sheet mt-3">
        {failed ? <p role="alert" className="py-6 text-[15px] text-hot">{failed}</p>
          : !items ? <p className="py-6 text-[15px] text-muted">불러오는 중입니다.</p>
          : !items.length ? <p className="py-6 text-[15px] text-muted">{endedStatus ? `${statusLabel(type, endedStatus).replace(/됨$/, '')}된` : group.empty} {type === 'AFFILIATION' ? '소속 확인 요청' : '이의제기'}이 없습니다.</p>
          : <div role="table" aria-label={type === 'AFFILIATION' ? '소속 확인 요청' : '이의제기'}>
            {/* 가입 회사처럼 칸을 나눈 표(11-09 A안). 휴대폰은 칸 이름을 붙여 쌓는다. 마지막 칸은 펼치기 꺽쇠 자리 */}
            <div role="row" className={`ledger-sheet-head hidden gap-4 md:grid ${REQUEST_COLS}`}>
              <span role="columnheader">신청자</span><span role="columnheader">회사</span><span role="columnheader">날짜</span><span role="columnheader">상태</span><span aria-hidden />
            </div>
            <ul className="ledger-sheet-rows">{items.map((it) => {
              // 상태 · 승인 사유 · 종료 까닭 · 반려 사유를 한 줄에 ' · '로 잇는다(11-09)
              // 결과(승인 · 반려 · 재제출 요청 …)만 굵게, 까닭은 보통 굵기로 뒤에(11-12: 사유가 결과보다 진하던 문제)
              const label = !OPEN_STATUSES.includes(it.status) || shown.length > 1 ? statusLabel(type, it.status) : null
              const note = [approvedBy(type, it), endNote(type, it), it.status === 'REJECTED' ? it.reason : null].filter(Boolean).join(' · ')
              const status = label || note
              // 자동 확인이 안 된 이유는 운영자가 서류를 검토하는 까닭이라 진행 중인 요청에만. 서류를 내면 method가 MANUAL로 바뀌므로 method로 거르지 않는다
              const autoFail = OPEN_STATUSES.includes(it.status) && it.autoResultReason && it.autoResultReason !== 'MATCHED' ? `자동 확인 안 됨 · ${autoReason(it.autoResultReason)}` : null
              const open = opened.includes(it.verificationId)
              const cells = (
                <>
                  <span role="cell" className="col-span-2 min-w-0 md:col-span-1">
                    <span className="block truncate text-[15px] font-semibold">{it.requester.name}</span>
                    <span className="block truncate text-[13px] text-faint">{it.requester.email}</span>
                  </span>
                  <span role="cell" className="min-w-0 truncate"><span className="text-faint md:hidden">회사 </span>{it.company.name}</span>
                  <span role="cell" className="tabular-nums text-muted"><span className="text-faint md:hidden">날짜 </span>{dateNote(it)}</span>
                  <span role="cell" className="col-span-2 min-w-0 md:col-span-1">
                    {status && <span className="block">{label && <span className="font-semibold">{label}</span>}{label && note && ' · '}{note}</span>}
                    {autoFail && <span className="block text-[13px] text-muted">{autoFail}</span>}
                    {it.disposalStatus === 'FAILED' && <span className="block text-[13px] text-hot">제출 서류를 지우지 못했습니다</span>}
                    {!status && !autoFail && it.disposalStatus !== 'FAILED' && <span className="text-faint">–</span>}
                  </span>
                </>
              )
              const grid = `grid w-full grid-cols-2 items-baseline gap-x-4 gap-y-1 py-3.5 text-left text-[14px] ${REQUEST_COLS}`
              return (
                <li key={it.verificationId} className="relative">
                  {/* 펼칠 것이 있는 줄만 토글(끝난 요청은 줄에 다 보여서 펼치지 않음). 여러 줄을 같이 펼칠 수 있다 */}
                  {expandable(it)
                    ? <button type="button" aria-expanded={open} onClick={() => toggle(it.verificationId)} className={grid}>{cells}<ChevronDown aria-hidden className={`absolute right-0 top-4 size-5 text-faint transition-transform md:static md:self-center ${open ? 'rotate-180' : ''}`} /></button>
                    : <div role="row" className={grid}>{cells}<span aria-hidden className="hidden md:block" /></div>}
                  {/* 펼칠 수 없는 줄은 예전에 펼쳐 둔 상태가 남아 있어도 상세를 그리지 않는다(빈 상세의 윗선만 남던 문제) */}
                  {open && expandable(it) && <div className="pb-4"><Detail id={it.verificationId} onChanged={changed} /></div>}
                </li>
              )
            })}</ul>
          </div>}
      </div>
    </section>
  )
}

/** 요청 상세와 처리. 처음 열 때 이 운영자가 맡는다 */
function Detail({ id, onChanged }: { id: string; onChanged: () => void }) {
  const [view, setView] = useState<OperatorDetail | null>(null)
  const [failed, setFailed] = useState<string | null>(null)
  const [mode, setMode] = useState<'reject' | 'resubmit' | 'accept' | null>(null)
  const [sending, setSending] = useState(false)
  // 처리하면 처리 기록을 다시 받는다
  const [trailKey, setTrailKey] = useState(0)
  const load = () => getOperatorRequest(id).then(setView).catch((e) => setFailed(failText(e, '요청을 열지 못했습니다.')))
  useEffect(() => { void load() }, [id]) // eslint-disable-line react-hooks/exhaustive-deps
  if (failed) return <p role="alert" className="mt-3 text-[14px] text-hot">{failed}</p>
  if (!view) return <p className="mt-3 text-[14px] text-muted">요청을 여는 중입니다.</p>
  const claim = view.requestType === 'ADMIN_CLAIM'
  const decidable = view.status === 'OPERATOR_REVIEW_PENDING' && view.assignment === 'ME'
  // 이의제기 인정 불가: 신청 뒤 관리자가 바뀜(sameAdmin=false, 서버도 409) · 신청자가 다른 회사 회원
  // 관리자가 바뀐 건은 재제출로도 풀리지 않아 기각만 남긴다(서버가 자동으로 닫지 않음, BE 요청 11-09)
  const adminChanged = claim && !!view.adminClaim && !view.adminClaim.sameAdmin
  const acceptBlock = adminChanged ? '신청 뒤 관리자가 바뀌어 인정할 수 없습니다.' : claim && view.adminClaim?.claimantConnection === 'OTHER_COMPANY' ? '신청자가 다른 회사 회원이라 인정할 수 없습니다.' : null
  const ended = !['DOCUMENTS_REQUIRED', 'OPERATOR_REVIEW_PENDING', 'RESUBMISSION_REQUIRED'].includes(view.status)
  const retry = async () => {
    setSending(true)
    try { const disposal = await retryDisposal(view.verificationId); setView({ ...view, disposal }); showToast(disposal.status === 'SUCCEEDED' ? '서류를 지웠습니다.' : '다시 지우지 못했습니다. 서버가 자동으로 다시 시도합니다.'); onChanged() }
    catch (error) { showToast(failText(error, '다시 지우지 못했습니다.')) } finally { setSending(false) }
  }
  const send = async (work: () => Promise<OperatorDetail>, done: string) => {
    setSending(true)
    try { setView(await work()); setMode(null); showToast(done); onChanged(); setTrailKey((k) => k + 1) }
    catch (error) {
      // 412: 그사이 바뀜 · 409: 이미 끝났거나 다른 운영자 담당 → 다시 받아 지금 상태를 보여 준다
      if (error instanceof ApiError && (error.status === 412 || error.status === 409)) void load()
      showToast(failText(error, '처리하지 못했습니다. 잠시 뒤 다시 시도해 주십시오.'))
    } finally { setSending(false) }
  }
  const openDoc = async (documentId: string) => {
    const tab = window.open('', '_blank')
    try {
      const url = URL.createObjectURL(await fetchOperatorDocument(view.verificationId, documentId))
      if (tab) tab.location.href = url; else window.open(url, '_blank')
      window.setTimeout(() => URL.revokeObjectURL(url), 60_000)
    } catch (error) { tab?.close(); showToast(failText(error, '서류를 열지 못했습니다.')) }
  }
  const last = Math.max(0, ...view.documents.map((d) => d.submissionNo))
  const docs = view.documents.filter((d) => d.submissionNo === last)
  return (
    <div className="mt-4 space-y-4 border-t border-line pt-4 text-[14px]">
      {/* 인정할 수 없는 까닭은 상세 맨 위에(펼치자마자 보이게) */}
      {decidable && acceptBlock && <p className="font-semibold text-hot">{acceptBlock}</p>}
      {/* 이름표 / 값 두 줄. 대기 중인 요청은 상태를 다시 적지 않는다(이미 '대기' 목록 안) */}
      <dl className="grid grid-cols-[84px_minmax(0,1fr)] gap-x-4 gap-y-2.5">
        {/* 상태 · 종료 까닭은 목록 줄에 있어 상세에는 다시 적지 않는다 */}
        {/* reason은 서버가 반려 · 재제출 요청 때 적고 승인해도 지우지 않는다(재제출 뒤 승인하면 옛 재제출 사유가 남음). 그래서 반려 · 재제출 상태에서만 보여 준다 */}
        {view.reason && (view.status === 'REJECTED' || view.status === 'RESUBMISSION_REQUIRED') && <Row label={view.status === 'REJECTED' ? (claim ? '기각 사유' : '반려 사유') : '재제출 사유'}>{view.reason}</Row>}
        {/* 자동 확인 결과는 목록 줄(승인 사유 · 자동 확인 안 됨)에 있어 상세에는 다시 적지 않는다 */}
        {claim && view.adminClaim && <>
          <Row label="신청 사유">{view.adminClaim.claimReason}</Row>
          <Row label="지금 관리자">{view.adminClaim.currentAdmin?.name ?? '없음'}</Row>
          <Row label="회사 소속">{CONNECTION_LABEL[view.adminClaim.claimantConnection]}</Row>
        </>}
        {/* 자동 확인으로 끝난 요청은 서류가 없어 칸을 두지 않는다. 마지막에 낸 서류만 한 줄로, 이름을 누르면 새 탭에서 원본 */}
        {/* 끝나서 서류를 다 지운 요청은 볼 서류가 없어 칸을 두지 않는다 */}
        {docs.length > 0 && !(ended && docs.every((d) => d.disposed)) && (
          <Row label="제출 서류">
            {docs.map((d, i) => (
              <span key={d.documentId}>{i > 0 && ', '}{d.disposed ? (DOC_LABEL[d.documentType] ?? d.documentType)
                : <button type="button" onClick={() => void openDoc(d.documentId)} title="새 탭에서 엽니다 · 연 기록이 남습니다" className="underline underline-offset-2 hover:text-indigo">{DOC_LABEL[d.documentType] ?? d.documentType}</button>}</span>
            ))}
            {docs.every((d) => d.disposed) && <span className="text-muted"> 파기됨</span>}
            {/* 사업자번호는 대기 중 서류를 볼 때만 대조용으로(11-09). 보완 · 종료는 지금 대조할 일이 없다 */}
            {view.status === 'OPERATOR_REVIEW_PENDING' && <span className="mt-0.5 block text-[13px] text-muted">서류의 사업자번호가 <span className="tabular-nums text-ink">{bizNo(view.company.businessRegistrationNo)}</span>인지 확인</span>}
          </Row>
        )}
      </dl>
      {decidable && (
        <div className="flex flex-wrap gap-2">
          {!adminChanged && (claim
            ? <button type="button" disabled={sending || !!acceptBlock} onClick={() => setMode(mode === 'accept' ? null : 'accept')} className={primary}><Check className="size-4" strokeWidth={2.5} /> 인정 · 권한 이전</button>
            : <button type="button" disabled={sending} onClick={() => void send(() => decideAffiliation(view.verificationId, { decision: 'APPROVE', version: view.version }), '승인했습니다. 신청자가 기업 관리자가 됩니다.')} className={primary}><Check className="size-4" strokeWidth={2.5} /> 승인</button>)}
          {!adminChanged && <Button type="button" disabled={sending} aria-expanded={mode === 'resubmit'} onClick={() => setMode(mode === 'resubmit' ? null : 'resubmit')} variant="line" size="md">재제출 요청</Button>}
          <Button type="button" disabled={sending} aria-expanded={mode === 'reject'} onClick={() => setMode(mode === 'reject' ? null : 'reject')} variant="line" size="md">{claim ? '기각' : '반려'}</Button>
        </div>
      )}
      {!decidable && view.status === 'OPERATOR_REVIEW_PENDING' && view.assignment !== 'ME' && <p className="text-muted">다른 운영자가 맡은 요청이라 처리할 수 없습니다.</p>}
      {/* 끝난 요청의 서류 파기(대기 · 실패면 바로 다시 지우기) */}
      {ended && view.disposal && view.disposal.status !== 'NOT_REQUIRED' && view.disposal.status !== 'SUCCEEDED' && (
        <p className="flex flex-wrap items-center gap-x-3 gap-y-1 text-muted">
          서류 {DISPOSAL_LABEL[view.disposal.status]}{view.disposal.attemptCount > 0 && ` · 실패 ${view.disposal.attemptCount}번`}{view.disposal.nextRetryAt && ` · ${kst(view.disposal.nextRetryAt)} 자동 재시도`}
          {(view.disposal.status === 'PENDING' || view.disposal.status === 'FAILED') && <Button type="button" disabled={sending} onClick={() => void retry()} variant="line" size="md">지금 다시 지우기</Button>}
        </p>
      )}
      {decidable && mode === 'reject' && (
        <ReasonForm label={claim ? '기각 사유' : '반려 사유'} presets={claim ? CLAIM_REJECT_REASONS : AFFILIATION_REJECT_REASONS} submit={claim ? '기각하기' : '반려하기'} sending={sending}
          onSend={(reason) => void send(() => claim ? decideAdminClaim(view.verificationId, { decision: 'REJECT', reason, version: view.version }) : decideAffiliation(view.verificationId, { decision: 'REJECT', reason, version: view.version }), claim ? '기각했습니다.' : '반려했습니다.')} />
      )}
      {decidable && mode === 'resubmit' && (
        <ReasonForm label="재제출 사유 · 신청자에게 그대로 보입니다" presets={RESUBMIT_REASONS} submit="재제출 요청 보내기" sending={sending} withDocuments
          onSend={(reason, requiredDocumentTypes) => void send(() => claim ? decideAdminClaim(view.verificationId, { decision: 'REQUEST_RESUBMISSION', reason, requiredDocumentTypes, version: view.version }) : decideAffiliation(view.verificationId, { decision: 'REQUEST_RESUBMISSION', reason, requiredDocumentTypes, version: view.version }), '재제출을 요청했습니다.')} />
      )}
      {decidable && mode === 'accept' && <AcceptForm sending={sending} onSend={(reason, previousAdminAction) => void send(() => decideAdminClaim(view.verificationId, { decision: 'ACCEPT', reason, previousAdminAction, version: view.version }), '이의제기를 인정했습니다. 관리자 권한을 넘겼습니다.')} />}
      {/* 처리 기록은 단추 아래(기록이 길어도 단추가 밀려 내려가지 않게) */}
      <dl className="grid grid-cols-[84px_minmax(0,1fr)] gap-x-4 gap-y-2.5">
        <AuditTrail key={trailKey} targetId={view.verificationId} docNames={Object.fromEntries(view.documents.map((d) => [d.documentId, DOC_LABEL[d.documentType] ?? d.documentType]))} />
      </dl>
    </div>
  )
}

/** 사유(고르거나 직접 쓰기, 500자) + 재제출이면 다시 낼 서류 */
function ReasonForm({ label, presets, submit, sending, withDocuments = false, onSend }: { label: string; presets: string[]; submit: string; sending: boolean; withDocuments?: boolean; onSend: (reason: string, documents: SubmittedDocumentType[]) => void }) {
  const [reason, setReason] = useState('')
  const [documents, setDocuments] = useState<SubmittedDocumentType[]>([])
  const ready = !!reason.trim() && (!withDocuments || documents.length > 0) && !sending
  return (
    <div className="rounded-md border border-line px-3.5 py-3">
      <p className="text-[13px] font-semibold text-muted">{label}</p>
      <div className="mt-2 flex flex-wrap gap-2">{presets.map((r) => <button key={r} type="button" aria-pressed={reason === r} onClick={() => setReason(r)} className={`rounded-md border px-2.5 py-1.5 text-[13px] font-semibold ${reason === r ? 'border-ink text-ink' : 'border-line text-muted hover:text-ink'}`}>{r}</button>)}</div>
      <input value={reason} maxLength={500} onChange={(e) => setReason(e.target.value)} placeholder="직접 쓰기" aria-label={label} className="mt-2 h-10 w-full rounded-md border border-line px-3 text-[14px] outline-none focus:border-ink" />
      {withDocuments && (
        <fieldset className="mt-3 flex flex-wrap gap-4">
          <legend className="text-[13px] font-semibold text-muted">다시 낼 서류</legend>
          {(Object.keys(DOC_LABEL) as SubmittedDocumentType[]).map((d) => (
            <label key={d} className="mt-1.5 flex items-center gap-2 text-[14px]"><input type="checkbox" className="size-4 accent-indigo" checked={documents.includes(d)} onChange={() => setDocuments(documents.includes(d) ? documents.filter((x) => x !== d) : [...documents, d])} />{DOC_LABEL[d]}</label>
          ))}
        </fieldset>
      )}
      <button type="button" disabled={!ready} onClick={() => onSend(reason.trim(), documents)} className={`${primary} mt-3`}>{sending ? '보내는 중' : submit}</button>
    </div>
  )
}

/** 이의제기 인정: 사유와 기존 관리자를 어떻게 할지(일반 회원으로 남김 · 연결 종료) */
function AcceptForm({ sending, onSend }: { sending: boolean; onSend: (reason: string, action: 'KEEP_AS_MEMBER' | 'DISCONNECT') => void }) {
  const [reason, setReason] = useState('')
  const [action, setAction] = useState<'KEEP_AS_MEMBER' | 'DISCONNECT' | null>(null)
  return (
    <div className="rounded-md border border-line px-3.5 py-3">
      <p className="text-[13px] font-semibold text-muted">기존 관리자는</p>
      <div className="mt-2 flex flex-wrap gap-2">
        {([['KEEP_AS_MEMBER', '일반 회원으로 남김'], ['DISCONNECT', '회사 연결 종료']] as const).map(([v, l]) => <button key={v} type="button" aria-pressed={action === v} onClick={() => setAction(v)} className={`rounded-md border px-2.5 py-1.5 text-[13px] font-semibold ${action === v ? 'border-ink text-ink' : 'border-line text-muted hover:text-ink'}`}>{l}</button>)}
      </div>
      <input value={reason} maxLength={500} onChange={(e) => setReason(e.target.value)} placeholder="인정 사유(감사 기록에 남습니다)" aria-label="인정 사유" className="mt-2 h-10 w-full rounded-md border border-line px-3 text-[14px] outline-none focus:border-ink" />
      <p className="mt-2 text-[13px] text-muted">인정하면 기존 관리자가 넣은 자료로 만든 분석을 먼저 무효로 하고 권한을 넘깁니다. 새 관리자가 예전 자료를 남길지 정합니다.</p>
      <button type="button" disabled={!reason.trim() || !action || sending} onClick={() => action && onSend(reason.trim(), action)} className={`${primary} mt-3`}>{sending ? '보내는 중' : '인정하고 권한 넘기기'}</button>
    </div>
  )
}

function Companies() {
  const [keyword, setKeyword] = useState('')
  const [items, setItems] = useState<OperatorCompany[] | null>(null)
  const [failed, setFailed] = useState<string | null>(null)
  // 정렬은 두지 않고 서버가 주는 최근 가입순 그대로(11-09)
  const search = (k: string) => { setFailed(null); return listOperatorCompanies(k).then(setItems).catch((e) => setFailed(failText(e, '목록을 불러오지 못했습니다.'))) }
  useEffect(() => { void search('') }, [])
  return (
    <section>
      <form onSubmit={(e) => { e.preventDefault(); void search(keyword) }} className="flex flex-wrap gap-2">
        <input value={keyword} onChange={(e) => setKeyword(e.target.value)} placeholder="사업자번호나 회사 이름" aria-label="회사 찾기" className="h-10 min-w-0 flex-1 sm:max-w-sm rounded-md border border-line bg-white px-3 text-[14px] outline-none focus:border-ink" />
        <Button type="submit" variant="line" size="md">찾기</Button>
      </form>
      {/* 11-09: 자료함과 같은 장부 모양(카드 · 둥근 상자 없이 굵은 머리줄, 줄 사이 가는 선) */}
      <div className="ledger-sheet mt-3">
        {failed ? <p role="alert" className="py-6 text-[15px] text-hot">{failed}</p>
          : !items ? <p className="py-6 text-[15px] text-muted">불러오는 중입니다.</p>
          : !items.length ? <p className="py-6 text-[15px] text-muted">찾는 회사가 없습니다.</p>
          : <div role="table" aria-label="가입 회사">
            {/* 표처럼 칸을 나눠 세로로 줄을 맞춘다(11-09). 관리자 상태가 가장 중요해 이름 바로 옆. 휴대폰은 칸 이름을 붙여 쌓는다 */}
            <div role="row" className="ledger-sheet-head hidden gap-4 md:grid md:grid-cols-[minmax(0,1.6fr)_repeat(4,minmax(0,1fr))] md:gap-x-10">
              <span role="columnheader">회사</span><span role="columnheader">관리자</span><span role="columnheader">회원</span><span role="columnheader">진행 중 확인</span><span role="columnheader">가입일</span>
            </div>
            <ul className="ledger-sheet-rows">{items.map((c) => (
              <li key={c.companyId} role="row" className="grid grid-cols-2 gap-x-4 gap-y-1 py-3.5 text-[14px] md:items-baseline md:grid-cols-[minmax(0,1.6fr)_repeat(4,minmax(0,1fr))] md:gap-x-10">
                <span role="cell" className="col-span-2 min-w-0 truncate text-[15px] font-semibold md:col-span-1">{c.name}</span>
                <span role="cell"><span className="text-faint md:hidden">관리자 </span><span className={c.verificationStatus === 'ADMIN_CONFIRMED' ? '' : 'font-semibold'}>{COMPANY_STATUS[c.verificationStatus]}</span></span>
                <span role="cell" className="tabular-nums"><span className="text-faint md:hidden">회원 </span>{c.memberCount}명</span>
                <span role="cell" className="tabular-nums"><span className="text-faint md:hidden">진행 중 확인 </span>{c.openVerificationCount > 0 ? `${c.openVerificationCount}건` : '–'}</span>
                <span role="cell" className="text-muted"><span className="text-faint md:hidden">가입일 </span>{day(c.createdAt)}</span>
              </li>
            ))}</ul>
          </div>}
      </div>
    </section>
  )
}

// 재분석 요청(6.17D, 11-10). 실패 = 재시도 한도를 넘김(다시 보내기 가능) · 진행 = 대기 · 보내는 중 · 전달 = BE3가 받음(분석 끝남이 아님)
type DispatchFilter = 'failed' | 'open' | 'delivered'
const DISPATCH_FILTERS: { value: DispatchFilter; label: string; empty: string; statuses: DispatchStatus[] }[] = [
  { value: 'failed', label: '실패', empty: '실패한 요청이 없습니다.', statuses: ['FAILED'] },
  { value: 'open', label: '진행', empty: '보내는 중인 요청이 없습니다.', statuses: ['QUEUED', 'DELIVERING'] },
  { value: 'delivered', label: '전달', empty: '전달된 요청이 없습니다.', statuses: ['DELIVERED'] },
]
const DISPATCH_LABEL: Record<DispatchStatus, string> = { QUEUED: '대기', DELIVERING: '보내는 중', DELIVERED: '전달됨', FAILED: '실패' }
// 무엇이 바뀌어 보냈는지(triggerType). 모르는 값은 그대로
const TRIGGER_LABEL: Record<string, string> = { COMPANY_PROFILE_CHANGED: '회사 정보 변경', INTEREST_INDUSTRIES_CHANGED: '관심 분야 변경', COMPANY_EVIDENCE_CONFIRMED: '증빙 확인', COMPANY_EVIDENCE_DELETED: '증빙 삭제', ADMIN_AUTHORITY_REVOKED: '관리자 권한 회수' }
const DISPATCH_COLS = 'md:grid-cols-[minmax(0,1fr)_minmax(0,0.9fr)_150px_minmax(0,1.4fr)_88px] md:gap-x-8'

function Reanalysis() {
  const [filter, setFilter] = useState<DispatchFilter>('failed')
  const [byStatus, setByStatus] = useState<Partial<Record<DispatchStatus, ReanalysisDispatch[]>> | null>(null)
  const [failed, setFailed] = useState<string | null>(null)
  const [busy, setBusy] = useState<string | null>(null)
  // 서버는 상태를 하나씩만 걸러서 상태별로 받아 합친다(묶음 옆 숫자도 이걸로)
  const load = () => {
    setFailed(null)
    const all: DispatchStatus[] = ['FAILED', 'QUEUED', 'DELIVERING', 'DELIVERED']
    return Promise.all(all.map((s) => listReanalysisDispatches(s).then((items) => [s, items] as const)))
      .then((pairs) => setByStatus(Object.fromEntries(pairs)))
      .catch((e) => setFailed(failText(e, '목록을 불러오지 못했습니다.')))
  }
  useEffect(() => { void load() }, [])
  const current = DISPATCH_FILTERS.find((f) => f.value === filter)!
  const sorted = byStatus ? current.statuses.flatMap((s) => byStatus[s] ?? []).sort((a, b) => b.createdAt.localeCompare(a.createdAt)) : null
  // 같은 회사 · 같은 까닭 · 같은 상태는 한 줄로(가장 최근 것 + 건수, 11-12). 실패는 한 건씩 다시 보내야 해서 묶지 않는다
  const items = sorted && Object.values(sorted.reduce<Record<string, { it: ReanalysisDispatch; count: number }>>((groups, it) => {
    const key = it.deliveryStatus === 'FAILED' ? it.dispatchRequestId : `${it.companyName}|${it.triggerType}|${it.deliveryStatus}`
    if (groups[key]) groups[key].count += 1; else groups[key] = { it, count: 1 }
    return groups
  }, {}))
  const requeue = (it: ReanalysisDispatch) => {
    setBusy(it.dispatchRequestId)
    requeueReanalysisDispatch(it.dispatchRequestId)
      .then(() => { showToast(`${it.companyName} 재분석 요청을 다시 보냈습니다.`); return load() })
      .catch((e) => { showToast(failText(e, '다시 보내지 못했습니다.')); if (e instanceof ApiError && e.status === 409) void load() })
      .finally(() => setBusy(null))
  }
  // 상태 칸: 실패 · 대기는 까닭(마지막 오류 · BE3 준비 안 됨)과 시도 횟수를 한 줄로
  const stateNote = (it: ReanalysisDispatch) => {
    if (it.deliveryStatus === 'DELIVERED') return it.deliveredAt ? `${kst(it.deliveredAt)} 전달` : '전달됨'
    if (it.notReady) return '분석 쪽 준비 중이라 기다리는 중'
    return [it.lastError, `시도 ${it.attemptCount}/${it.maxAttempts}`].filter(Boolean).join(' · ')
  }

  return (
    <section>
      <div role="radiogroup" aria-label="상태" className="flex flex-wrap gap-1.5">
        {DISPATCH_FILTERS.map((f) => (
          <button key={f.value} type="button" role="radio" aria-checked={filter === f.value} onClick={() => setFilter(f.value)} className={`h-8 rounded-md border px-3 text-[13px] font-semibold ${filter === f.value ? 'border-ink bg-ink text-white' : 'border-line bg-white text-muted hover:text-ink'}`}>
            {f.label}{byStatus && <span className="ml-1.5 tabular-nums">{f.statuses.reduce((n, s) => n + (byStatus[s]?.length ?? 0), 0)}</span>}
          </button>
        ))}
      </div>
      <p className="mt-3 text-[13px] text-faint">회사 정보가 바뀌면 분석 쪽에 다시 분석하라고 보냅니다. 전달은 받았다는 뜻이고 분석이 끝났다는 뜻은 아닙니다.</p>
      <div className="ledger-sheet mt-3">
        {failed ? <p role="alert" className="py-6 text-[15px] text-hot">{failed}</p>
          : !items ? <p className="py-6 text-[15px] text-muted">불러오는 중입니다.</p>
          : !items.length ? <p className="py-6 text-[15px] text-muted">{current.empty}</p>
          : <div role="table" aria-label="재분석 요청">
            <div role="row" className={`ledger-sheet-head hidden md:grid ${DISPATCH_COLS}`}>
              <span role="columnheader">회사</span><span role="columnheader">바뀐 것</span><span role="columnheader">보낸 때</span><span role="columnheader">상태</span><span role="columnheader" className="sr-only">다시 보내기</span>
            </div>
            <ul className="ledger-sheet-rows">{items.map(({ it, count }) => (
              <li key={it.dispatchRequestId} role="row" className={`grid grid-cols-1 gap-y-1 py-3.5 text-[14px] md:items-baseline ${DISPATCH_COLS}`}>
                <span role="cell" className="min-w-0 truncate text-[15px] font-semibold">{it.companyName}</span>
                <span role="cell" className="min-w-0 truncate"><span className="text-faint md:hidden">바뀐 것 </span>{TRIGGER_LABEL[it.triggerType] ?? it.triggerType}{count > 1 && <span className="text-muted"> · {count}건</span>}</span>
                <span role="cell" className="tabular-nums text-muted"><span className="text-faint md:hidden">보낸 때 </span>{kst(it.createdAt)}</span>
                <span role="cell" className="min-w-0 break-words"><span className={it.deliveryStatus === 'FAILED' ? 'font-semibold text-hot' : 'font-semibold'}>{DISPATCH_LABEL[it.deliveryStatus]}</span><span className="text-muted"> · {stateNote(it)}</span></span>
                <span role="cell" className="md:text-right">{it.deliveryStatus === 'FAILED' && <button type="button" disabled={busy === it.dispatchRequestId} onClick={() => requeue(it)} className={primary}>{busy === it.dispatchRequestId ? '보내는 중' : '다시 보내기'}</button>}</span>
              </li>
            ))}</ul>
          </div>}
      </div>
    </section>
  )
}

// 처리 기록(감사 이력 OPS-004, 11-12): 이 요청을 누가 언제 열고 처리했는지. 서버가 남긴 최신순 그대로
const ACTION_LABEL: Record<string, string> = {
  AFFILIATION_VIEWED: '요청 열람', AFFILIATION_DOCUMENT_VIEWED: '서류 열람', AFFILIATION_APPROVED: '승인', AFFILIATION_REJECTED: '반려', AFFILIATION_RESUBMISSION_REQUESTED: '재제출 요청',
  ADMIN_CLAIM_ACCEPTED: '인정 · 권한 이전', ADMIN_CLAIM_REJECTED: '기각', ADMIN_CLAIM_RESUBMISSION_REQUESTED: '재제출 요청',
  AFFILIATION_DOCUMENT_DISPOSAL_RETRY_STARTED: '서류 다시 지우기 시작', AFFILIATION_DOCUMENT_DISPOSAL_RETRIED: '서류 다시 지움', OPERATOR_ACCESS_DENIED: '열기 거절',
}
// 열람 기록은 많아서 접어 두고, 승인 · 반려 같은 처리만 바로 보인다(11-12)
const VIEW_ACTIONS = ['AFFILIATION_VIEWED', 'AFFILIATION_DOCUMENT_VIEWED']
// 서버가 사유 칸에 'documentId=…'처럼 코드를 적은 기록은 서류 이름으로 바꾸고, 그 밖의 코드(이름=값)는 숨긴다
const trailReason = (reason: string | null | undefined, docNames: Record<string, string>) => {
  if (!reason) return null
  const doc = /documentId=([\w-]+)/.exec(reason)
  if (doc) return docNames[doc[1]] ?? null
  return /^\w+=\S*$/.test(reason.trim()) ? null : reason
}
function AuditTrail({ targetId, docNames }: { targetId: string; docNames: Record<string, string> }) {
  const [items, setItems] = useState<AuditLog[] | null>(null)
  const [failed, setFailed] = useState(false)
  const [all, setAll] = useState(false)
  useEffect(() => { listAuditLogs(targetId).then(setItems).catch(() => setFailed(true)) }, [targetId])
  if (!failed && !items?.length) return null
  const list = items ?? []
  const views = list.filter((a) => VIEW_ACTIONS.includes(a.actionType)).length
  const shown = all ? list : list.filter((a) => !VIEW_ACTIONS.includes(a.actionType))
  return (
    <Row label="처리 기록">
      {failed ? <span className="text-muted">기록을 불러오지 못했습니다.</span> : (
        <ul className="grid gap-1 text-[13px]">
          {shown.map((a) => {
            const reason = trailReason(a.reason, docNames)
            return (
              <li key={a.auditLogId}>
                <span className="tabular-nums text-muted">{kst(a.occurredAt)}</span> · {a.operator?.name ?? '시스템'} · {ACTION_LABEL[a.actionType] ?? a.actionType}{reason && <span className="text-muted"> · {reason}</span>}
              </li>
            )
          })}
          {views > 0 && <li><button type="button" onClick={() => setAll(!all)} className="text-muted underline underline-offset-2 hover:text-ink">{all ? '열람 기록 접기' : `열람 기록 ${views}건 보기`}</button></li>}
        </ul>
      )}
    </Row>
  )
}

// 공고 처리 현황(BE2 구조화 실행기, 11-12): 읽기만. 숫자는 서버가 센 값 그대로(합계를 화면에서 만들지 않는다)
const HOURS = [{ value: 1, label: '최근 1시간' }, { value: 24, label: '최근 24시간' }, { value: 168, label: '최근 7일' }, { value: 720, label: '최근 30일' }]
const ATTEMPT_LABEL: Record<string, string> = { QUEUED: '대기', PROCESSING: '처리 중', SUCCEEDED: '성공', FAILED: '실패', CANCELLED: '취소' }
const HOLD_LABEL: Record<string, string> = { STRUCTURING_RUNNING: '처리 중', WAITING_FOR_STRUCTURING: '처리 대기', RETRY_APPROVAL_REQUIRED: '재시도 승인 필요', ATTEMPTS_EXHAUSTED: '시도 3번 다 씀', ATTEMPT_FAILED: '마지막 시도 실패', ADOPTED_INPUT_STALE: '반영 뒤 첨부가 바뀜' }
// 사유 뒤에 ':코드'가 붙어 오면 이름 뒤에 코드를 그대로 둔다(예: 재시도 승인 필요 · CORE_TASKS_NOT_SELECTED)
const holdLabel = (key: string) => { const [head, ...rest] = key.split(':'); return HOLD_LABEL[head] ? `${HOLD_LABEL[head]}${rest.length ? ` · ${rest.join(':')}` : ''}` : key }
const tokens = (n: number) => (n >= 1_000_000 ? `${(n / 1_000_000).toFixed(1)}M` : n >= 1_000 ? `${Math.round(n / 1_000)}K` : String(n))
function Structuring() {
  const [hours, setHours] = useState(24)
  const [status, setStatus] = useState<StructuringStatus | null>(null)
  const [failed, setFailed] = useState<string | null>(null)
  // 기간을 바꾸면 이전 기간 응답은 버린다(11-13: 늦게 온 24시간 응답이 30일 숫자를 덮어썼다)
  useEffect(() => {
    let current = true
    setStatus(null); setFailed(null)
    getStructuringStatus(hours).then((next) => { if (current) setStatus(next) }).catch((e) => { if (current) setFailed(failText(e, '현황을 불러오지 못했습니다.')) })
    return () => { current = false }
  }, [hours])
  const w = status?.window
  const failedCount = w?.attempts.find((a) => a.key === 'FAILED')?.count ?? 0
  const switches: [string, boolean][] = status ? [['실행기', status.readiness.executorEnabled], ['자동 승인', status.readiness.autoApproveEnabled], ['AI 응답 본문 정리', status.readiness.callPurgeEnabled], ['처리 기록 쓰기 권한', status.readiness.ledgerWritable]] : []
  return (
    <section>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-[13px] text-faint">새 공고의 첨부를 읽어 조건을 정리하는 작업입니다. 읽기만 할 수 있습니다.</p>
        <Dropdown label="기간" value={String(hours)} onChange={value => setHours(Number(value))} options={HOURS.map(h => ({ value: String(h.value), label: h.label }))} />
      </div>
      {failed ? <p role="alert" className="py-6 text-[15px] text-hot">{failed}</p>
        : !status || !w ? <p className="py-6 text-[15px] text-muted">불러오는 중입니다.</p>
        : <>
          <dl className="mt-4 grid grid-cols-2 gap-4 border-y border-line py-4 md:grid-cols-4">
            <div><dt className="text-[13px] text-faint">새로 반영한 공고</dt><dd className="mt-1 text-[24px] font-bold tabular-nums">{w.adoptedVersions}</dd></div>
            <div><dt className="text-[13px] text-faint">실패한 시도</dt><dd className={`mt-1 text-[24px] font-bold tabular-nums ${failedCount ? 'text-hot' : ''}`}>{failedCount}</dd></div>
            <div><dt className="text-[13px] text-faint">유료 AI 호출</dt><dd className="mt-1 text-[24px] font-bold tabular-nums">{w.calls.paidModels}</dd></div>
            <div><dt className="text-[13px] text-faint">토큰 입력 · 출력</dt><dd className="mt-1 text-[24px] font-bold tabular-nums">{tokens(w.calls.inputTokens)} · {tokens(w.calls.outputTokens)}</dd></div>
          </dl>
          <div className="mt-6 grid gap-8 md:grid-cols-2">
            <CountList title="아직 반영 안 된 공고" empty="보류 중인 공고가 없습니다." items={Object.entries(status.holds).map(([k, n]) => ({ label: holdLabel(k), count: n }))} />
            <CountList title="실패 까닭" empty="실패한 시도가 없습니다." items={w.failureReasons.map((r) => ({ label: r.key, count: r.count }))} />
            <CountList title="시도 상태" note={w.uncountedAttempts ? `그중 ${w.uncountedAttempts}번은 일시 장애라 시도 한도에 세지 않습니다.` : undefined} empty="이 기간에 시도가 없습니다." items={w.attempts.map((a) => ({ label: ATTEMPT_LABEL[a.key] ?? a.key, count: a.count }))} />
            <div>
              <h3 className="text-[14px] font-bold">실행 상태</h3>
              <ul className="mt-2 text-[14px]">{switches.map(([label, on]) => (
                <li key={label} className="flex justify-between border-t border-line py-2"><span>{label}</span><span className={on ? 'font-semibold' : 'text-muted'}>{on ? '켜짐' : '꺼짐'}</span></li>
              ))}</ul>
            </div>
          </div>
        </>}
    </section>
  )
}
function CountList({ title, note, empty, items }: { title: string; note?: string; empty: string; items: { label: string; count: number }[] }) {
  return (
    <div>
      <h3 className="text-[14px] font-bold">{title}</h3>
      {!items.length ? <p className="mt-2 border-t border-line py-2 text-[14px] text-muted">{empty}</p> : (
        <ul className="mt-2 text-[14px]">{items.map((it) => (
          <li key={it.label} className="flex justify-between gap-4 border-t border-line py-2"><span className="min-w-0 break-words">{it.label}</span><span className="tabular-nums">{it.count}</span></li>
        ))}</ul>
      )}
      {note && <p className="mt-1 text-[13px] text-faint">{note}</p>}
    </div>
  )
}

function Row({ label, children }: { label: string; children: ReactNode }) {
  return <><dt className="text-[13px] leading-[21px] text-faint">{label}</dt><dd className="min-w-0 break-words">{children}</dd></>
}
