import { ChevronDown, CircleHelp, EyeOff, Pencil } from 'lucide-react'
import { DatePicker } from '../../../shared/ui/DatePicker'
import { FINANCE_CHANGED } from '../../documents/model/useDocumentTodos'
import { watchReanalysis } from '../api/reanalysisApi'
import { createContext, Fragment, useCallback, useContext, useEffect, useId, useLayoutEffect, useRef, useState, type InputHTMLAttributes, type KeyboardEvent as ReactKeyboardEvent, type MouseEvent as ReactMouseEvent, type ReactNode, type RefObject } from 'react'
import { useLocation, useSearchParams } from 'react-router'
import { AnimatePresence, useIsPresent, useReducedMotion } from 'motion/react'
import * as m from 'motion/react-m'
import Modal from '../../../shared/ui/Modal'
import { showToast } from '../../../shared/ui/Toast'
import { AskGroup, TodoPanel, useCompanyTodos } from '../../home/pages/HomePage'
import { Link } from '../../../shared/motion/NavigationMotion'
import { Button, buttonClass } from '../../../shared/ui/Button'
import { InterestInline, InterestPicker, recordFieldsOf } from '../components/CompanyInterests'
import { useScheduleGesture } from '../../preparation/components/useScheduleGesture'
import { usePageScroll } from '../../../shared/motion/usePageScroll'
import '../../notices/styles/notice-detail-cards.css'
import '../../documents/pages/documents-deck.css'
import './company-deck.css'
import { Dropdown } from '../../../shared/ui/Dropdown'
import { CERT_TYPES, CERTIFICATIONS, COLLECTED_AT, CONTRACTS, contractAmount, EXTRA_INFO, EXTRA_PENDING, LICENSE_TYPES, LICENSES, PATENTS, PROCUREMENT, SOURCE, SANCTIONED, SW_INDUSTRY_REGISTERED, type ProfileItem, type RegistryEntry, type SourceKey } from '../data/company'
import { loadProfile, type ProfileView } from '../api/profileApi'
import { basicFacts, EDITABLE_FIELDS, FINANCE_FIELD, financeFacts, legalNameOf, patentFacts, type RegisteredPatent, performanceFacts, procurementFacts, registryFacts, registryItem, staffFacts, swEngineerCounts, qualifiedStaffCounts, text, toServerValue, type RecordView } from '../lib/profileFacts'
import { excludeLocal, removeLocal, removeMemberLocal, saveProjectLocal, setLocal, updateMemberLocal } from '../lib/optimisticProfile'
import { listHiddenNotices, type HiddenNoticeItem } from '../../notices/api/hiddenNoticeApi'
import { hiddenNoticeRow, type HiddenNoticeRow } from '../../notices/lib/hiddenNoticePresentation'
import { useCompanySource } from '../api/companySource'
import { decideWorkplace, getProfileSync, isSyncRunning, listWorkplaceCandidates, readSync, requestProfileSync, writeSync, type WorkplaceCandidate } from '../api/profileSyncApi'
import { createItem, deleteItem, excludeCollected, itemKey, knownItem, rememberItem, updateItem, type ConflictDetails } from '../api/profileItemApi'
import { ApiError } from '../../../shared/api/httpClient'
import { QUESTIONS } from '../../notices/data/notices'
import { dateKo, daysLeft, dday, statusSummary, TODAY, won } from '../../notices/lib/noticeFormat'
import { useAssistantPage } from '../../chat/components/Assistant'
import { useStore } from '../../../app/store'
import { useDocuments } from '../../documents/model/DocumentsProvider'
import { useOriginal } from '../../documents/model/useOriginal'
import { processingOf, type WorkspaceDocument } from '../../documents/lib/documents'
import { LOCKED_TOAST } from '../../auth/lib/verification'
import { InfoGroup as Group } from '../../../shared/ui/Section'
import { LockedBanner, useAccess, useCandidateGuard } from '../../auth/components/CompanyAccess'

/*
 * 회사 정보: 공공 API 7곳에서 자동으로 모은 정보 + 회사가 직접 채울 곳.
 * 기본 정보는 값부터 읽고, 출처와 수집일은 필요할 때 펼친다. 인력의 집계 기준은 값과 함께 둔다.
 * 기본 정보 · 인력 · 조달 자격은 탭마다 '정보 수정' 하나로 한꺼번에 고친다. 공공 데이터 값은 그대로 두고, 고친 값은 '직접 입력'으로 따로 남긴다(API 6.11 USER_INPUT, 다르면 충돌 표시).
 * 자격 확인 질문을 우선하고, 재무·특허 보완은 보조 동작으로 구분한다. 관심 분야는 관리자만 바꾼다(API 11)
 */
const TABS = [
  { value: 'todo', label: '전체 질문' },
  { value: 'answered', label: '채운 정보' },
  { value: 'basic', label: '기본 정보' },
  { value: 'procurement', label: '등록·인증' },
  { value: 'records', label: '실적' },
  { value: 'finance', label: '재무' },
  { value: 'patents', label: '특허' },
  { value: 'fields', label: '관심 분야' },
  { value: 'hidden', label: '숨긴 공고' },
] as const
type Tab = typeof TABS[number]['value']
const NO_DETAIL_TABS: Tab[] = ['todo', 'finance', 'fields', 'hidden']
const EXAMPLE_ONLY_TABS: Tab[] = ['answered']

const panelSlide = {
  enter: (direction: number) => ({ x: `${direction * 102}%` }),
  visible: { x: '0%' },
  leave: (direction: number) => ({ x: `${-direction * 102}%` }),
}

function CompanyTabPanel({ tab, direction, panelRef, onKeyDown, children }: {
  tab: Tab; direction: number; panelRef: RefObject<HTMLDivElement | null>
  onKeyDown: (event: ReactKeyboardEvent<HTMLDivElement>) => void; children: ReactNode
}) {
  const present = useIsPresent()
  const reduced = useReducedMotion()
  const attach = useCallback((node: HTMLDivElement | null) => {
    if (node && present) panelRef.current = node
  }, [panelRef, present])
  return <m.div ref={attach} className="company-tab-panel" id={present ? 'company-tab-panel' : undefined}
    role="tabpanel" aria-labelledby={`company-tab-${tab}`} aria-hidden={!present} inert={!present}
    tabIndex={present ? 0 : -1} onKeyDown={onKeyDown} custom={direction}
    variants={panelSlide} initial="enter" animate="visible" exit="leave"
    transition={{ duration: reduced ? 0 : .68, ease: [.3, 0, .2, 1] }}>
    {children}
  </m.div>
}

export default function Company() {
  // 관리자 후보가 입력하려 하면 바로 알린다(11-08)
  const candidateGuard = useCandidateGuard()
  const { user, notices, answers, answer, edits, editInfo } = useStore()
  const [showSources, setShowSources] = useState(false)
  // 자세히 보기 단추(기본 정보 · 자격·인증 공통, 11-02: '출처·기준일'에서 이름 바꿈). 출처 · 기준일 · 줄 설명을 함께 펼친다. 처음엔 접혀 있다
  // 11-04 A안: 화면 전체에 '자세히 보기' 스위치 하나(회사명 오른쪽). 켜면 모든 탭의 작은 회색 글씨(출처 · 기준일 · 번호 · 묶음 설명)가 나오고 탭을 옮겨도 유지된다
  const detailSwitch = <button type="button" role="switch" aria-checked={showSources} onClick={() => setShowSources((value) => !value)} className="company-detail-switch">자세히 보기<span className="company-switch-track" aria-hidden /></button>
  useAssistantPage({ key: 'company', label: '회사 정보', suggestions: ['무엇을 더 입력하면 좋습니까?', '재무 정보는 왜 입력해야 합니까?', '자격 확인이 필요한 이유는 무엇입니까?'] })
  const [params, setParams] = useSearchParams()
  const todoSource = useCompanyTodos()
  const { todo } = todoSource
  const { hash } = useLocation()
  const source = useCompanySource()
  const [patents, setPatents] = useState(PATENTS)
  const patentCandidates = source.exampleData ? patents.filter(p => p.mine === null).length : 0
  const extras = source.exampleData ? EXTRA_PENDING.filter(x => !edits[`other:${x.otherKey}`]) : []
  const questionCount = todo.items.length + todo.unclassified.length + extras.length + Number(patentCandidates > 0)
  const exampleData = source.exampleData
  const requested = params.get('tab')
  const tab: Tab = requested === 'staff' ? 'basic'
    : TABS.find(t => t.value === requested)?.value ?? (hash === '#company-answers' ? 'answered' : 'todo')
  const go = (t: Tab) => setParams(previous => {
    const next = new URLSearchParams(previous)
    if (t === 'todo') next.delete('tab')
    else next.set('tab', t)
    return next
  }, { replace: true, preventScrollReset: true })
  // 기본 정보 · 인력 칸(11-05): 프로필 응답(API 6.9)에서 만든다. 서버 계정은 실제 응답, 시연 계정은 같은 모양의 가짜 응답(lib/profileApi.loadProfile)
  const [profile, setProfile] = useState<ProfileView | null>(null)
  const [profileError, setProfileError] = useState<string | null>(null)
  useEffect(() => {
    let alive = true
    setProfileError(null)
    loadProfile(user)
      .then((view) => { if (alive) setProfile(view) })
      .catch((error) => { if (alive) setProfileError(error instanceof ApiError ? error.message : '회사 정보를 불러오지 못했습니다. 잠시 뒤 다시 열어 주십시오.') })
    return () => { alive = false }
  }, [user?.companyId, user?.example]) // eslint-disable-line react-hooks/exhaustive-deps
  const BASIC = profile ? basicFacts(profile) : []
  const STAFF = profile ? staffFacts(profile) : []
  const hqRegion = BASIC.find((b) => b.label === '본사 지역')?.value ?? ''
  // 서버 계정(11-06): 직접 입력 · 수정 · 삭제를 서버(API 6.11)에 저장한다. 서버가 받는 칸(EDITABLE_FIELDS)만 고칠 수 있고 나머지는 보기만
  // 11-11: 시연과 서버가 같은 칸 · 같은 규칙. 시연은 같은 모양의 예시 프로필(EXAMPLE_PROFILE)을 넣는다
  const serverReadonly = true
  const companyId = source.profileCompanyId
  const [serverConflict, setServerConflict] = useState<ServerConflict | null>(null)
  const serverFields = companyId ? serverFieldsFor(companyId, {
    reload: () => loadProfile(user).then(setProfile).catch(() => undefined),
    ask: setServerConflict,
    // 11-09: 저장 결과를 먼저 보이기(서버 응답 전에 화면 값부터 바꾼다)
    patch: (fn) => setProfile((p) => (p ? fn(p) : p)),
  }) : null
  // 칸마다 서버 값 정보(필드 · 회원 값 · 출처 이름 · 확인 날짜)와, 서버가 받지 않는 칸이면 보기만
  // 등록·인증 탭(서버 계정): 프로필에서 만든 칸. 시연 계정은 undefined(예전 예시 값)
  const serverProc = serverReadonly && profile ? procurementFacts(profile) : undefined
  const serverRecords = serverReadonly && profile ? performanceFacts(profile) : undefined
  // 특허 탭(서버 계정): KIPRIS 등록 특허(빈 범위) · 회원이 더한 특허(범위 itemKey)
  const serverPatents = serverReadonly && profile ? patentFacts(profile) : undefined
  const rowProps = (b: ProfileItem) => ({ field: b.field, userValue: b.userValue, srcLabel: b.srcLabel, at: b.at, readonly: serverReadonly && !(b.field && (EDITABLE_FIELDS as readonly string[]).includes(b.field)) })
  const [finance, setFinanceState] = useState<FinanceState>(() => readFinance(edits['finance:form']))
  // 서버 계정: 재무 값은 프로필의 재무 항목에서 받고, 저장하면 바뀐 칸만 서버에 보낸다(회계연도마다 따로)
  useEffect(() => {
    if (!companyId || !profile) return
    const facts = financeFacts(profile)
    setFinanceState((f) => ({ ...f, years: facts.years, credit: facts.credit, saved: Object.keys(facts.years).length > 0 || !!facts.credit.grade }))
  }, [profile, companyId])
  // 11-05: 값을 다 지우고 저장하면 저장도 지운다(남아 있으면 홈 '먼저 채울 정보'에서 재무 할 일이 사라져서)
  const setFinance = (value: FinanceState) => {
    if (serverFields) { const before = finance; setFinanceState(value); void saveFinanceToServer(serverFields, before, value).then(() => window.dispatchEvent(new Event(FINANCE_CHANGED))); return }
    setFinanceState(value); if (value.saved) editInfo('finance:form', JSON.stringify(value)); else if (edits['finance:form']) editInfo('finance:form', null)
  }
  // 한꺼번에 고치기: 버튼 하나로 탭 안의 값을 모두 입력칸으로 바꾸고, 저장도 한 번에 한다
  const [editing, setEditing] = useState(false)
  const { locked } = useAccess()
  const [drafts, setDrafts] = useState<Record<string, Draft>>({})
  // 공공 값과 다른 값(API 409 SOURCE_CONFLICT): 저장 전에 확인창으로 공공 값을 보여 주고, '입력한 값으로 저장'을 눌러야 저장한다
  const [conflicts, setConflicts] = useState<(Draft & { id: string; next: string })[]>([])
  const editable = tab === 'basic' || tab === 'procurement'
  const stopEditing = () => { setEditing(false); setDrafts({}); setConflicts([]) }
  const commitEdits = () => {
    const changed = Object.entries(drafts).filter(([id, d]) => { const v = d.value.trim(); return (v && v !== d.original ? v : undefined) !== edits[id] })
    Object.entries(drafts).forEach(([id, d]) => { const v = d.value.trim(); editInfo(id, v && v !== d.original ? v : null) })
    stopEditing()
    if (changed.length && !locked) showToast(REANALYSIS_TOAST)
  }
  const saveEdits = () => {
    // 이미 확인하고 저장한 값을 그대로 두면 다시 묻지 않는다
    const found = Object.entries(drafts).map(([id, d]) => ({ ...d, id, next: d.value.trim() })).filter((d) => d.original && d.next && d.next !== d.original && d.next !== edits[d.id])
    if (found.length) setConflicts(found)
    else commitEdits()
  }
  // 재무는 칸에서 나가면 저장돼서(11-05) 탭을 옮길 때 따로 묻지 않는다
  const changeTab = (t: Tab) => {
    if (t === tab) return
    focusPanel.current = panelRef.current?.contains(document.activeElement) ?? false
    stopEditing()
    go(t)
  }
  // 탭 이름 옆 남색 숫자(11-02 재확정): 그 탭에서 채울 칸 수. 탭 안 회색 줄(빈 칸 · 답하지 않은 질문) · 빈 재무 입력칸 · 확인 전 특허 후보를 센다.
  // 판정을 막는지와는 상관없다(사용자가 '입력하기는 1개인데 왜 2냐', '재무는 입력할 게 많은데 왜 1이냐'고 해서 눈에 보이는 칸 수로 바꿈).
  // 답할 질문은 자기 줄 수(판정을 막는 할 일)라 다른 탭 숫자의 합과 같지 않다
  // 자료에서 찾은 실적(11-05): 확인 전은 실적 탭 맨 위, 반영한 것은 '실적 증빙' 묶음. 읽는 중인 것은 할 일로 세지 않는다
  const library = useDocuments()
  const pendingRecords = pendingEvidence(library.files)
  // 고를 게 없는 서류(못 찾음 · 자동 추출 대기)는 '확인 전'에서 빼고 '직접 입력' 아래 한 줄로
  const activeRecords = pendingRecords.filter((f) => !['none', 'waiting'].includes(evidenceState(f)))
  const missedRecords = pendingRecords.filter((f) => evidenceState(f) === 'none')
  const waitingRecords = pendingRecords.filter((f) => evidenceState(f) === 'waiting')
  const evidenceRecords = library.files.filter((f) => f.kind === 'PROJECT_EVIDENCE' && f.draftText === undefined && f.reviewedAt && f.extraction?.status === 'confirmed' && docRecord(f).title)
  // 아직 답하지 않은 기타 질문(항목 사전에 없는 조건). 인증 질문(cert)은 자격·인증 탭에도, 나머지는 먼저 채울 정보에만 있다
  const empty = (items: { label: string; value: string }[], prefix: string) => items.filter((i) => !i.value && !edits[`${prefix}:${i.label}`]).length
  // 자격·인증 탭에 회색 줄로 나오는 자격 질문: 공고가 묻는 것만(답한 뒤에도 그 자리에 답과 '수정'으로 남는다)
  // 기업 구분(small)은 기본 정보의 기업 규모 줄에서 받는다(11-02)
  // 소프트웨어사업자 신고 질문은 등록 업종 1468이 있으면 묻지 않는다(11-03, 같은 자격을 두 번 묻지 않게)
  const procQuestions = QUESTIONS.filter((q) => q.id !== 'small' && !(q.id === 'software' && SW_INDUSTRY_REGISTERED) && notices.some((n) => n.quals.some((qual) => qual.pending === q.id)))
  const asked = (id: string) => !answers[id as keyof typeof answers] && notices.some((n) => n.quals.some((qual) => qual.pending === id))
  // 인증 목록에 이미 넣은 종류(예: ISMS)를 공고가 물으면 답한 것으로 본다(11-03)
  const certList = readRegistry(edits['proc:인증'], CERTIFICATIONS)
  const covered = (certType?: string) => !!certType && certType !== 'OTHER' && certList.some((c) => c.type === certType)
  const openQuestions = procQuestions.filter((q) => !answers[q.id] && !covered(QUESTION_CERT[q.id])).length
  // 인증을 묻는 기타 질문(GS · CSAP)은 11-03부터 자격·인증 탭에도 회색 줄로 나온다
  const openCerts = EXTRA_PENDING.filter((x) => x.cert && !edits[`other:${x.otherKey}`] && !covered(x.certType)).length
  // 인증 한 칸(11-03): 정해진 인증 질문(ISMS)과 기타 질문으로 받은 인증(ISO 37001 · GS · CSAP)을 회사가 직접 넣은 인증과 한 칸에 모은다.
  // 서버에 저장되는 자리는 그대로 셋(answers · edits['other:키'] · edits['proc:인증'])이고 화면만 합친다
  const certAsks: CertAsk[] = [
    ...procQuestions.filter((q) => QUESTION_GROUP[q.id] === '인증 · 면허').map((q) => {
      const a = answers[q.id]
      const name = (v: string) => q.yesNo ? (v === 'yes' ? '있음' : '없음') : q.options.find((o) => o.value === v)?.label ?? v
      return { key: q.id, name: QUESTION_LABEL[q.id], certType: QUESTION_CERT[q.id], value: a ? name(a) : undefined, has: a === 'yes', options: q.options.map((o) => ({ label: name(o.value), pick: () => answer(q.id, o.value) })) }
    }),
    ...[...EXTRA_INFO, ...EXTRA_PENDING].filter((x) => x.cert).map((x) => {
      const id = `other:${x.otherKey}`
      const v = edits[id] ?? ('answer' in x ? x.answer : undefined)
      return { key: x.otherKey, name: x.label ?? x.title, certType: x.certType, value: v, has: v === x.options[0], options: x.options.map((o) => ({ label: o, pick: () => editInfo(id, o) })) }
    }),
  ]
  const tabCounts: Partial<Record<Tab, number>> = {
    todo: questionCount,
    basic: empty(BASIC, 'basic') + empty(STAFF, 'staff') + (asked('small') ? 1 : 0),
    // 인증 칸은 공고가 묻는 인증(회색)까지 한 칸이라, 빈 칸 수 대신 아직 답하지 않은 인증 수로 센다(11-03).
    // 면허는 공고가 요구할 때만 채우는 칸이라 비어 있어도 할 일로 세지 않는다(11-03, 회색 줄도 뺌)
    procurement: serverProc ? 0 : empty(PROCUREMENT.filter((p) => p.label !== '인증' && p.label !== '면허'), 'proc') + openQuestions + openCerts,
    // 11-09: 특허 탭은 두 계정 모두 숫자 없음(시연도 서버처럼 '확인 전 후보' 없이 연도별 목록이라 채울 칸이 없다)
    patents: 0,
    records: pendingRecords.filter((f) => ['found', 'remote-found', 'failed'].includes(evidenceState(f))).length,
  }
  // 탭 안 첫 줄(11-03 A안): 왼쪽에 그 탭의 설명, 오른쪽에 단추(자세히 보기 + 정보 수정. 고치는 중엔 정보 수정을 숨긴다).
  // 탭 하나에만 해당하는 것이라 탭 바깥(상자 머리 · 탭 줄 끝 · 회사명 줄)에 두니 어색해서 탭 안으로 넣었다. 글자 옆 연필 아이콘은 뺐다
  // 탭마다 있던 '자세히 보기 · 정보 수정' 줄은 뺐다(11-04). 수정 · 삭제는 줄마다 마우스를 올리면 나온다
  // 기본 정보 · 자격·인증의 '공공 자료 기준 10월 21일'은 뺐다(11-03 사용자 요청). 단추만 오른쪽에
  const tabNote: Partial<Record<Tab, { note?: string; actions?: ReactNode }>> = {
    // 11-11: 재무 · 숨긴 공고의 설명 줄은 뺐다(탭 이름을 되풀이할 뿐이라, 사용자 요청). 관심 분야의 마지막 변경은 자세히 보기와 상관없이 늘 보인다
    // 특허: 'KIPRIS 특허 · 회사명으로 찾은 결과'는 뺐다(11-03 사용자 요청)
    // 서버 계정은 마지막 변경 이름 · 날짜를 서버 값(updatedBy · updatedAt)으로. 고른 적이 없으면 비운다
    fields: { note: source.fieldsMeta ? `마지막 변경 ${source.fieldsMeta.by ? `${source.fieldsMeta.by} · ` : ''}${new Date(source.fieldsMeta.at).toLocaleDateString('ko-KR', { month: 'long', day: 'numeric' })}` : undefined },
  }
  const tabNoteAlways: Tab[] = ['fields']
  // 휴대폰(마우스 없음)에서 줄을 누르면 그 줄에만 수정 · 삭제(11-04). 다른 줄을 누르거나 줄 밖을 누르면 접힌다. 단추를 누른 건 그대로 둔다
  const pageRef = useRef<HTMLDivElement>(null)
  const draftOpen = (): boolean => editing || !!panelRef.current?.querySelector('[data-company-editing], .company-one input, .company-record-form, .company-qual-form, .company-registry-form, input:focus, textarea:focus, select:focus')
  const tabIndex = TABS.findIndex(item => item.value === tab)
  const [slide, setSlide] = useState({ index: tabIndex, direction: 1 })
  if (slide.index !== tabIndex) setSlide({ index: tabIndex, direction: Math.sign(tabIndex - slide.index) })
  const enterAtBottom = useRef(false)
  const focusPanel = useRef(false)
  const turnAtEdge = (nextPage: number) => {
    enterAtBottom.current = nextPage < tabIndex + 1
    changeTab(TABS[nextPage - 1].value)
  }
  const panelRef = usePageScroll(tabIndex + 1, TABS.length, turnAtEdge, false, draftOpen)
  const swipeRef = useScheduleGesture<HTMLDivElement>('x', direction => {
    const next = TABS[tabIndex + direction]
    if (next && !draftOpen()) changeTab(next.value)
  })
  const tabStrip = useRef<HTMLDivElement>(null)
  useLayoutEffect(() => {
    if (enterAtBottom.current && panelRef.current) panelRef.current.scrollTop = panelRef.current.scrollHeight
    enterAtBottom.current = false
    if (focusPanel.current) panelRef.current?.focus({ preventScroll: true })
    focusPanel.current = false
    const strip = tabStrip.current
    const button = strip?.querySelector<HTMLElement>('[aria-selected="true"]')
    if (!strip || !button) return
    const bounds = strip.getBoundingClientRect(), item = button.getBoundingClientRect()
    if (item.left < bounds.left) strip.scrollLeft += item.left - bounds.left
    if (item.right > bounds.right) strip.scrollLeft += item.right - bounds.right
  }, [panelRef, tab])
  const anchorId = requested === 'staff' ? 'company-staff' : hash.slice(1)
  const anchorReady = anchorId !== 'company-staff' || !!profile
  useEffect(() => {
    if (anchorId && anchorReady) document.getElementById(anchorId)?.scrollIntoView({ block: 'start' })
  }, [anchorId, anchorReady, tab])
  useEffect(() => {
    const root = pageRef.current
    if (!root || !window.matchMedia('(hover: none)').matches) return
    const tap = (event: PointerEvent) => {
      const target = event.target as HTMLElement
      if (target.closest('button, a, input, select, textarea')) return
      const row = target.closest<HTMLElement>('.company-inline-sources') ?? target.closest<HTMLElement>('.company-multi-item, .company-patent-list > li, .ask-panel.is-light .ask-item, .company-group dl > div')
      root.querySelectorAll('.is-tapped').forEach((el) => { if (el !== row) el.classList.remove('is-tapped') })
      row?.classList.toggle('is-tapped')
    }
    root.addEventListener('pointerdown', tap)
    return () => root.removeEventListener('pointerdown', tap)
  }, [])
  const editMode: EditMode = { editing, drafts, setDraft: (id, draft) => setDrafts(d => ({ ...d, [id]: draft })), save: saveEdits, cancel: stopEditing }
  const panel = <>
      {tabNote[tab] && (showSources || tabNoteAlways.includes(tab)) &&<div className="company-tab-bar">{tabNote[tab]!.note && <span>{tabNote[tab]!.note}</span>}{tabNote[tab]!.actions && <span className="company-tab-bar-actions">{tabNote[tab]!.actions}</span>}</div>}

      {/* 답할 질문(11-02 A안, 할 일 띠를 탭으로): 답하면 판정이 늘어나는 질문 · 재무 정보 · 기관 문의, 그 아래 특허 확인과 입력한 답변.
          판정 바뀜 알림은 다른 탭(조달 등)에서 답해도 뜨도록 띠 없이 늘 둔다. 홈 '질문 n개에 답하고 공고 더 받기'가 여기로 온다 */}
      <div id={tab === 'todo' ? 'company-todo' : undefined}><TodoPanel source={todoSource} showQuestions={tab === 'todo'} patents={patentCandidates} onPatents={() => changeTab('patents')} /></div>
      {tab === 'answered' && <Answered example={exampleData} finance={finance} patents={patents} onPatent={(no, mine) => setPatents(patents.map((p) => (p.no === no ? { ...p, mine } : p)))} onGo={changeTab} />}

      {/* 11-02: 탭 위 회색 안내 문장('공공 데이터에서 모은 값입니다…')은 뺐다. 평소엔 카드 머리의 '정보 수정'만, 고치는 중에만 저장 · 취소 막대 */}
      {editable && editing && <EditBar editing changed={Object.keys(drafts).length} onStart={() => {}} onCancel={stopEditing} onSave={saveEdits} />}

      <EditContext.Provider value={editMode}><ServerFieldContext.Provider value={serverFields}>

      {tab === 'basic' && (
        <div className="company-facts" data-show-sources={showSources}>
          <Card>
            {/* 프로필을 받는 중 · 받지 못함(서버 계정). 시연 계정은 가짜 응답이라 바로 온다 */}
            {!profile && <p role="status" className={`py-6 text-[15px] ${profileError ? 'text-hot' : 'text-muted'}`}>{profileError ?? '회사 정보를 불러오고 있습니다.'}</p>}
            {profile && <div id="company-basic-facts" className="company-groups">
              {BASIC_GROUPS.map((g) => (
                <Group key={g.title} title={g.title} desc={g.desc}>
                  {/* 11-06: 칸은 한 줄에 하나씩(사용자 요청). 반쪽 칸은 정보 수정 · 자세히 보기 · 긴 값에서 줄이 꺾여 옆 칸과 어긋나서 */}
                  <dl id={g.title === '인력' ? 'company-staff' : undefined} className="grid gap-x-10">
                    {g.title === '인력'
                      // SW 기술자는 등급별 인원(서버 계정은 프로필의 swEngineerCount 항목들). 자격 보유 인력은 자격 이름별 인원(11-06, 목록에서 고름 · qualifiedStaffCount)
                      ? STAFF.map((s) => s.label === 'SW 기술자' ? <SwEngineerItem key={s.label} serverCounts={serverFields && profile ? swEngineerCounts(profile) : undefined} /> : s.label === '자격 보유 인력' ? <QualifiedStaffItem key={s.label} serverCounts={serverFields && profile ? qualifiedStaffCounts(profile) : undefined} /> : <Item key={s.label} id={`staff:${s.label}`} label={s.label} value={s.value} src={s.src} sub={s.detail} empty={s.empty} caption={s.caption} placeholder={s.placeholder} unit={s.unit} {...rowProps(s)} extra={s.label === '직원 수' && (companyId || exampleData) ? <WorkplaceLine companyId={companyId ?? undefined} onChanged={() => loadProfile(user).then(setProfile).catch(() => undefined)} /> : undefined} />)
                      // 11-04: 자세히 보기를 켜면 평소 칸 → 사업자등록번호 → 숨겼던 행정 코드 순서(예전엔 행정 코드가 평소 칸 사이사이에 끼어들었음)
                      : [false, true].map((later) => <Fragment key={String(later)}>{BASIC.filter((b) => b.group === g.title && b.label !== '본사 지역' && hiddenUsually(b) === later && (!later || showSources || editing)).map((b) => {
                        // 기업 규모: 자격·인증에 있던 '기업 구분(소기업 · 중기업)' 질문을 이 줄로 옮겼다(11-02, 같은 이야기라). 서버 계정은 질문 없이 값만
                        if (b.label === '기업 규모' && !serverReadonly) return <CompanySizeItem key={b.label} item={b} />
                        // 본사: 주소 앞에 판정에 쓰는 '본사 지역'을 붙여 한 줄로(11-02). 데이터는 명세대로 둘 다 받는다
                        // 본사 · 설립일: 보이는 모양(display)만 바꾸고 저장 값(value)은 원래대로 — '정보 수정' 입력칸에는 원래 주소 · 날짜가 들어간다(11-02 버그 수정)
                        if (b.label === '본사') return <Item key={b.label} id={`basic:${b.label}`} label={b.label} value={b.value} display={withRegion(b.value, hqRegion)} src={b.src} sub={b.detail} empty={b.empty} {...rowProps(b)} />
                        if (b.label === '설립일') return <Item key={b.label} id={`basic:${b.label}`} label={b.label} value={b.value} display={withYears(b.value)} src={b.src} sub={b.detail} empty={b.empty} {...rowProps(b)} />
                        return <Item key={b.label} id={`basic:${b.label}`} label={b.label} value={b.value} src={b.src} sub={b.detail} empty={b.empty} caption={G2B_CAPTION[b.label]} {...rowProps(b)} />
                      })}
                      {/* 11-03 C-4: 사업자등록번호는 '사업자 정보' 묶음의 평소 칸 끝으로(행정 코드를 숨기니 '법인 · 사업자' 묶음에 이것 하나만 남아서) */}
                      {!later && g.title === '사업자 정보' && <div><dt className="text-[13px] text-faint">사업자등록번호</dt><dd className="mt-0.5 text-[16px] font-semibold tabular-nums">{user?.bizNo}</dd></div>}
                      </Fragment>)}
                  </dl>
                </Group>
              ))}
            </div>}
          </Card>
        </div>
      )}
      {tab === 'procurement' && (
        // 출처 · 기준일은 기본 정보와 같이 처음엔 접어 둔다(11-02: 이 탭엔 접기 단추가 없어 늘 펼쳐져 있었음)
        <div className="company-facts" data-show-sources={showSources}>
          <Card>
            <div className="company-groups">
            {/* 11-03: 기본 정보와 같은 두 칸 배치 · 구분선 없음. '공개 자료에 없는 자격' 묶음은 없앴다 —
                공고가 묻는 자격 질문은 그 내용이 들어갈 묶음 안에(ISMS · GS · CSAP → 면허 · 인증, 조달 등록 · 업종 신고 → 나라장터 등록) 회색 줄로 둔다 */}
            {/* 제재(11-03): 제재 중이면 늘 보이고, 아니면 '자세히 보기'를 켰거나 '정보 수정' 중일 때만(평소엔 할 일이 없는 칸이라) */}
            {/* 서버 계정(11-06): 칸은 프로필 응답에서(procurementFacts), 면허 · 인증은 서버 항목 목록. 공고가 묻는 자격 질문은 판정 API 연결 전이라 두지 않는다 */}
            {serverReadonly && !profile && <p role="status" className="py-6 text-[15px] text-muted">회사 정보를 불러오고 있습니다.</p>}
            {(!serverReadonly || profile) && PROC_GROUPS.filter((g) => g.title !== '제재' || (serverProc ? serverProc.sanctioned : SANCTIONED) || showSources || editing).map((g) => (
              <Group key={g.title} title={g.title} desc={g.desc} aside={g.title === '인증 · 면허' && (
                <Link to="/documents?kind=CERTIFICATE" className={buttonClass('line', 'sm', 'mt-2')}>파일 올리기</Link>
              )}>
                {/* 11-06: 기본 정보와 같이 한 줄에 하나씩 */}
                <dl className="grid gap-x-10">
                  {serverProc && g.title === '인증 · 면허' && <>
                    <RegistryField id="proc:인증" label="인증" types={CERT_TYPES} initial={[]} serverField="certifications" serverList={registryFacts(profile!, 'certifications')} swRegistered={serverProc.swRegistered} />
                    <RegistryField id="proc:면허" label="면허" types={LICENSE_TYPES} initial={[]} serverField="licenses" serverList={registryFacts(profile!, 'licenses')} swRegistered={serverProc.swRegistered} />
                  </>}
                  {(serverProc ? serverProc.rows : PROCUREMENT).filter((p) => p.group === g.title && (showSources || editing || !ADMIN_CODES.includes(p.label))).map((p) => p.label === '인증'
                    ? <RegistryField key={p.label} id="proc:인증" label="인증" types={CERT_TYPES} initial={CERTIFICATIONS} asks={certAsks} />
                    : p.label === '면허' ? <RegistryField key={p.label} id="proc:면허" label="면허" types={LICENSE_TYPES} initial={LICENSES} />
                    : 'industries' in p && p.industries ? <IndustryItem key={p.label} label={p.label} list={p.industries} src={p.src} />
                    : 'list' in p && p.list ? <ListCountItem key={p.label} label={p.label} count={p.value} list={p.list} src={p.src} readonly={!!serverProc} />
                    : <Item key={p.label} id={`proc:${p.label}`} label={p.label} value={p.value} sub={p.detail} src={p.src} empty={p.empty} placeholder={(p as { placeholder?: string }).placeholder} wide={(p as { wide?: boolean }).wide} caption={G2B_CAPTION[p.label]} {...(serverProc ? rowProps(p) : { readonly: PUBLIC_ONLY.includes(p.label) })} />)}
                  {!serverProc && procQuestions.filter((q) => QUESTION_GROUP[q.id] === g.title && g.title !== '인증 · 면허').map((q) => {
                    const a = answers[q.id]
                    const name = (v: string) => q.yesNo ? (v === 'yes' ? '있음' : '없음') : q.options.find((o) => o.value === v)?.label ?? v
                    return <AskedItem key={q.id} label={QUESTION_LABEL[q.id]} value={a ? name(a) : undefined} options={q.options.map((o) => ({ label: name(o.value), pick: () => answer(q.id, o.value) }))} />
                  })}
                </dl>
              </Group>
            ))}
            </div>
          </Card>
        </div>
      )}
      {/* 실적(API 6.9 performance): 나라장터 계약·낙찰 · NTIS 국가 R&D · 회원 직접 입력(119번). 출처마다 수집 상태가 달라 따로 둔다 */}
      {tab === 'records' && (
        <>
          <Card>
            <div className="company-groups">
            {/* 11-02: 묶음 설명(건수 · 출처)은 뺐다 — 건수는 목록이 보여 주고, 출처는 묶음 이름이 말한다 */}
            {/* 11-05 A안: 자료에서 찾은 실적은 할 일이라 맨 위에. 없으면 묶음째 숨긴다 */}
            {/* 11-12: 실적을 찾지 못한 서류(고를 게 없음)는 '확인 전'에서 빼고 '직접 입력' 아래 한 줄로만 알린다(사용자 결정) */}
            {activeRecords.length > 0 && (
              <Group title={`확인 전 ${activeRecords.length}건`}>
                <PendingRecords files={activeRecords} />
              </Group>
            )}
            <Group title="나라장터">
              {serverRecords ? <ServerRecordList records={serverRecords.procurement} src="g2bDeal" empty="나라장터 계약 · 낙찰 실적이 없습니다." /> : <ContractList />}
            </Group>
            {/* NTIS는 키 · 호출 서버 IP를 등록해야 켜진다(API 6.10). 꺼져 있으면 0건이 아니라 '아직 가져오지 않음'으로 쓴다 */}
            {serverRecords ? <Group title="NTIS"><ServerRecordList records={serverRecords.rnd} src="ntis" empty="국가 R&D 과제가 없거나 아직 가져오지 않았습니다." /></Group> : <Group title="NTIS">
              {/* 11-04: 빈 칸 문구는 한 줄만, 이유는 자세히 보기로 */}
              <p className="text-[15px] text-muted">아직 가져오지 않았습니다.</p>
              <p className="company-source mt-0.5 text-[13px] text-faint">NTIS 수집이 켜지면 사업자등록번호로 찾은 국가 R&D 과제를 보여 드립니다.</p>
            </Group>}
            {/* 11-09: '실적 증빙'(자료함 서류에서 읽은 실적)을 '직접 입력' 묶음에 합쳤다(사용자 결정, 이름은 '직접 입력' 그대로). 둘 다 회사가 넣은 실적이라 나눌 이유가 없어서.
                서류로 넣은 줄은 자료함에서 파일을 지워야 지워져 '자료함에서 보기'를, 출처 줄에 파일 이름을 둔다 */}
            <Group title="직접 입력">
              <ManualRecords serverRecords={companyId ? serverRecords?.manual : undefined} evidence={evidenceRecords} missed={missedRecords.length} waiting={waitingRecords.length} />
            </Group>
            </div>
          </Card>
        </>
      )}
      {tab === 'finance' && <Finance state={finance} onChange={setFinance} />}
      {tab === 'patents' && (
        <>
          <Card>
            <div className="company-groups">
            {/* 11-05: 공고는 특허를 볼 때 등록됐는지를 먼저 봐서(기술 평가 가점은 보통 등록 특허만) 등록 · 심사 중으로 나눈다.
                KIPRIS 등록 상태 원문(API status)을 묶는다: 등록 → 등록 특허, 공개 · 출원 · 심사 → 심사 중, 거절 · 소멸 · 취하 등 → 권리 없음(있을 때만).
                출원번호 · 출원 연월은 늘 보이고, 출원인 · 원문 상태는 자세히 보기. 회사가 '제외'한 것은 맨 아래 '제외한 특허' */}
            {/* 11-09: 시연 계정도 서버 계정과 같이 연도별로(사용자 지적: 등록 · 심사 중 묶음이 시연 계정에만 남아 있었음). 제외하면 목록에서 빠진다 */}
            {serverPatents ? <ServerPatents list={serverPatents.registered} onExclude={serverFields ? (no) => serverFields.exclude('PATENT', no) : undefined} />
              : <ServerPatents list={patents.filter((p) => p.mine !== false).map((p) => ({ applicationNo: p.no, no: p.no, title: p.title, status: p.status, date: p.date, applicant: p.applicant, regNo: '', regDate: '', regYear: Number(p.date.match(/\d{4}/)?.[0]) || 0 }))}
                onExclude={(no) => { setPatents(patents.map((x) => (x.no === no ? { ...x, mine: false } : x))); if (!locked) showToast(REANALYSIS_DELETED_TOAST); return Promise.resolve(true) }} />}
            </div>
            <ManualPatents known={serverPatents ? serverPatents.registered.map((p) => p.no) : patents.map((p) => p.no)} serverList={companyId ? serverPatents?.manual : undefined} />
          </Card>
        </>
      )}
      {/* 관심 분야(API 6.10A): 계약 이력으로 분야를 추정하던 '지금 하고 있는 분야'는 백엔드가 주지 않아 뺐다(11-02). 변경자 · 시각은 API updatedBy · updatedAt */}
      {tab === 'fields' && (
        <Card>
          <Interests showLabel={false} />
        </Card>
      )}
      </ServerFieldContext.Provider></EditContext.Provider>
      {editable && editing && <EditBar editing changed={Object.keys(drafts).length} onStart={() => {}} onCancel={stopEditing} onSave={saveEdits} />}
      {tab === 'hidden' && <HiddenNotices />}
  </>
  return (
    <div ref={pageRef} className="workspace-page company-page company-facts document-deck-page mx-auto max-w-6xl px-5 sm:px-8" data-show-sources={showSources} {...candidateGuard}>
      <header className="document-page-header">
        <h1 className="page-name">{(profile && legalNameOf(profile)) || user?.company || '회사 정보'}</h1>
        <span className="company-head-actions">
          {companyId && profile && <ProfileSyncControl companyId={companyId} lastSyncAt={profile.lastSyncAt} admin={user?.role !== '멤버' && !locked} onDone={() => loadProfile(user).then(setProfile).catch(() => undefined)} />}
          <span className="company-detail-slot" style={NO_DETAIL_TABS.includes(tab) ? { visibility: 'hidden' } : undefined} aria-hidden={NO_DETAIL_TABS.includes(tab) || undefined}>{detailSwitch}</span>
        </span>
      </header>
      <LockedBanner what="회사 정보 입력" className="mt-6" />
      <div className="document-deck-root">
        <nav className="notice-card-nav" aria-label="회사 정보 바로가기">
          <div ref={tabStrip} role="tablist" aria-label="회사 정보"
            onKeyDown={event => {
              const index = { ArrowLeft: tabIndex - 1, ArrowRight: tabIndex + 1, Home: 0, End: TABS.length - 1 }[event.key]
              if (index === undefined) return
              event.preventDefault()
              const next = TABS[index]
              if (!next) return
              changeTab(next.value)
              document.getElementById(`company-tab-${next.value}`)?.focus({ preventScroll: true })
            }}>
            {TABS.map(item => {
              const count = !exampleData && EXAMPLE_ONLY_TABS.includes(item.value) ? 0 : tabCounts[item.value]
              return <button key={item.value} id={`company-tab-${item.value}`} type="button" role="tab"
                aria-selected={item.value === tab} aria-controls="company-tab-panel" tabIndex={item.value === tab ? 0 : -1}
                onClick={() => changeTab(item.value)}>
                {item.label}{!!count && <span className="document-tab-count">{count}</span>}
              </button>
            })}
          </div>
        </nav>
        <div ref={swipeRef} className="company-tab-stage">
          <AnimatePresence initial={false} custom={slide.direction}>
            <CompanyTabPanel key={tab} tab={tab} direction={slide.direction} panelRef={panelRef}
              onKeyDown={event => {
                if (event.target !== event.currentTarget || event.altKey || event.ctrlKey || event.metaKey || draftOpen()) return
                const box = event.currentTarget
                const up = ['ArrowUp', 'PageUp'].includes(event.key) && box.scrollTop <= 1
                const down = ['ArrowDown', 'PageDown'].includes(event.key) && box.scrollTop + box.clientHeight >= box.scrollHeight - 1
                if ((up && tabIndex > 0) || (down && tabIndex < TABS.length - 1)) {
                  event.preventDefault()
                  if (!event.repeat) turnAtEdge(tabIndex + 1 + (up ? -1 : 1))
                  return
                }
                const next = event.key === 'ArrowLeft' ? TABS[tabIndex - 1] : event.key === 'ArrowRight' ? TABS[tabIndex + 1] : undefined
                if (next) { event.preventDefault(); changeTab(next.value) }
              }}>
              {panel}
            </CompanyTabPanel>
          </AnimatePresence>
        </div>
      </div>
      <AnimatePresence>{conflicts.length > 0 && <ConflictDialog items={conflicts} onCancel={() => setConflicts([])} onConfirm={commitEdits} />}</AnimatePresence>
      {/* 서버 계정의 409 SOURCE_CONFLICT: 서버가 준 공공 값 · 출처 · 기준일로 묻는다 */}
      <AnimatePresence>{serverConflict && <ConflictDialog items={[serverConflict.item]} onCancel={serverConflict.cancel} onConfirm={serverConflict.confirm} />}</AnimatePresence>
    </div>
  )
}

/**
 * 평소엔 숨기는 기본 정보(11-03): 사람이 읽어도 판단할 게 없는 행정 코드는 '자세히 보기' · '정보 수정' 때만 보인다.
 * 사업자 상태는 제재와 같이 정상(계속사업자)일 때만 숨기고, 휴업 · 폐업이면 늘 보인다
 */
// 판정에 늘 공공 값을 쓰는 칸(API PUBLIC_REQUIRED, 11-04): 회사가 고쳐도 판정이 안 바뀌어 수정 단추를 두지 않는다. 다르면 나라장터에서 정정한다
const PUBLIC_ONLY = ['조달업체 등록', '부정당업자 제재']
const ADMIN_CODES = ['법인등록번호', '상장 구분', '과세 유형', '제조 구분']
const hiddenUsually = (b: ProfileItem) => ADMIN_CODES.includes(b.label) || (b.label === '사업자 상태' && b.value === '계속사업자')

/** 본사 주소 앞에 본사 지역을 굵게 붙인다. 주소가 지역 이름으로 시작하면 겹치지 않게 그 부분을 뗀다 */
// region: 프로필의 본사 지역(headquartersRegion 시도 이름)
const withRegion = (address: string, region: string) => region && address.startsWith(region) ? `${region} · ${address.slice(region.length).trim()}` : address

/** 설립일 옆 업력(11-02): 공고는 '업력 N년 이상'으로 묻는데 날짜만 있으면 계산해야 해서. 기준일은 화면 기준 날짜(TODAY) */
const withYears = (date: string) => {
  const m = date.match(/(\d{4})년\s*(\d{1,2})월\s*(\d{1,2})일/)
  if (!m) return date
  const [y, mo, d] = [Number(m[1]), Number(m[2]), Number(m[3])]
  const years = TODAY.getFullYear() - y - (TODAY.getMonth() + 1 < mo || (TODAY.getMonth() + 1 === mo && TODAY.getDate() < d) ? 1 : 0)
  return `${date} · 업력 ${years}년`
}

/** 나라장터 구분의 한 줄 설명(11-02: 뜻이 안 읽혀서). 실제 쓰임은 백엔드와 확인 필요 */
const G2B_CAPTION: Record<string, string> = {
  '제조 구분': '물품 공고의 제조사 · 공급사 구분',
}

/**
 * 기업 규모(11-02): 값은 공공 자료(중소기업), 그 안의 소기업 · 중기업 구분은 회사에 묻는다(예전엔 자격·인증 탭의 질문).
 * 답하지 않았고 그 답이 필요한 공고가 있으면 빈 칸처럼 회색 줄 + 답 단추, 답했으면 '중소기업 · 소기업'과 수정
 */
function CompanySizeItem({ item }: { item: ProfileItem }) {
  const { answers, answer, notices } = useStore()
  const q = QUESTIONS.find((x) => x.id === 'small')!
  const now = answers.small
  const need = !now && notices.some((n) => n.quals.some((qual) => qual.pending === 'small'))
  return (
    // 11-03: 답을 기다릴 때도 다른 칸처럼 반 칸(두 칸 배치 통일). 예전엔 꺾일까 봐 줄 전체를 썼다
    <div className={`border-b border-line py-3.5 ${need ? 'is-unfilled' : ''}`}>
      <dt className="text-[13px] text-faint">{item.label}</dt>
      <dd className="mt-0.5">
        {/* 답을 기다릴 땐 '중소기업 · [소기업] [중기업]' 한 줄(11-02: 질문 문장까지 넣으니 좁은 칸에서 세 줄로 꺾임). 무엇을 고르는지는 단추에 마우스를 올리면 */}
        {need ? (
          <span className="flex flex-wrap items-center gap-x-2 gap-y-1.5">
            <span className="text-[16px] font-semibold">{item.value}</span>
            <span className="text-faint" aria-hidden>·</span>
            {q.options.map((o) => <button key={o.value} type="button" title="중소기업 확인서에 적힌 기업 구분을 고릅니다" onClick={() => answer('small', o.value)} className="company-answer-btn">{o.label}</button>)}
          </span>
        ) : <span className="text-[16px] font-semibold">{item.value}{now && ` · ${q.options.find((o) => o.value === now)?.label}`}</span>}
        {now && <button type="button" onClick={() => answer('small', null)} className="ml-2 text-[13px] text-faint underline underline-offset-2 hover:text-ink">수정</button>}
        <SourceLine src={item.src} sub={item.detail} />
      </dd>
    </div>
  )
}

/** 탭 안 내용(11-03): 흰 바탕 · 회색 테두리 상자 하나에 묶음을 담는다(사용자 요청으로 상자를 다시 둠). 설명 · 단추는 상자 밖 위 줄(tabNote). 묶음 이름이 제목 역할을 한다 */
function Card({ children }: { children: ReactNode }) {
  return <section className="company-tab-body">{children}</section>
}

/** 탭 안 묶음(11-02 A안): 묶음 이름과 한 줄 설명. 탭에 어떤 틀이 있는지 왼쪽만 훑어도 보이게 한다 */
// 설명은 옆 항목 이름을 다시 읽어 주기만 하면 뺀다(11-02: 글자만 많아 보임). 규칙 · 건수처럼 새 정보를 주는 설명만 남긴다
const BASIC_GROUPS: { title: string; desc?: string }[] = [
  { title: '사업자 정보' }, // 11-04: '회사' → '사업자 정보'(탭 전체가 회사 정보라 첫 묶음 이름이 너무 넓어서)
  { title: '규모 · 소재지' },
  { title: '인력' },
]
const PROC_GROUPS: { title: string; desc?: string }[] = [
  { title: '나라장터 등록' },
  { title: '인증 · 면허' },
  { title: '제재', desc: '제재 중이면 입찰에 참여할 수 없습니다' },
]
// 공고가 묻는 자격 질문이 들어갈 묶음과 칸 이름(11-03: 따로 있던 '공개 자료에 없는 자격' 묶음을 없애고 내용 자리로)
const QUESTION_GROUP: Record<string, string> = { isms: '인증 · 면허', registration: '나라장터 등록', software: '나라장터 등록' }
const QUESTION_LABEL: Record<string, string> = { isms: 'ISMS 인증', registration: '경쟁입찰참가자격', software: '소프트웨어사업자 신고' }
// 인증을 묻는 질문의 인증 종류 코드(CERT_TYPES)
const QUESTION_CERT: Record<string, string> = { isms: 'ISMS' }

/**
 * 공고가 묻는 자격(11-03): 답하기 전엔 빈 칸과 같은 회색 줄 + 고르는 단추, 답하면 값과 '수정'.
 * 회사가 답한 값이라 입찰 때 증빙이 필요하다는 말은 출처 줄에(자세히 보기)
 */
/** 인증 한 칸에 들어가는, 공고가 물어 받은 인증 하나. has: 가졌다고 답함. certType: 인증 종류 코드(목록에 넣은 것과 겹치는지 볼 때) */
type CertAsk = { key: string; name: string; certType?: string; value?: string; has: boolean; options: { label: string; pick: () => void }[] }

/** 면허 · 인증 목록 읽기: 회사가 고친 적이 없으면 처음 값(올린 서류에서 읽은 것). 저장은 edits에 JSON 글로(시연용) */
function readRegistry(saved: string | undefined, initial: RegistryEntry[]): RegistryEntry[] {
  if (!saved) return initial
  try { return JSON.parse(saved) as RegistryEntry[] } catch { return initial }
}
const until = (d?: string) => { if (!d) return ''; const [y, m, day] = d.split('-').map(Number); return `${y}년 ${m}월 ${day}일까지` }
// 유효기간(YYYY-MM-DD)이 오늘보다 앞이면 지남. 기간을 넣지 않은 건 알 수 없어 표시하지 않는다
const expired = (d?: string) => !!d && d < TODAY.toLocaleDateString('sv-SE', { timeZone: 'Asia/Seoul' })

/**
 * 개수만 보이고 목록은 마우스를 올리면 뜨는 칸(11-03: 공급 품목 9개). 밑줄이 '올려 보면 더 있다'는 표시.
 * 키보드로 가도(focus) 뜬다. 목록 창은 카드 안이라 z-20(메뉴 30보다 아래)
 */
// readonly: 서버 계정은 공급 품목을 나라장터 값으로 보기만(직접 입력 연결 전)
/** 나라장터 등록 업종(11-06): 한 줄에 업종 하나, 대표 업종이 맨 위. 이름 옆에 업종 코드는 옅게. 공공 기록이라 보기만 */
function IndustryItem({ label, list, src }: { label: string; list: { name: string; code: string; lead: boolean }[]; src: SourceKey }) {
  return (
    <div className="border-b border-line py-3.5 company-span-2">
      <dt className="text-[13px] text-faint">{label}</dt>
      <dd className="mt-0.5">
        <ul className="company-industry-list">
          {list.map((c) => (
            <li key={c.code || c.name}>
              <span className="text-[16px] font-semibold">{c.name}</span>
              <span className="text-[13px] text-faint"> {c.code}{c.lead ? ' · 대표 업종' : ''}</span>
            </li>
          ))}
        </ul>
        <SourceLine src={src} />
      </dd>
    </div>
  )
}

function ListCountItem({ label, list: initial, src, readonly = false }: { label: string; count: string; list: string[]; src: SourceKey; readonly?: boolean }) {
  // 11-04: 공급 품목도 다른 칸처럼 마우스를 올리면 수정(쉼표로 나눠 입력). 고친 목록은 '직접 입력'으로 따로 두고, 삭제하면 나라장터 목록으로 돌아간다
  const { edits, editInfo } = useStore()
  const id = `proc:${label}`
  const edited = edits[id]
  const list = edited ? edited.split(',').map((x) => x.trim()).filter(Boolean) : initial
  const [open, setOpen] = useState(false)
  const [draft, setDraft] = useState('')
  const start = () => { setDraft(list.join(', ')); setOpen(true) }
  const save = () => { const next = draft.split(',').map((x) => x.trim()).filter(Boolean); editInfo(id, next.length && next.join(', ') !== initial.join(', ') ? next.join(', ') : null); setOpen(false) }
  return (
    <div className="py-3.5">
      <dt className="text-[13px] text-faint">{label}</dt>
      <dd className="mt-0.5 min-w-0">
        {open ? (
          <span className="company-one is-wide">
            <input autoFocus value={draft} onChange={(e) => setDraft(e.target.value)} onKeyDown={(e) => { if (e.key === 'Enter') save(); if (e.key === 'Escape') setOpen(false) }} aria-label={`${label} 고치기 (쉼표로 나눔)`} placeholder="품목 이름을 쉼표로 나눠 입력" />
            <Button type="button" onClick={save} variant="fill" size="sm">저장</Button>
            <Button variant="line" size="sm" type="button" onClick={() => setOpen(false)}>취소</Button>
          </span>
        ) : (
          <span className="company-multi-item">
            <span className="company-hover-list">
              <button type="button" aria-describedby={`list-${label}`} className="text-[16px] font-semibold">{list.length}개</button>
              <span id={`list-${label}`} role="tooltip" className="company-hover-list-pop">{list.join(', ')}</span>
            </span>
            {!readonly && <span className="company-item-actions is-row">
              <button type="button" onClick={start}>수정</button>
              {edited && <button type="button" onClick={() => editInfo(id, null)} aria-label={`${label} 직접 입력 삭제`}>삭제</button>}
            </span>}
          </span>
        )}
        <SourceLine src={edited ? 'input' : src} />
      </dd>
    </div>
  )
}

/**
 * 면허 · 인증 목록(11-03, API 6.11 licenses · certifications에 맞춤).
 * 한 건 = 종류(목록에서 고르기, 없으면 기타 + 이름) · 번호(선택) · 유효기간(선택). 한 줄에 하나씩 수정 · 삭제, 맨 아래 추가.
 * 인증은 공고가 물어 받은 인증도 같은 칸에: 있다고 답한 것은 목록 아래, 아직 답하지 않은 것은 회색 줄, 없다고 답한 것은 맨 아래 옅게.
 * 목록에 이미 넣은 종류를 공고가 물으면(예: ISMS) 따로 묻지 않는다
 */
// serverField · serverList: 서버 계정(11-06)이면 목록은 프로필의 항목들이고, 추가 · 수정 · 삭제는 한 건씩 서버에 보낸다(API 6.11 licenses · certifications)
function RegistryField({ id, label, types, initial, asks = [], serverField, serverList, swRegistered = SW_INDUSTRY_REGISTERED }: { id: string; label: string; types: readonly { code: string; name: string }[]; initial: RegistryEntry[]; asks?: CertAsk[]; serverField?: 'licenses' | 'certifications'; serverList?: RegistryEntry[]; swRegistered?: boolean }) {
  const { edits, editInfo } = useStore()
  const server = useContext(ServerFieldContext)
  const onServer = !!server && !!serverField && !!serverList
  const list = serverList ?? readRegistry(edits[id], initial)
  // 서버 저장: 종류 · 번호(범위)가 바뀌면 고칠 수 없어 새로 넣고 예전 것을 지운다
  const saveOnServer = async (entry: RegistryEntry, prev?: RegistryEntry) => {
    const { scope, value } = registryItem(serverField!, entry)
    const moved = !!prev?.itemId && (prev.type !== entry.type || (prev.no ?? '') !== (entry.no ?? ''))
    if (moved) return (await server!.saveItem(serverField!, label, scope, value)) && (await server!.removeItem(prev!.itemId!))
    return server!.saveItem(serverField!, label, scope, value, prev?.itemId)
  }
  // 무기한은 인증만(11-11 BE1). 면허는 받지 않는다
  const isCert = serverField ? serverField === 'certifications' : label === '인증'
  const typeName = (e: RegistryEntry) => e.type === 'OTHER' ? e.name || '기타' : types.find((t) => t.code === e.type)?.name ?? e.type
  const covered = (a: CertAsk) => !!a.certType && a.certType !== 'OTHER' && list.some((e) => e.type === a.certType)
  const held = asks.filter((a) => a.has && !covered(a))
  const pending = asks.filter((a) => !a.value && !covered(a))
  const lacking = asks.filter((a) => a.value && !a.has && !covered(a))
  // 처음 값과 같아지면 저장을 지워 처음 상태로(면허를 다 지우면 다시 '입력하기')
  const save = (next: RegistryEntry[]) => editInfo(id, JSON.stringify(next) === JSON.stringify(initial) ? null : JSON.stringify(next))
  // 고치는 중인 건: 'new'는 추가, 숫자는 그 줄
  const [form, setForm] = useState<number | 'new' | null>(null)
  const [draft, setDraft] = useState<RegistryEntry>({ type: '', src: 'input' })
  const open = (at: number | 'new') => { setForm(at); setDraft(at === 'new' ? { type: '', src: 'input' } : list[at]) }
  const ready = !!draft.type && (draft.type !== 'OTHER' || !!draft.name?.trim())
  const commit = () => {
    if (!ready) return
    const entry: RegistryEntry = { type: draft.type, name: draft.type === 'OTHER' ? draft.name?.trim() : undefined, no: draft.no?.trim() || undefined, until: isCert && draft.noExpiry ? undefined : draft.until || undefined, noExpiry: isCert && draft.noExpiry ? true : undefined, src: form === 'new' ? 'input' : draft.src }
    // 11-09: 줄을 바로 닫고 값을 먼저 보인다(실패하면 되돌리고 알림)
    if (onServer) { void saveOnServer(entry, form === 'new' ? undefined : list[form as number]); setForm(null); return }
    save(form === 'new' ? [...list, entry] : list.map((e, i) => (i === form ? entry : e)))
    // 공고가 묻던 인증을 목록에 넣으면 그 질문에도 '있음'으로 답한다(먼저 채울 정보 · 채운 정보와 맞게)
    asks.filter((a) => a.certType && a.certType !== 'OTHER' && a.certType === entry.type && !a.has).forEach((a) => a.options[0]?.pick())
    setForm(null)
  }
  const nothing = list.length === 0 && held.length === 0
  const formRow = (
    <span className="company-one company-registry-form">
      <Dropdown variant="inline" autoFocus label={`${label} 종류`} placeholder={`${label} 종류`} value={draft.type} options={types.map((t) => ({ value: t.code, label: t.name }))} onChange={(v) => setDraft({ ...draft, type: v })} />
      {draft.type === 'OTHER' && <input value={draft.name ?? ''} onChange={(e) => setDraft({ ...draft, name: e.target.value })} placeholder={`${label} 이름`} aria-label={`${label} 이름`} />}
      <input value={draft.no ?? ''} onChange={(e) => setDraft({ ...draft, no: e.target.value })} placeholder="번호 (선택)" aria-label={`${label} 번호`} className="is-short" />
      <div className="company-registry-date"><span aria-hidden>유효기간 (선택)</span><DatePicker label={`${label} 유효기간`} value={isCert && draft.noExpiry ? '' : draft.until ?? ''} disabled={isCert && !!draft.noExpiry} onChange={(value) => setDraft({ ...draft, until: value })} /></div>
      {isCert && <label className="company-registry-check"><input type="checkbox" checked={!!draft.noExpiry} onChange={(e) => setDraft({ ...draft, noExpiry: e.target.checked, ...(e.target.checked ? { until: undefined } : {}) })} />무기한</label>}
      <Button type="button" onClick={commit} disabled={!ready} variant="fill" size="sm">저장</Button>
      <Button variant="line" size="sm" type="button" onClick={() => setForm(null)}>취소</Button>
      {draft.type === 'SW_BUSINESS' && swRegistered && <span className="company-registry-note">나라장터 등록 업종(소프트웨어사업자 1468)으로 이미 확인되어 넣지 않아도 됩니다.</span>}
    </span>
  )
  // 11-03: 면허 · 인증은 목록이 길어서 두 칸 배치에서도 각각 한 줄 전체를 쓴다(반 칸으로 했다가 사용자 요청으로 되돌림).
  // 비어 있어도 회색 줄로 두지 않는다(넓은 회색 띠에 단추 하나만 있어 떠 보이고, 공고가 요구하지 않는 칸이라 할 일도 아니어서). 묻는 인증만 회색 줄
  return (
    <div className="company-span-2 py-3.5">
      <dt className="text-[13px] text-faint">{label}</dt>
      <dd className="mt-0.5 min-w-0">
        {nothing && form === null ? (
          // 11-03: 빈 칸도 '추가'와 같은 테두리 단추(검은 '입력하기'가 탭에서 가장 진해 보여서). 무엇을 넣는지 이름에 쓴다
          <Button type="button" onClick={() => open('new')} size="sm" className="company-add-btn">{label} 추가</Button>
        ) : (
          <span className="company-multi">
            {/* 11-04: 유효기간이 지난 건 가진 인증 아래로 내리고 옅게(공고 자격에서는 없는 것과 같아서). '기간 고치기'로 새 기간을 넣으면 다시 위로 */}
            {[false, true].map((late) => <Fragment key={String(late)}>{late && held.map((a) => <CertAskLine key={a.key} ask={a} />)}{list.map((e, i) => [e, i] as const).filter(([e]) => (!(isCert && e.noExpiry) && expired(e.until)) === late).map(([e, i]) => form === i ? <span key={i}>{formRow}</span> : (
              <span key={i} className={`company-multi-item ${late ? 'is-expired' : ''}`}>
                <span className="text-[16px] font-semibold">
                  {late && e.until && <RegistryExpiryHelp name={typeName(e)} endDate={e.until} />}
                  {typeName(e)}
                </span>
                {late && <Button size="sm" onClick={() => open(i)}>기간 고치기</Button>}
                <span className="company-source text-[13px] text-faint">{[e.no && `번호 ${e.no}`, e.noExpiry ? '무기한' : until(e.until), SOURCE[e.src], e.doc && `파일 ${e.doc}`].filter(Boolean).join(' · ')}</span>
                <span className="company-item-actions">
                  <button type="button" onClick={() => open(i)}>수정</button>
                  <button type="button" onClick={() => { if (onServer) { if (e.itemId) void server!.removeItem(e.itemId); return } save(list.filter((_, j) => j !== i)) }} aria-label={`${typeName(e)} 삭제`}>삭제</button>
                </span>
              </span>
            ))}</Fragment>)}
            {form === 'new' ? formRow : form === null && <Button type="button" onClick={() => open('new')} size="sm" className="company-add-btn">{label} 추가</Button>}
          </span>
        )}
        {/* 공고가 묻는데 아직 답하지 않은 인증: 다른 빈 칸과 같은 회색 줄(한 판으로 묶지 않는다, 11-03) */}
        {pending.length > 0 && (
          <span className="company-cert-ask">
            <span className="company-cert-ask-title">공고가 묻는 인증</span>
            {pending.map((a) => (
              <span key={a.key} className="company-cert-ask-row">
                <span>{a.name}</span>
                <span className="flex flex-wrap gap-2">{a.options.map((o) => <button key={o.label} type="button" onClick={o.pick} className="company-answer-btn">{o.label}</button>)}</span>
              </span>
            ))}
          </span>
        )}
        {lacking.length > 0 && <span className="company-cert-lacking">{lacking.map((a) => <CertAskLine key={a.key} ask={a} muted />)}</span>}
      </dd>
    </div>
  )
}

function RegistryExpiryHelp({ name, endDate }: { name: string; endDate: string }) {
  const id = useId()
  return <>
    <button type="button" className="company-expiry-toggle" popoverTarget={id} aria-label={`${name} 유효기간 만료 안내`}>
      <CircleHelp size={16} aria-hidden />
    </button>
    <span id={id} popover="auto" className="company-expiry-help">
      유효기간이 <time dateTime={endDate}>{koDateText(endDate)}</time>에 끝났습니다.
    </span>
  </>
}

// 공고 질문으로 받은 인증 한 줄: 이름(없다고 답했으면 '· 없음'을 붙여 옅게)과 '수정'. 수정은 답을 지우지 않고 고르는 단추를 연다
function CertAskLine({ ask, muted = false }: { ask: CertAsk; muted?: boolean }) {
  const [open, setOpen] = useState(false)
  return (
    <span className="company-multi-item">
      <span className={muted ? 'text-[16px] text-muted' : 'text-[16px] font-semibold'}>{ask.name}{muted && ` · ${ask.value}`}</span>
      {!muted && <span className="company-source text-[13px] text-faint">공고 질문에 답함</span>}
      {open ? (
        <span className="flex flex-wrap items-center gap-2">
          {ask.options.map((o) => <button key={o.label} type="button" aria-pressed={o.label === ask.value} onClick={() => { o.pick(); setOpen(false) }} className="company-answer-btn">{o.label}</button>)}
          <button type="button" onClick={() => setOpen(false)} className="company-text-btn">취소</button>
        </span>
      ) : <span className="company-item-actions"><button type="button" onClick={() => setOpen(true)}>수정</button></span>}
    </span>
  )
}

// '수정'은 답을 지우지 않고 고르는 단추만 다시 연다(고르면 그 답으로 바뀐다)
function AskedItem({ label, value, options }: { label: string; value?: string; options: { label: string; pick: () => void }[] }) {
  const [open, setOpen] = useState(false)
  return (
    <div className={`py-3.5 ${value ? '' : 'is-unfilled'}`}>
      <dt className="text-[13px] text-faint">{label}</dt>
      {value && !open ? (
        <dd className="min-w-0">
          <span className="text-[16px] font-semibold">{value}</span>
          <button type="button" onClick={() => setOpen(true)} className="ml-2 text-[13px] text-faint underline underline-offset-2 hover:text-ink">수정</button>
          <SourceLine src="input" sub="입찰 때 증빙 서류 필요" />
        </dd>
      ) : (
        // 높이 · 글자는 빈 칸의 '입력하기' 단추와 같게(11-02). 고르는 단추라 채우지 않고 테두리만
        <dd className="flex flex-wrap items-center gap-2">
          {options.map((o) => <button key={o.label} type="button" aria-pressed={o.label === value} onClick={() => { o.pick(); setOpen(false) }} className="company-answer-btn">{o.label}</button>)}
          {open && <button type="button" onClick={() => setOpen(false)} className="text-[13px] text-faint underline underline-offset-2 hover:text-ink">취소</button>}
        </dd>
      )}
    </div>
  )
}
/**
 * 특허 한 줄(11-03): 이름 · 정보. 마우스를 올리면 '수정'이 나오고, 누르면 그 줄에 '우리 특허 · 아님'이 열린다(다른 칸의 수정과 같은 모양).
 * 서버는 맞음 · 아님만 저장한다(확인 전으로 되돌리는 값이 없다)
 */
// 특허 묶음(등록 · 심사 중 · 권리 없음 · 제외)은 11-09에 지웠다. 시연 계정도 서버 계정처럼 연도별(ServerPatents)

/**
 * 직접 추가한 특허(API 6.11 CERTIFICATION patents · USER_SUPPLEMENT · UNVERIFIED). KIPRIS에서 못 찾은 우리 특허를 더한다.
 * 11-11 BE1 안내: 값은 목록 [{ applicationNo, title?, status?, applicationDate?, registrationNo?, registrationDate?, applicants? }].
 * 출원번호만 필수(빈 목록 · 출원번호 없음은 422), scope는 보내지 않는다(서버가 itemKey를 붙인다). 선택 칸은 서버가 형식을 보지 않아 FE가 맞춰 보낸다:
 * 날짜는 YYYY-MM-DD, 등록번호는 숫자만(KIPRIS처럼 13자리 — 9자리로 넣으면 뒤에 0000), 출원인은 쉼표로 나눠 목록
 * 출원번호는 숫자 13자리, '10-2023-0012345'처럼 2 · 4 · 7자리로 끊어 보인다. 이미 목록에 있는 번호는 받지 않는다
 */
const MANUAL_PATENTS_ID = 'patents:manual'
const patentNoShow = (d: string) => [d.slice(0, 2), d.slice(2, 6), d.slice(6, 13)].filter(Boolean).join('-')
// 상태(등록 · 공개 · 출원) 칸은 11-11에 뺐다: KIPRIS 특허 줄에도 상태를 보이지 않아서(받는 특허가 모두 등록 특허)
type ManualPatent = { itemId?: string; no: string; title?: string; status?: string; applicationDate?: string; registrationNo?: string; registrationDate?: string; applicants?: string[] }
type PatentDraft = { no: string; title: string; status?: string; applicationDate: string; registrationNo: string; registrationDate: string; applicants: string }
const EMPTY_PATENT: PatentDraft = { no: '', title: '', applicationDate: '', registrationNo: '', registrationDate: '', applicants: '' }
// 날짜 칸: '2023.05.12'처럼 넣고 서버에는 2023-05-12로
const toDay = (typed: string) => { const d = typed.replace(/\D/g, '').slice(0, 8); return d.length > 6 ? `${d.slice(0, 4)}-${d.slice(4, 6)}-${d.slice(6)}` : d.length > 4 ? `${d.slice(0, 4)}-${d.slice(4)}` : d }
// 달력에 있는 날만(11-13: 2026-02-31은 모양만 맞고 없는 날이라 서버가 422로 거절한다)
const dayOk = (v: string) => {
  if (!v) return true
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(v)
  if (!m) return false
  const date = new Date(Date.UTC(+m[1], +m[2] - 1, +m[3]))
  return date.getUTCFullYear() === +m[1] && date.getUTCMonth() === +m[2] - 1 && date.getUTCDate() === +m[3]
}
const regDigits = (v: string) => { const d = v.replace(/\D/g, ''); return d.length === 9 ? `${d}0000` : d }
// serverList: 서버 계정이면 회원이 더한 특허 항목(한 건 = 항목 하나). 저장 · 삭제는 한 건씩 서버(API 6.11 patents)에 보낸다
function ManualPatents({ known, serverList }: { known: string[]; serverList?: ManualPatent[] }) {
  const { edits, editInfo } = useStore()
  const { locked } = useAccess()
  const server = useContext(ServerFieldContext)
  const onServer = !!server && !!serverList
  // 시연 계정: 예전에는 출원번호 글자만 저장했다(문자열이면 출원번호만 있는 특허로 읽는다)
  const list: ManualPatent[] = serverList ?? (() => { try { return (JSON.parse(edits[MANUAL_PATENTS_ID] ?? '[]') as (string | ManualPatent)[]).map((x) => (typeof x === 'string' ? { no: x } : x)) } catch { return [] } })()
  // form: 'new'은 추가, 숫자는 그 줄 수정(11-11: 수정도 같은 칸, API 6.11 PATCH — 범위(itemKey)는 그대로 값만 바뀐다)
  const [form, setForm] = useState<number | 'new' | null>(null)
  const [draft, setDraft] = useState<PatentDraft>(EMPTY_PATENT)
  const [left, setLeft] = useState<Record<string, boolean>>({})
  const digits = draft.no.replace(/\D/g, '')
  const shown = patentNoShow(digits)
  const dup = known.includes(shown) || list.some((p, i) => p.no === shown && i !== form)
  const datesOk = dayOk(draft.applicationDate) && dayOk(draft.registrationDate)
  // 11-11: 특허 이름도 필수(사용자 결정 — 추천 판정이 특허 이름으로 기술 분야를 보기 때문). 서버는 출원번호만 필수라 화면에서만 막는다
  const ready = digits.length === 13 && !dup && datesOk && !!draft.title.trim()
  const set = (k: keyof PatentDraft) => (e: { target: { value: string } }) => { setDraft({ ...draft, [k]: k === 'applicationDate' || k === 'registrationDate' ? toDay(e.target.value) : e.target.value }); setLeft({ ...left, [k]: false }) }
  const save = (next: ManualPatent[]) => { editInfo(MANUAL_PATENTS_ID, next.length ? JSON.stringify(next) : null); if (!locked) showToast(next.length < list.length ? REANALYSIS_DELETED_TOAST : REANALYSIS_TOAST) }
  const done = () => { setDraft(EMPTY_PATENT); setLeft({}); setForm(null) }
  const edit = (i: number) => { const p = list[i]; setDraft({ no: p.no.replace(/\D/g, ''), title: p.title ?? '', status: p.status, applicationDate: p.applicationDate ?? '', registrationNo: p.registrationNo ? patentRegNoText(p.registrationNo) : '', registrationDate: p.registrationDate ?? '', applicants: p.applicants?.join(', ') ?? '' }); setLeft({}); setForm(i) }
  const commit = () => {
    if (!ready) { setLeft({ no: true, title: true, applicationDate: true, registrationDate: true }); return }
    const applicants = draft.applicants.split(',').map((a) => a.trim()).filter(Boolean)
    const entry: ManualPatent = { no: shown, title: draft.title.trim() || undefined, status: draft.status, applicationDate: draft.applicationDate || undefined, registrationNo: regDigits(draft.registrationNo) || undefined, registrationDate: draft.registrationDate || undefined, applicants: applicants.length ? applicants : undefined }
    if (onServer) {
      const value = { applicationNo: digits, ...(entry.title && { title: entry.title }), ...(entry.status && { status: entry.status }), ...(entry.applicationDate && { applicationDate: entry.applicationDate }), ...(entry.registrationNo && { registrationNo: entry.registrationNo }), ...(entry.registrationDate && { registrationDate: entry.registrationDate }), ...(entry.applicants && { applicants: entry.applicants }) }
      void server!.saveItem('patents', '특허', {}, [value], typeof form === 'number' ? list[form].itemId : undefined); done(); return
    }
    save(typeof form === 'number' ? list.map((x, i) => (i === form ? entry : x)) : [...list, entry]); done()
  }
  const remove = (p: ManualPatent) => {
    if (onServer) { if (p.itemId) void server!.removeItem(p.itemId); return }
    save(list.filter((x) => x.no !== p.no))
  }
  const dayError = (k: 'applicationDate' | 'registrationDate') => left[k] && !dayOk(draft[k]) ? '2023.05.12처럼 연 · 월 · 일을 넣어 주세요.' : ''
  const formRow = (
            <li className="company-record-form" onKeyDown={(e) => { if ((e.target as HTMLElement).tagName !== 'INPUT') return; if (e.key === 'Enter') { e.preventDefault(); commit() } if (e.key === 'Escape') done() }}>
              {/* 11-11: 특허 이름을 맨 위로(사용자 요청). 목록에서도 이름이 가장 먼저 보여서 */}
              <label className="is-wide"><span>특허 이름 <b>필수</b></span><input autoFocus value={draft.title} onChange={set('title')} onBlur={() => setLeft({ ...left, title: true })} placeholder="예: 문서 검색을 위한 질의 응답 장치 및 방법" />
                {left.title && !draft.title.trim() && <small className="company-record-field-error">특허 이름을 넣어 주세요.</small>}
              </label>
              <label><span>출원번호 <b>필수</b></span>
                <input value={shown} onChange={(e) => { setDraft({ ...draft, no: e.target.value.replace(/\D/g, '').slice(0, 13) }); setLeft({ ...left, no: false }) }} onBlur={() => setLeft({ ...left, no: true })} inputMode="numeric" placeholder="10-2023-0012345" />
                {left.no && digits.length > 0 && digits.length < 13 && <small className="company-record-field-error">출원번호 13자리를 넣어 주세요.</small>}
                {dup && <small className="company-record-field-error">이미 목록에 있는 특허입니다.</small>}
              </label>
              <label><span>출원일</span>
                <input value={draft.applicationDate.replace(/-/g, '.')} onChange={set('applicationDate')} onBlur={() => setLeft({ ...left, applicationDate: true })} inputMode="numeric" placeholder="예: 2023.05.12" />
                {dayError('applicationDate') && <small className="company-record-field-error">{dayError('applicationDate')}</small>}
              </label>
              <label><span>등록번호</span><input value={draft.registrationNo} onChange={set('registrationNo')} inputMode="numeric" placeholder="예: 10-2781088" /></label>
              <label><span>등록일</span>
                <input value={draft.registrationDate.replace(/-/g, '.')} onChange={set('registrationDate')} onBlur={() => setLeft({ ...left, registrationDate: true })} inputMode="numeric" placeholder="예: 2025.03.10" />
                {dayError('registrationDate') && <small className="company-record-field-error">{dayError('registrationDate')}</small>}
              </label>
              <label className="is-wide"><span>출원인</span><input value={draft.applicants} onChange={set('applicants')} placeholder="여럿이면 쉼표로 나눕니다. 예: 주식회사 포티투마루, 한국OO연구원" /></label>
              <span className="company-record-form-actions">
                <Button type="button" onClick={commit} disabled={!ready} variant="fill" size="sm">저장</Button>
                <Button variant="line" size="sm" type="button" onClick={done}>취소</Button>
              </span>
            </li>
  )
  return (
    <div className="company-groups is-follow">
      <Group title={`직접 추가 ${list.length}건`}>
        <ul className="company-patent-list">
          {list.map((p, i) => form === i ? <Fragment key={p.no}>{formRow}</Fragment> : (
            <li key={p.no} className="company-multi-item company-record">
              <span className="text-[16px] font-semibold">{p.title || <span className="tabular-nums">{p.no}</span>}</span>
              <span className="company-item-actions"><button type="button" onClick={() => edit(i)}>수정</button><button type="button" onClick={() => remove(p)} aria-label={`${p.title || p.no} 삭제`}>삭제</button></span>
              {/* 11-11: KIPRIS 특허 줄과 같은 모양(사용자 지적) — 평소엔 이름만, 자세히 보기에 '등록 번호 · 등록일 · 출원 번호 · 출원 연월 · 출원인 · 출처' 한 줄 */}
              <PatentDetail reg={[p.registrationNo && patentRegNoText(p.registrationNo), p.registrationDate && koDateText(p.registrationDate)].filter(Boolean).join(' · ') || undefined}
                app={[p.no, p.applicationDate && koMonthText(p.applicationDate)].filter(Boolean).join(' · ')} applicants={p.applicants?.join(', ') || undefined} source={`${SOURCE.input} · 확인 전`} />
            </li>
          ))}
          {form === 'new' ? formRow : form === null && <li><Button type="button" onClick={() => { setDraft(EMPTY_PATENT); setLeft({}); setForm('new') }} size="sm" className="company-add-btn">특허 추가</Button></li>}
        </ul>
      </Group>
    </div>
  )
}
const koMonthText = (iso: string) => { const m = iso.match(/^(\d{4})-(\d{2})/); return m ? `${m[1]}년 ${Number(m[2])}월` : iso }
const koDateText = (iso: string) => { const m = iso.match(/^(\d{4})-(\d{2})-(\d{2})/); return m ? `${m[1]}년 ${Number(m[2])}월 ${Number(m[3])}일` : iso }
const patentRegNoText = (raw: string) => { const d = raw.replace(/\D/g, ''); return d.length === 13 ? `${d.slice(0, 2)}-${d.slice(2, 9)}` : raw }

// onExclude(서버 계정, 11-06): 제외는 서버에서 되돌릴 수 없어서 그 줄에서 한 번 더 묻고 보낸다
/**
 * 서버 등록 특허(11-06): KIPRIS가 등록 특허만 주므로 등록 · 심사 중 묶음 대신 등록 연도로 묶는다(실적 탭과 같은 틀).
 * 42건처럼 많아서 최근 3년(올해 포함)만 펼치고 그 전은 '이전 n건 보기'로 접는다. 이름으로 찾으면 접힌 것까지 모두 찾는다.
 * 한 줄: 이름 / 등록번호 · 등록일, 자세히 보기에 출원번호 · 출원 연월 · 출원인 · 출처
 */
/**
 * 등록 특허(KIPRIS) — 11-08 A안: 특허 수가 회사마다 크게 달라서(10건 안팎 ~ 1,600건 넘게) 많을 때는 연도별 건수만 한 줄씩 보이고,
 * 연도를 누르면 그 해 특허를 펼친다(한 해가 많으면 30건씩 더 보기). 적으면(20건 이하) 예전처럼 모두 펼쳐 둔다.
 * 검색은 늘 전체에서 찾고, 찾은 것은 연도별로 펼쳐 보인다
 */
const PATENT_FEW = 20
const PATENT_YEAR_PAGE = 30
function ServerPatents({ list, onExclude }: { list: RegisteredPatent[]; onExclude?: (applicationNo: string) => Promise<boolean> }) {
  const [query, setQuery] = useState('')
  const [openYears, setOpenYears] = useState<number[]>([])
  const [more, setMore] = useState<Record<number, number>>({})
  const q = query.trim().replace(/\s+/g, '').toLowerCase()
  const found = q ? list.filter((p) => p.title.replace(/\s+/g, '').toLowerCase().includes(q)) : list
  const row = (p: RegisteredPatent) => (
    <PatentRow key={p.applicationNo || p.no} title={p.title} mine onPick={() => undefined}
      info={<PatentDetail reg={[p.regNo, p.regDate].filter(Boolean).join(' · ') || undefined} app={[p.no, p.date].filter(Boolean).join(' · ')} applicants={p.applicant || undefined} source={SOURCE.kipris} />}
      onExclude={onExclude ? () => onExclude(p.applicationNo) : undefined} />
  )
  const years = [...new Set(list.map((p) => p.regYear))].sort((a, b) => b - a)
  const toggle = (y: number) => setOpenYears((o) => (o.includes(y) ? o.filter((x) => x !== y) : [...o, y]))
  return (
    <Group title={`등록 특허 ${list.length.toLocaleString('ko-KR')}건`} desc="기술 평가 가점에 주로 인정됩니다">
      {/* 11-12: 검색칸은 왼쪽 묶음 이름 칸(112px) 밑이 아니라 목록 바로 위에(좁아서 눈에 안 띄었음, 사용자 결정) */}
      {list.length > 0 && <input type="search" value={query} onChange={(e) => setQuery(e.target.value)} placeholder="특허 이름 검색" aria-label="특허 이름 검색" className="document-search company-patent-search" />}
      {!list.length ? <p className="text-[15px] text-muted">등록된 특허가 없습니다.</p>
        : !found.length ? <p className="text-[15px] text-muted">검색어가 들어간 특허가 없습니다.</p>
        : q || list.length <= PATENT_FEW ? <YearGroups items={found} year={(p) => p.regYear} render={(p) => row(p)} />
        : (
          <ul className="company-patent-years">
            {years.map((y) => {
              const inYear = list.filter((p) => p.regYear === y)
              const open = openYears.includes(y)
              const limit = more[y] ?? PATENT_YEAR_PAGE
              return (
                <li key={y}>
                  <button type="button" aria-expanded={open} onClick={() => toggle(y)} className="company-patent-year-row">
                    <span className="company-patent-year-name">{y ? `${y}년` : '연도 모름'}</span>
                    <span className="company-patent-year-count">{inYear.length.toLocaleString('ko-KR')}건</span>
                    <ChevronDown className={`ml-auto size-4 text-faint transition-transform ${open ? 'rotate-180' : ''}`} aria-hidden />
                  </button>
                  {open && <>
                    <ul className="company-patent-list">{inYear.slice(0, limit).map(row)}</ul>
                    {inYear.length > limit && <Button type="button" onClick={() => setMore({ ...more, [y]: limit + PATENT_YEAR_PAGE })} size="sm" className="company-add-btn">{Math.min(PATENT_YEAR_PAGE, inYear.length - limit)}건 더 보기 · 남은 {inYear.length - limit}건</Button>}
                  </>}
                </li>
              )
            })}
          </ul>
        )}
    </Group>
  )
}

/**
 * 특허 자세히 보기(11-11 A안, 사용자 결정): 줄글 대신 '등록 · 출원 · 출원인' 이름표를 왼쪽에 두고 한 줄에 하나, 맨 아래 출처.
 * 자세히 보기를 켜면 줄 아래에 펼쳐지고, 꺼져 있으면 줄에 마우스를 올렸을 때(터치는 누르면) 작은 창으로 뜬다(사용자 요청)
 */
function PatentDetail({ reg, app, applicants, source }: { reg?: string; app?: string; applicants?: string; source: string }) {
  return (
    <span className="company-patent-detail">
      {reg && <><span>등록</span><span>{reg}</span></>}
      {app && <><span>출원</span><span>{app}</span></>}
      {applicants && <><span>출원인</span><span>{applicants}</span></>}
      <span className="company-patent-detail-src">{source}</span>
    </span>
  )
}
function PatentRow({ title, info, mine, onPick, onExclude }: { title: string; info: ReactNode; mine: boolean; onPick: (mine: boolean) => void; onExclude?: () => Promise<boolean> }) {
  // 11-05: '수정 → 우리 특허 · 아님' 고르기는 말이 어색해서 바로 하는 단추 하나로. 우리 특허면 '제외', 제외한 것은 '되돌리기'(마우스를 올리면)
  const [asking, setAsking] = useState(false)
  const exclude = () => { setAsking(false); void onExclude!() }
  return (
    <li className="company-multi-item company-record">
      <span className={`text-[16px] font-semibold ${mine ? '' : 'text-faint line-through'}`}>{title}</span>
      {asking ? (
        <span className="company-one">
          <span className="text-[15px]">우리 회사 특허가 아니면 판정 근거에서 뺍니다. 다시 넣을 수 없습니다.</span>
          <Button type="button" onClick={exclude} variant="fill" size="sm">빼기</Button>
          <Button variant="line" size="sm" type="button" onClick={() => setAsking(false)}>취소</Button>
        </span>
      ) : <span className="company-item-actions"><button type="button" onClick={() => (onExclude ? setAsking(true) : onPick(!mine))} aria-label={`${title} ${mine ? '제외' : '되돌리기'}`}>{mine ? '제외' : '되돌리기'}</button></span>}
      {/* 11-06: 등록번호 · 날짜도 자세히 보기로(사용자 요청). 연도별로 묶여 있어 늘 보일 필요가 없고, 이름만 보이는 편이 훑기 쉬워서 */}
      {info}
    </li>
  )
}


/**
 * 실적 목록(11-04): 특허 · 인증과 같은 모양(줄 구분선 없이 간격으로 나눔).
 * 이름 한 줄, 아래에 발주기관 · 금액, 그 아래 연도 · 발주기관 · 공동수급 지분은 늘 보인다
 * (공고가 같은 · 비슷한 기관 경험과 지분만큼의 금액을 보아서). 출처 · 기준일만 자세히 보기
 */
/**
 * 공공 자료에서 가져온 줄의 '제외'(11-06): 누르면 그 줄에서 한 번 더 묻고 서버에 보낸다. 서버에서 되돌릴 수 없어서 확인을 한 번 더 둔다.
 * 특허 줄(PatentRow)과 같은 말 · 같은 모양
 */
function ExcludeAction({ label, what, onExclude }: { label: string; what: string; onExclude: () => Promise<boolean> }) {
  const [asking, setAsking] = useState(false)
  if (!asking) return <span className="company-item-actions"><button type="button" onClick={() => setAsking(true)} aria-label={`${label} 제외`}>제외</button></span>
  return (
    <span className="company-one">
      <span className="text-[15px]">우리 회사 {what}이 아니면 판정 근거에서 뺍니다. 다시 넣을 수 없습니다.</span>
      <Button type="button" variant="fill" size="sm" onClick={() => { setAsking(false); void onExclude() }}>빼기</Button>
      <Button variant="line" size="sm" type="button" onClick={() => setAsking(false)}>취소</Button>
    </span>
  )
}

/**
 * 공공 자료 다시 받기(11-06, API 6.10 profile-syncs): 회사명 오른쪽에 '받은 날'을 늘 보이고, 관리자만 '다시 받기'.
 * 누르면 6개 출처를 새로 받고(3초마다 상태 확인), 끝나면 프로필을 다시 불러온다. 프로필 새 판이 몇 초 늦게 생겨서 끝난 뒤 4초 기다린다.
 * 받지 못한 출처가 있으면 알림에 이름을 적는다.
 * 작업 번호(syncId)를 이 브라우저에 회사별로 기억해 둔다(11-08). 받는 중에 새로 고치거나 다른 화면에 갔다 와도 그 번호로 이어서 상태를 보고,
 * 끝나면 지운다. 서버는 받는 중에 다시 눌러도 새 작업을 만들지 않으므로, 다른 브라우저에서 모르는 채 눌러도 겹치지 않는다
 */
const SYNC_SOURCE_NAME: Record<string, string> = { NTS: '국세청', FSC: '금융위원회', G2B: '나라장터', NPS: '국민연금', NTIS: 'NTIS', KIPRIS: '특허청' }
function ProfileSyncControl({ companyId, lastSyncAt, admin, onDone }: { companyId: string; lastSyncAt: string | null; admin: boolean; onDone: () => Promise<unknown> }) {
  const [running, setRunning] = useState(false)
  const alive = useRef(true)
  // 개발 모드는 효과를 두 번 돌려(붙였다 뗐다 다시 붙임) 붙을 때마다 다시 켠다
  useEffect(() => { alive.current = true; return () => { alive.current = false } }, [])
  // 기억해 둔 작업이 있으면 이어서 본다(받는 중에 새로 고친 경우). 개발 모드의 두 번 실행에도 한 번만
  const resumed = useRef(false)
  useEffect(() => {
    const saved = readSync(companyId)
    if (saved && !resumed.current) { resumed.current = true; void start(saved) }
  }, [companyId]) // eslint-disable-line react-hooks/exhaustive-deps
  const start = async (resumeId?: string) => {
    setRunning(true)
    try {
      let view = resumeId ? await getProfileSync(companyId, resumeId) : await requestProfileSync(companyId)
      writeSync(companyId, view.syncId)
      while (isSyncRunning(view.jobStatus)) {
        await new Promise((r) => setTimeout(r, 3000))
        if (!alive.current) return
        view = await getProfileSync(companyId, view.syncId)
      }
      writeSync(companyId, null)
      await new Promise((r) => setTimeout(r, 4000))
      if (!alive.current) return
      await onDone()
      const failed = view.sourceStatuses.filter((x) => x.status === 'FAILED').map((x) => SYNC_SOURCE_NAME[x.source] ?? x.source)
      showToast(failed.length ? `공공 자료를 새로 받았습니다. ${failed.join(' · ')} 자료는 받지 못했습니다.` : '공공 자료를 새로 받았습니다.')
    } catch (error) {
      writeSync(companyId, null)
      // 이어 보던 작업을 못 찾으면(지워짐 · 다른 회사) 조용히 '다시 받기'로 돌아간다
      if (!resumeId) showToast(error instanceof ApiError ? error.message : '공공 자료를 받지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')
    } finally { if (alive.current) setRunning(false) }
  }
  const day = lastSyncAt ? new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', month: 'long', day: 'numeric' }).format(new Date(lastSyncAt)) : null
  return (
    <span className="company-sync">
      {running ? '공공 자료를 받는 중입니다' : day ? `공공 자료 ${day} 기준` : '공공 자료를 아직 받지 않았습니다'}
      {/* 11-12: 밑줄 글자 → 다른 작은 단추와 같은 테두리 단추(사용자 결정) */}
      {admin && !running && <Button type="button" variant="line" size="sm" onClick={() => void start()}>다시 받기</Button>}
    </span>
  )
}

/**
 * 국민연금 사업장(11-06 A안): 따로 줄을 두지 않고 '직원 수' 칸 아래 작은 글씨로 붙인다(출처 줄과 같이 '자세히 보기'를 켜야 보임).
 * 국민연금은 사업자번호 앞 6자리와 상호로만 찾을 수 있어 자동으로 고른 사업장이 틀릴 수 있다. '사업장 바꾸기'로 후보를 펼쳐 맞는 곳을 고른다(승인).
 * 확인 전 후보만 있으면(골라야 할 일이 있으면) 자세히 보기와 상관없이 늘 보인다.
 * 서버가 사업장마다 1건만 준다(BE1 11-06 중복 수정 병합). 다시 받아도 candidateId · 승인 결과가 그대로다
 */
// 11-09: 시연 계정도 같은 줄(서버 계정과 틀을 맞춤). 시연은 예시 사업장 두 곳을 이 화면에서만 고른다
const DEMO_WORKPLACES: WorkplaceCandidate[] = [
  { candidateId: 'demo-wp-1', name: '(주)사이42', regionCode: '11', dataMonth: '202510', state: 'APPROVED', reviewedBy: { type: 'SYSTEM', name: null }, reviewedAt: null },
  { candidateId: 'demo-wp-2', name: '사이42 부산지점', regionCode: '26', dataMonth: '202510', state: 'UNREVIEWED', reviewedBy: null, reviewedAt: null },
]
function WorkplaceLine({ companyId, onChanged }: { companyId?: string; onChanged?: () => Promise<unknown> }) {
  const [list, setList] = useState<WorkplaceCandidate[] | null>(companyId ? null : DEMO_WORKPLACES)
  const [open, setOpen] = useState(false)
  const [sending, setSending] = useState(false)
  const { locked } = useAccess()
  const load = () => (companyId ? listWorkplaceCandidates(companyId).then(setList).catch(() => setList([])) : Promise.resolve())
  useEffect(() => { void load() }, [companyId]) // eslint-disable-line react-hooks/exhaustive-deps
  if (!list || !list.length) return null
  const chosen = list.find((c) => c.state === 'APPROVED')
  const pending = !chosen && list.some((c) => c.state === 'UNREVIEWED')
  const month = (m: string | null) => (m && /^\d{6}$/.test(m) ? `${m.slice(0, 4)}년 ${Number(m.slice(4))}월 자료` : '')
  const decide = async (c: WorkplaceCandidate, decision: 'APPROVED' | 'REJECTED') => {
    if (!companyId) {
      // 시연: 고른 곳만 '지금 쓰는 사업장', 예전에 쓰던 곳은 확인 전으로
      setList((l) => (l ?? []).map((x) => (x.candidateId === c.candidateId ? { ...x, state: decision } : decision === 'APPROVED' && x.state === 'APPROVED' ? { ...x, state: 'UNREVIEWED' } : x)))
      setOpen(false)
      if (!locked) showToast(REANALYSIS_TOAST)
      return
    }
    setSending(true)
    try {
      const { data, warnings } = await decideWorkplace(companyId, c.candidateId, decision)
      watchReanalysis(companyId, data.dispatchRequestId)
      await Promise.all([load(), onChanged?.()])
      setOpen(false)
      showToast(reanalysing(warnings) ? REANALYSIS_TOAST : decision === 'APPROVED' ? '국민연금 사업장을 정했습니다.' : '이 사업장을 뺐습니다.')
    } catch (error) {
      showToast(error instanceof ApiError ? error.message : '저장하지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')
    } finally { setSending(false) }
  }
  const head = chosen ? `국민연금 사업장: ${chosen.name}` : pending ? `국민연금 사업장 후보 ${list.length}곳 중 우리 사업장을 골라 주십시오` : '국민연금 사업장을 정하지 않았습니다'
  return (
    <span className={`company-source mt-0.5 block text-[13px] text-faint ${pending || open ? 'is-always' : ''}`}>
      {head}
      {' · '}
      <button type="button" aria-expanded={open} onClick={() => setOpen(!open)} className="company-text-btn">{open ? '닫기' : chosen ? '사업장 바꾸기' : '사업장 고르기'}</button>
      {open && (
        <span className="company-industry-list mt-2 grid">
          {list.map((c) => (
            <span key={c.candidateId} className="flex flex-wrap items-baseline gap-x-3">
              <span className={`text-[14px] ${c.state === 'REJECTED' ? 'line-through' : 'font-semibold text-ink'}`}>{c.name}</span>
              <span>{[month(c.dataMonth), c.state === 'APPROVED' ? '지금 쓰는 사업장' : c.state === 'REJECTED' ? '뺀 사업장' : '확인 전'].filter(Boolean).join(' · ')}</span>
              {c.state !== 'APPROVED' && <button type="button" disabled={sending} onClick={() => void decide(c, 'APPROVED')} className="company-text-btn">이 사업장이 맞습니다</button>}
              {c.state === 'APPROVED' && <button type="button" disabled={sending} onClick={() => void decide(c, 'REJECTED')} className="company-text-btn">우리 사업장 아님</button>}
            </span>
          ))}
        </span>
      )}
    </span>
  )
}


/**
 * 실적 한 줄. 11-11(사용자 결정): 자세히 보기를 특허와 같은 틀로 — 줄글 대신 '기간 · 금액 · 서류' 이름표를 왼쪽에 두고 한 줄에 하나, 맨 아래 출처.
 * 자세히 보기를 켜면 줄 아래에 펼쳐지고, 꺼져 있으면 마우스를 올렸을 때(터치는 누르면) 작은 창으로. 값이 없는 줄은 뺀다
 */
function RecordRow({ title, amount, meta, period, contract, state, total, file, src, actions }: { title: string; amount: string; meta: string; period?: string; contract?: string; state?: string; total?: string; file?: string; src: SourceKey; actions?: ReactNode }) {
  return (
    <li className="company-multi-item company-record">
      <span className="text-[16px] font-semibold">{title}</span>
      {/* '공고 n건 근거'는 11-04에 뺐다(후순위): 실적 → 근거 공고 목록을 주는 API가 없어서. 생기면 누르면 펼쳐지는 공고 링크 목록으로 */}
      {actions}
      {/* 11-04: 금액도 이름 옆이 아니라 아래 줄로(이름만 한 줄에 두는 게 깔끔해서). 발주기관 · 금액 순 */}
      <span className="company-record-meta">{meta && `${meta} · `}<span className="company-record-amount">{amount}</span></span>
      <span className="company-patent-detail">
        {period && <><span>기간</span><span>{period}</span></>}
        {contract && <><span>계약일</span><span>{contract}</span></>}
        {state && <><span>상태</span><span>{state}</span></>}
        {total && <><span>금액</span><span>{total}</span></>}
        {file && <><span>서류</span><span>{file}</span></>}
        <span className="company-patent-detail-src">{SOURCE[src]}{src !== 'user' && src !== 'input' && ` · ${COLLECTED_AT}`}</span>
      </span>
    </li>
  )
}
const periodText = (start?: string | null, end?: string | null) => start || end ? `${monthKo(start ?? undefined) || '시작 모름'} ~ ${monthKo(end ?? undefined) || '종료 모름'}` : undefined

/**
 * 실적 연도별 묶음(11-04): 나라장터 · NTIS · 직접 입력이 같은 틀을 쓴다. 최근 연도 먼저, 연도는 왼쪽 칸에 한 번만, 묶음 사이는 가는 선.
 * render의 i는 원래 목록의 순서(수정 · 삭제에 쓴다). 연도가 0이면 '연도 모름'으로 맨 아래
 */
function YearGroups<T>({ items, year, render }: { items: T[]; year: (t: T) => number; render: (t: T, i: number) => ReactNode }) {
  const years = [...new Set(items.map(year))].sort((a, b) => b - a)
  return (
    <div className="company-record-years">
      {years.map((y) => (
        <div key={y} className="company-record-year">
          <span className={`company-record-year-label ${y ? '' : 'is-unknown'}`}>{y || '연도 모름'}</span>
          <ul className="company-patent-list">{items.map((t, i) => [t, i] as const).filter(([t]) => year(t) === y).map(([t, i]) => render(t, i))}</ul>
        </div>
      ))}
    </div>
  )
}

/**
 * 자료에서 찾은 실적(11-05 A안): 자료함에 올린 실적 증빙에서 찾은 실적을 실적 탭 맨 위에서 확인한다.
 * 확인은 값이 들어갈 자리에서 한다(이미 있는 실적과 나란히 봐야 같은 사업인지 알 수 있어서). 자료함은 파일만 보관하고 여기로 보낸다.
 * API 9.3은 실적 하나가 후보 하나라 반영 · 수정 · 제외를 실적 단위로 정한다. 반영하면 아래 '실적 증빙' 묶음으로 내려간다
 */
const DOC_RECORD_FIELDS = ['사업명', '발주처', '수행 기간', '계약금액'] as const
const evidenceDocs = (files: WorkspaceDocument[]) => files.filter((f) => f.kind === 'PROJECT_EVIDENCE' && f.draftText === undefined)
// 확인 전: 아직 정하지 않은 실적 증빙(읽는 중 · 읽지 못함 포함)
export const pendingEvidence = (files: WorkspaceDocument[]) => evidenceDocs(files).filter((f) => !f.reviewedAt && evidenceState(f) !== 'done').sort((a, b) => b.updatedAt.localeCompare(a.updatedAt))
/**
 * 실적 서류 한 건의 상태(11-12). 서버 자료는 읽은 값이 화면에 없고 처리 상태(API 6.12-1)만 오므로 그 상태로 가른다
 * (예전엔 읽은 값이 없으면 모두 '찾은 실적이 없습니다'로 보여, 서버에서 읽기에 실패한 서류도 '못 찾음'으로 보였다).
 * found: 찾은 실적을 여기서 고른다 · remote-found: 서버가 찾은 후보(고르는 화면은 자료함) · failed: 다시 읽기 · reading · waiting: 기다림
 * none: 실적을 찾지 못함 · 읽을 수 없는 형식(고를 게 없어 '확인 전'에 두지 않는다) · done: 이미 확인함
 */
type EvidenceState = 'found' | 'remote-found' | 'failed' | 'reading' | 'waiting' | 'none' | 'done'
function evidenceState(f: WorkspaceDocument): EvidenceState {
  if (f.remote) {
    const status = processingOf(f)?.status
    if (status === 'PROCESSING') return 'reading'
    if (status === 'WAITING') return 'waiting'
    if (status === 'FAILED' || processingOf(f)?.nextAction === 'REPROCESS') return 'failed'
    if (status === 'CANDIDATES_READY') return 'remote-found'
    if (status === 'CONFIRMED') return 'done'
    return 'none'
  }
  if (f.processing === 'processing') return 'reading'
  if (f.processing === 'failed') return 'failed'
  if (f.waitReason) return 'waiting'
  return f.extraction?.values.length ? 'found' : 'none'
}
function docRecord(file: WorkspaceDocument) {
  const get = (label: string) => { const v = file.extraction?.values.find((x) => x.label === label); return v && v.decision !== 'reject' ? (v.decision === 'correct' ? v.corrected ?? v.value : v.value) : undefined }
  const period = get('수행 기간')
  return { title: get('사업명'), client: get('발주처'), period, amount: get('계약금액'), year: Number(period?.match(/\d{4}(?=[-.]\d)/g)?.at(-1)) || 0 }
}
// 11-12: 서류에서 읽은 기간 · 금액은 아래 실적 목록과 같은 표기로 보인다('2025-02-03 ~ 2025-09-30' → '2025년 2월 ~ 2025년 9월', '410,000,000원' → '4.1억 원').
// 읽은 글자 그대로는 고치기 칸에만 둔다(원본과 대조해 고칠 때 필요해서). 형식을 못 읽으면 읽은 글자 그대로
const docPeriodText = (raw?: string) => { const d = raw?.match(/\d{4}[-.]\d{1,2}/g); return d?.length ? periodText(d[0].replace('.', '-').replace(/-(\d)$/, '-0$1'), d[1]?.replace('.', '-').replace(/-(\d)$/, '-0$1')) ?? raw : raw }
const docAmountText = (raw: string) => (/^[\d,\s]+원?$/.test(raw.trim()) ? won(Number(raw.replace(/\D/g, ''))) : raw)
const docValueText = (label: string, raw: string) => (label === '수행 기간' ? docPeriodText(raw) ?? raw : label === '계약금액' ? docAmountText(raw) : raw)
// 이미 있는 나라장터 실적과 발주처 · 사업명이 같으면 같은 사업으로 본다(같은 실적을 두 번 세지 않게 알리기만 한다)
const sameContract = (r: ReturnType<typeof docRecord>) => CONTRACTS.find((c) => c.title === r.title || (!!r.client && c.agency === r.client && Number(c.end?.slice(0, 4)) === r.year))

function PendingRecords({ files }: { files: WorkspaceDocument[] }) {
  const library = useDocuments()
  const original = useOriginal()
  const { status, locked } = useAccess()
  const [editing, setEditing] = useState<string | null>(null)
  const [draft, setDraft] = useState<Record<string, string>>({})
  const decide = async (file: WorkspaceDocument, decision: 'accept' | 'reject' | 'edit') => {
    if (status !== 'verified') { showToast(LOCKED_TOAST[status]); return }
    const values = file.extraction?.values ?? []
    const next = values.map((v) => {
      if (decision !== 'edit') return { ...v, decision, corrected: undefined }
      const typed = draft[v.id]?.trim()
      return typed && typed !== v.value ? { ...v, decision: 'correct' as const, corrected: typed } : { ...v, decision: 'accept' as const, corrected: undefined }
    })
    if (await library.save([{ ...file, extraction: { ...file.extraction!, values: next, status: 'confirmed' }, reviewedAt: new Date().toISOString() }])) {
      setEditing(null)
      if (!locked && decision !== 'reject') showToast(REANALYSIS_TOAST)
    }
  }
  return (
    <ul className="company-doc-records">
      {files.map((file) => {
        const state = evidenceState(file)
        if (state === 'reading') return <li key={file.id} className="company-doc-record is-quiet"><span className="company-doc-file">{file.name}</span><span>실적을 찾는 중입니다.</span></li>
        if (state === 'waiting') return <li key={file.id} className="company-doc-record is-quiet"><span className="company-doc-file">{file.name}</span><span>자동 추출 대기 중입니다. 읽으면 여기에서 확인합니다.</span></li>
        // 다시 읽기는 올린 사람 · 기업 관리자만(서버 canManage). 아니면 까닭만
        if (state === 'failed') return <li key={file.id} className="company-doc-record is-quiet"><span className="company-doc-file">{file.name}</span><span className="flex flex-wrap items-center gap-3">파일을 읽지 못했습니다.{(!file.remote || file.remote.canManage) ? <Button type="button" variant="line" size="sm" onClick={() => void library.retry(file.id)}>다시 읽기</Button> : ' 올린 사람이나 기업 관리자가 다시 읽게 할 수 있습니다.'}</span></li>
        // 서버가 찾은 실적 후보는 고르는 화면이 자료함에 있다(6.13). 여기서는 알리고 보낸다
        if (state === 'remote-found') return <li key={file.id} className="company-doc-record is-quiet"><span className="company-doc-file">{file.name}</span><span className="flex flex-wrap items-center gap-3">찾은 실적이 있습니다.<Link to="/documents" className={buttonClass('fill', 'sm')}>맞는지 확인하기</Link></span></li>
        const values = file.extraction?.values ?? []
        const r = docRecord(file)
        const same = sameContract(r)
        const page = values[0]?.evidence.split(' · ')[0]
        const open = editing === file.id
        return (
          <li key={file.id} className="company-doc-record">
            <span className="text-[16px] font-semibold">{r.title ?? '사업명을 찾지 못했습니다'}</span>
            {/* 11-09: 찾은 값을 원본과 대조할 수 있게 파일 이름을 누르면 원본(새 탭) */}
            <span className="company-doc-file">{original.viewable(file) ? <button type="button" className="company-doc-file-link" disabled={original.opening === file.id} onClick={() => void original.open(file)}>{file.name}</button> : file.name}{page && ` · ${page}`}</span>
            {open ? (
              <div className="company-doc-edit">
                {DOC_RECORD_FIELDS.map((label) => { const v = values.find((x) => x.label === label); return v && <label key={v.id}><span>{label}</span><input value={draft[v.id] ?? v.value} onChange={(e) => setDraft({ ...draft, [v.id]: e.target.value })} /></label> })}
              </div>
            ) : (
              <dl className="company-doc-values">
                {DOC_RECORD_FIELDS.filter((label) => label !== '사업명').map((label) => { const v = values.find((x) => x.label === label); return v && <div key={v.id}><dt>{label === '계약금액' ? '금액' : label === '수행 기간' ? '기간' : label}</dt><dd>{docValueText(label, v.value)}</dd></div> })}
              </dl>
            )}
            {same && !open && <p className="company-doc-same">나라장터 실적 ‘{same.title}’과 같은 사업으로 보입니다.</p>}
            <span className="company-doc-actions">
              {open ? <>
                <Button variant="fill" size="sm" disabled={library.saving} onClick={() => void decide(file, 'edit')}>고친 값으로 반영</Button>
                <button type="button" className="company-text-btn" onClick={() => setEditing(null)}>취소</button>
              </> : <>
                <Button size="sm" disabled={library.saving} onClick={() => void decide(file, 'accept')}>반영</Button>
                <Button size="sm" onClick={() => { setDraft({}); setEditing(file.id) }}>수정</Button>
                <Button size="sm" disabled={library.saving} onClick={() => void decide(file, 'reject')}>제외</Button>
                <span className="text-[13px] text-muted">반영하면 관련 공고를 다시 판정합니다.</span>
              </>}
            </span>
          </li>
        )
      })}
    </ul>
  )
}

/**
 * 서버 실적 목록(11-06, API 6.9 performance): 나라장터 · NTIS 공공 기록. 고칠 수 없어 수정 · 삭제는 없다.
 * 금액: 우리 몫이면 그대로, 계약 전체 + 지분이 있으면 우리 몫을 계산해 보이고 전체 · 지분은 자세히 보기로
 */
function ServerRecordList({ records, src, empty }: { records: RecordView[]; src: SourceKey; empty: string }) {
  // 공공 실적 제외(11-06, API 6.11C PERFORMANCE_RECORD · targetKey recordId): 우리 실적이 아니면 판정 근거에서 뺀다. 되돌리는 API는 없다
  const server = useContext(ServerFieldContext)
  if (!records.length) return <p className="text-[15px] text-muted">{empty}</p>
  return (
    <YearGroups items={records} year={(r) => Number((r.endDate ?? r.startDate ?? '').slice(0, 4)) || 0} render={(r) => {
      const total = r.totalAmount ?? (r.amountScope === 'TOTAL_CONTRACT' ? r.amount : null)
      const mine = r.amountScope === 'COMPANY_SHARE' ? r.amount : total !== null && r.shareRate !== null ? Math.floor(total * r.shareRate / 100) : null
      const amount = mine !== null ? `우리 몫 ${won(mine)}` : r.amount !== null ? `${r.amountScope === 'TOTAL_CONTRACT' ? '전체 ' : ''}${won(r.amount)}` : '금액 모름'
      const totalText = total !== null && mine !== null ? `전체 ${won(total)}${r.shareRate !== null ? ` · 지분 ${r.shareRate}%` : ''}` : undefined
      return <RecordRow key={r.recordId} title={r.title} amount={amount} meta={[r.agencyName, PARTY_ROLES.find((x) => x.code === r.partyRole)?.name].filter(Boolean).join(' · ')} period={periodText(r.startDate?.slice(0, 7), r.endDate?.slice(0, 7))} contract={r.contractDate ? koDateText(r.contractDate) : undefined} state={completionText(r.completionStatus, r.completedDate)} total={totalText} src={src}
        actions={server ? <ExcludeAction label={r.title} what="실적" onExclude={() => server.exclude('PERFORMANCE_RECORD', r.recordId)} /> : undefined} />
    }} />
  )
}

// 나라장터 계약 · 낙찰(공공 기록). 회사가 고칠 수 없는 공공 기록이라 수정 · 삭제는 없다
// 11-09: 서버 계정처럼 줄마다 '제외'(시연 계정은 이 브라우저에만 기록, edits['records:excluded'])
const EXCLUDED_CONTRACTS_ID = 'records:excluded'
function ContractList() {
  const { edits, editInfo } = useStore()
  const { locked } = useAccess()
  const excluded: string[] = (() => { try { return JSON.parse(edits[EXCLUDED_CONTRACTS_ID] ?? '[]') } catch { return [] } })()
  const exclude = (id: string) => { editInfo(EXCLUDED_CONTRACTS_ID, JSON.stringify([...excluded, id])); if (!locked) showToast(REANALYSIS_DELETED_TOAST); return Promise.resolve(true) }
  return (
    <YearGroups items={CONTRACTS.filter((c) => !excluded.includes(String(c.id)))} year={(c) => Number(c.end?.slice(0, 4)) || c.year} render={(c) => {
      const amount = contractAmount(c)
      // 11-04: 직접 입력과 같은 모양. 늘 보이는 건 발주기관 · 참여 형태 · 금액, 기간 · 전체 금액 · 지분은 자세히 보기로
      return <RecordRow key={c.id} title={c.title} amount={amount.main} meta={[c.agency, PARTY_ROLES.find((x) => x.code === c.role)?.name].filter(Boolean).join(' · ')} period={periodText(c.start, c.end)} total={amount.total} src="g2bDeal"
        actions={<ExcludeAction label={c.title} what="실적" onExclude={() => exclude(String(c.id))} />} />
    }} />
  )
}

/**
 * 직접 입력한 실적(11-04, BE 회원 수행 이력 표에 맞춤). 유형은 늘 '기타 수행 이력'이라 고르지 않는다.
 * 사업명만 필수, 나머지는 선택: 발주기관(client) · 기간(시작 · 종료) · 참여 형태(partyRole) · 금액(원, KRW) · 금액 범위(amountScope).
 * 지분율은 회원이 넣을 수 없어(항상 null) 칸을 두지 않는다. 금액 범위를 고르지 않으면 '모름'(UNKNOWN)
 */
// share: '계약 전체'를 골랐을 때 넣는 우리 지분(%). BE는 회원 지분율을 받지 않아서(항상 null) 서버에 보낼 땐
// amount = 전체 × 지분(원 미만 버림), amountScope = COMPANY_SHARE로 바꿔 보낸다. 전체 금액 · 지분은 화면에서 다시 고칠 수 있게만 둔다
// itemId: 서버 계정의 실적 항목 ID(API 6.11 project, 수행 이력 recordId와 같다)
// contract · done: 계약일 · 완료일(YYYY-MM-DD), status: 완료 상태(11-11 BE1 — 판정이 '최근 n년 내 완료 실적'을 볼 때 쓴다)
type ManualRecord = { title: string; client?: string; start?: string; end?: string; role?: string; amount?: string; scope?: string; share?: string; contract?: string; status?: string; done?: string; itemId?: string }
/** 서버 실적 → 직접 입력 칸 모양 */
const toManual = (r: RecordView): ManualRecord => ({ title: r.title, client: r.agencyName ?? undefined, start: r.startDate?.slice(0, 7), end: r.endDate?.slice(0, 7), role: r.partyRole ?? undefined, amount: r.amount !== null ? String(r.amount) : undefined, scope: r.amountScope !== 'UNKNOWN' ? r.amountScope : undefined, share: r.shareRate !== null ? String(r.shareRate) : undefined, contract: r.contractDate ?? undefined, status: r.completionStatus ?? undefined, done: r.completedDate ?? undefined, itemId: r.recordId })
/** 직접 입력 칸 → 서버 실적 값(API 6.11 PROJECT_HISTORY). 기간은 그달 1일로 보낸다 */
const toProject = (m: ManualRecord) => ({ title: m.title, projectType: 'OTHER', ...(m.client ? { client: m.client } : {}), ...(m.start ? { periodStart: `${m.start}-01` } : {}), ...(m.end ? { periodEnd: `${m.end}-01` } : {}), ...(m.role ? { partyRole: m.role } : {}), ...(m.amount ? { amount: Number(m.amount), currency: 'KRW', ...(m.scope ? { amountScope: m.scope } : {}) } : {}), ...(m.share ? { shareRate: Number(m.share) } : {}), ...(m.contract ? { contractDate: m.contract } : {}), ...(m.status ? { completionStatus: m.status } : {}), ...(m.status === 'COMPLETED' && m.done ? { completedDate: m.done } : {}) })
const MANUAL_ID = 'records:manual'
// 참여 형태 · 금액 범위 값 이름은 BE 확인 전 임시(API 대조 때 확정). 금액 범위 UNKNOWN은 고르지 않은 상태
const PARTY_ROLES = [{ code: 'SOLE', name: '단독' }, { code: 'JOINT_LEAD', name: '공동수급 대표' }, { code: 'JOINT_MEMBER', name: '공동수급 구성원' }, { code: 'SUBCONTRACT', name: '하도급' }] as const
// 완료 상태(11-11 BE1 6.11 completionStatus). 완료일은 '완료'일 때만 받는다
const COMPLETION = [{ code: 'IN_PROGRESS', name: '진행 중' }, { code: 'COMPLETED', name: '완료' }, { code: 'STOPPED', name: '중단' }] as const
const completionText = (status?: string | null, done?: string | null) => { const name = COMPLETION.find((c) => c.code === status)?.name; return name ? `${name}${status === 'COMPLETED' && done ? ` · ${koDateText(done)}` : ''}` : undefined }
// 금액 범위(amountScope)는 참여 형태로 정한다: 공동수급이면 계약 전체, 단독 · 하도급이면 우리 몫, 고르지 않으면 모름(UNKNOWN → 저장 안 함)
const scopeOf = (role?: string) => role === 'JOINT_LEAD' || role === 'JOINT_MEMBER' ? 'TOTAL_CONTRACT' : role ? 'COMPANY_SHARE' : undefined
// 기간 연도는 말이 되는지만 본다(1900 ~ 2200). 끝날 예정인 사업도 미리 넣을 수 있다
const MIN_RECORD_YEAR = 1900
const MAX_RECORD_YEAR = 2200
const monthOk = (v?: string) => !v || (/^\d{4}-(0[1-9]|1[0-2])$/.test(v) && Number(v.slice(0, 4)) >= MIN_RECORD_YEAR && Number(v.slice(0, 4)) <= MAX_RECORD_YEAR)
// 11-04: 기본 날짜 칸(----년 --월 · 달력) 대신 숫자로 '2024.03'처럼 받는다. 저장은 'YYYY-MM', 4자리 뒤에 점을 자동으로 넣는다
const toMonth = (typed: string) => { const d = typed.replace(/\D/g, '').slice(0, 6); return d.length > 4 ? `${d.slice(0, 4)}-${d.slice(4)}` : d }
const showMonth = (v?: string) => (v ?? '').replace('-', '.')
const monthKo = (v?: string) => v ? `${v.slice(0, 4)}년 ${Number(v.slice(5, 7))}월` : ''
const recordYear = (r: ManualRecord) => Number((r.end || r.start || '').slice(0, 4)) || 0
const shareOf = (r: ManualRecord) => r.scope === 'TOTAL_CONTRACT' && r.share && r.amount ? Math.floor(Number(r.amount) * Number(r.share) / 100) : null
function recordAmount(r: ManualRecord) {
  if (!r.amount) return '금액 모름'
  const mine = shareOf(r)
  if (mine !== null) return `우리 몫 ${won(mine)}`
  const value = won(Number(r.amount))
  return r.scope === 'COMPANY_SHARE' ? `우리 몫 ${value}` : r.scope === 'TOTAL_CONTRACT' ? `전체 ${value} · 지분 모름` : value
}

/** 입력 중인 금액을 반올림 없이 읽어 준다: 250000000 → '2억 5,000만 원', 12345 → '1만 2,345원' */
function wonExact(n: number) {
  const jo = Math.floor(n / 1_000_000_000_000), eok = Math.floor((n % 1_000_000_000_000) / 100_000_000), man = Math.floor((n % 100_000_000) / 10_000), rest = n % 10_000
  const parts = [jo && `${jo.toLocaleString()}조`, eok && `${eok.toLocaleString()}억`, man && `${man.toLocaleString()}만`, rest && rest.toLocaleString()].filter(Boolean)
  if (!parts.length) return '0원'
  return `${parts.join(' ')}${rest ? '원' : ' 원'}`
}

// 고르는 단추 한 줄(직접 입력 실적): 이름 위, 단추 옆으로. 고른 단추를 다시 누르면 선택을 지운다
function ChoiceRow({ label, options, value, onPick, disabled = false, hint, half = false }: { label: string; options: readonly { code: string; name: string }[]; value?: string; onPick: (v: string | undefined) => void; disabled?: boolean; hint?: string; half?: boolean }) {
  return (
    <div className={`company-record-choice ${half ? 'is-half' : ''}`} role="group" aria-label={label}>
      <span>{label}</span>
      <span className="flex flex-wrap items-center gap-2">
        {options.map((o) => <button key={o.code} type="button" disabled={disabled} aria-pressed={value === o.code} onClick={() => onPick(value === o.code ? undefined : o.code)} className="company-answer-btn">{o.name}</button>)}
        {hint && <span className="text-[13px] text-faint">{hint}</span>}
      </span>
    </div>
  )
}

// serverRecords: 서버 계정(11-06)이면 프로필의 회원 실적이고, 저장 · 삭제는 한 건씩 서버에 보낸다
function ManualRecords({ serverRecords, evidence = [], missed = 0, waiting = 0 }: { serverRecords?: RecordView[]; evidence?: WorkspaceDocument[]; missed?: number; waiting?: number }) {
  const { edits, editInfo } = useStore()
  const { locked } = useAccess()
  const server = useContext(ServerFieldContext)
  const onServer = !!server && !!serverRecords
  const list: ManualRecord[] = serverRecords ? serverRecords.map(toManual) : (() => { try { return (JSON.parse(edits[MANUAL_ID] ?? '[]') as ManualRecord[]).filter((r) => r && r.title) } catch { return [] } })()
  const removeAt = (i: number) => { if (onServer) { const id = list[i].itemId; if (id) void server!.removeItem(id); return } save(list.filter((_, j) => j !== i)) }
  const [form, setForm] = useState<number | 'new' | null>(null)
  const [draft, setDraft] = useState<ManualRecord>({ title: '' })
  const save = (next: ManualRecord[]) => { editInfo(MANUAL_ID, next.length ? JSON.stringify(next) : null); if (!locked) showToast(next.length < list.length ? REANALYSIS_DELETED_TOAST : REANALYSIS_TOAST) }
  // 칸에서 나간 뒤에만 틀렸다고 알린다(11-04: 치는 중에 오류가 뜨면 거슬려서). 다시 고치기 시작하면 오류를 숨긴다
  const [left, setLeft] = useState<{ start?: boolean; end?: boolean; share?: boolean; contract?: boolean; done?: boolean }>({})
  const open = (at: number | 'new') => { setForm(at); setLeft({}); setAskShare(false); setDraft(at === 'new' ? { title: '' } : list[at]) }
  const monthError = (v?: string) => !v || monthOk(v) ? '' : /^\d{4}-(0[1-9]|1[0-2])$/.test(v) ? `${MIN_RECORD_YEAR}~${MAX_RECORD_YEAR}년 사이로 넣어 주세요.` : '2024.03처럼 연도와 월을 넣어 주세요.'
  const periodOk = monthOk(draft.start) && monthOk(draft.end)
  const orderOk = !draft.start || !draft.end || draft.start <= draft.end
  const shareOk = !draft.share || (/^\d+(\.\d+)?$/.test(draft.share) && Number(draft.share) > 0 && Number(draft.share) <= 100)
  const joint = draft.role === 'JOINT_LEAD' || draft.role === 'JOINT_MEMBER'
  // 완료일은 시작 달보다 앞일 수 없다(BE 422)
  const completed = draft.status === 'COMPLETED'
  const doneOrderOk = !completed || !draft.done || !draft.start || draft.done >= `${draft.start}-01`
  const datesOk = dayOk(draft.contract ?? '') && (!completed || dayOk(draft.done ?? '')) && doneOrderOk
  const ready = !!draft.title.trim() && periodOk && orderOk && (!joint || shareOk) && datesOk
  // 공동수급인데 지분을 비우고 저장하려 하면 한 번 알리고, 한 번 더 누르면 그대로 저장한다(11-04: 미리 보여 주지 않음)
  const [askShare, setAskShare] = useState(false)
  const commit = () => {
    if (!ready) return
    if (joint && draft.amount && !draft.share && !askShare) { setAskShare(true); return }
    setAskShare(false)
    const clean = (v?: string) => v?.trim() || undefined
    // 금액이 없으면 금액 범위도 '모름'(BE 규칙)
    const entry: ManualRecord = { title: draft.title.trim(), client: clean(draft.client), start: clean(draft.start), end: clean(draft.end), role: clean(draft.role), amount: clean(draft.amount), scope: draft.amount ? scopeOf(draft.role) : undefined, share: draft.amount && joint ? clean(draft.share) : undefined, contract: clean(draft.contract), status: clean(draft.status), done: completed ? clean(draft.done) : undefined }
    if (onServer) {
      void server!.saveItem('project', '실적', {}, toProject(entry), form === 'new' ? undefined : list[form as number].itemId)
      setForm(null)
      return
    }
    save(form === 'new' ? [...list, entry] : list.map((e, i) => (i === form ? entry : e)))
    setForm(null)
  }
  const set = (k: keyof ManualRecord) => (e: { target: { value: string } }) => setDraft({ ...draft, [k]: k === 'amount' ? e.target.value.replace(/[^\d]/g, '').slice(0, 13) : e.target.value })
  // 칸이 많아 한 줄이 아니라 묶음으로(11-04): 사업명 / 발주기관 / 기간 / 참여 형태 / 금액(공동수급이면 + 지분). 사업명만 필수
  const formRow = (
    // Enter는 어느 칸에서든 저장 단추와 같게, Esc는 취소(11-04: 다른 탭 입력 칸과 맞춤)
    <li className="company-record-form" onKeyDown={(e) => { if ((e.target as HTMLElement).tagName !== 'INPUT') return; if (e.key === 'Enter') { e.preventDefault(); commit() } if (e.key === 'Escape') setForm(null) }}>
      <label className="is-wide"><span>사업명 <b>필수</b></span><input autoFocus value={draft.title} onChange={set('title')} placeholder="예: 고객센터 AI 상담 시스템 구축" /></label>
      <label className="is-wide"><span>발주기관</span><input value={draft.client ?? ''} onChange={set('client')} placeholder="예: 한국OO공사" /></label>
      {(['start', 'end'] as const).map((k) => (
        <label key={k}><span>{k === 'start' ? '시작' : '종료 (예정 포함)'}</span>
          <input value={showMonth(draft[k])} onChange={(e) => { setDraft({ ...draft, [k]: toMonth(e.target.value) }); setLeft({ ...left, [k]: false }) }} onBlur={() => setLeft({ ...left, [k]: true })} inputMode="numeric" placeholder="예: 2024.03" aria-invalid={!!(left[k] && monthError(draft[k]))} />
          {/* 맞으면 '2024년 3월', 나간 뒤 틀리면 그 칸 바로 아래에 이유. 종료가 시작보다 앞이면 종료 칸 아래에 */}
          {monthOk(draft[k]) && draft[k] && !(k === 'end' && left.end && !orderOk) && <small className="company-record-amount-hint">{monthKo(draft[k])}</small>}
          {left[k] && monthError(draft[k]) && <small className="company-record-field-error">{monthError(draft[k])}</small>}
          {k === 'end' && left.end && periodOk && !orderOk && <small className="company-record-field-error">시작보다 앞입니다.</small>}
        </label>
      ))}
      {/* 11-11 BE1: 판정용 계약일 · 완료 상태 · 완료일. 모두 선택이고, 완료일은 '완료'를 골랐을 때만 */}
      <label><span>계약일</span>
        <input value={(draft.contract ?? '').replace(/-/g, '.')} onChange={(e) => { setDraft({ ...draft, contract: toDay(e.target.value) }); setLeft({ ...left, contract: false }) }} onBlur={() => setLeft({ ...left, contract: true })} inputMode="numeric" placeholder="예: 2024.12.20" aria-invalid={!!left.contract && !dayOk(draft.contract ?? '')} />
        {left.contract && !dayOk(draft.contract ?? '') && <small className="company-record-field-error">2024.12.20처럼 연 · 월 · 일을 넣어 주세요.</small>}
      </label>
      <ChoiceRow label="수행 상태" options={COMPLETION} value={draft.status} onPick={(v) => setDraft({ ...draft, status: v })} />
      {completed && (
        <label><span>완료일</span>
          <input value={(draft.done ?? '').replace(/-/g, '.')} onChange={(e) => { setDraft({ ...draft, done: toDay(e.target.value) }); setLeft({ ...left, done: false }) }} onBlur={() => setLeft({ ...left, done: true })} inputMode="numeric" placeholder="예: 2025.08.31" aria-invalid={!!left.done && (!dayOk(draft.done ?? '') || !doneOrderOk)} />
          {left.done && !dayOk(draft.done ?? '') && <small className="company-record-field-error">2025.08.31처럼 연 · 월 · 일을 넣어 주세요.</small>}
          {left.done && dayOk(draft.done ?? '') && !doneOrderOk && <small className="company-record-field-error">시작보다 앞입니다.</small>}
        </label>
      )}
      {/* 11-04: 참여 형태를 먼저 묻고 금액 칸을 그 답에 맞춘다('넣은 금액은 누구 몫인가'를 따로 묻던 것을 없앰 — 같은 질문이라서).
          단독 · 하도급: 금액 하나(= 우리 몫). 공동수급: 계약 전체 금액 + 우리 지분 → 우리 몫 계산. 고르지 않으면 금액 하나(누구 몫인지 모름) */}
      <ChoiceRow label="참여 형태" options={PARTY_ROLES} value={draft.role} onPick={(v) => setDraft({ ...draft, role: v })} />
      <label><span>{joint ? '계약 전체 금액 (원)' : '금액 (원)'}</span><input value={draft.amount ? Number(draft.amount).toLocaleString() : ''} onChange={set('amount')} inputMode="numeric" placeholder="예: 250,000,000" className="is-amount" />
        {/* 숫자만으로는 얼마인지 헷갈려서 칸 아래에 '2억 5,000만 원'처럼 작게 */}
        {draft.amount && Number(draft.amount) > 0 && <small className="company-record-amount-hint">{wonExact(Number(draft.amount))}</small>}
      </label>
      {joint && (
        <label><span>우리 지분 (%)</span>
          <input value={draft.share ?? ''} onChange={(e) => { setDraft({ ...draft, share: e.target.value.replace(/[^\d.]/g, '').slice(0, 5) }); setLeft({ ...left, share: false }); setAskShare(false) }} onBlur={() => setLeft({ ...left, share: true })} inputMode="decimal" placeholder="예: 40" className="is-amount" aria-invalid={!!left.share && !shareOk} />
          {shareOk && draft.share && draft.amount && <small className="company-record-amount-hint">우리 몫 {wonExact(Math.floor(Number(draft.amount) * Number(draft.share) / 100))}</small>}
          {left.share && !shareOk && <small className="company-record-field-error">0보다 크고 100 이하로 넣어 주세요.</small>}
          {askShare && !draft.share && <small className="company-record-field-error">지분을 비워 두면 금액 조건 판정에 쓰지 않습니다. 그래도 저장하려면 저장을 한 번 더 누르세요.</small>}
        </label>
      )}
      <span className="company-record-form-actions">
        <Button type="button" onClick={commit} disabled={!ready} variant="fill" size="sm">저장</Button>
        <Button variant="line" size="sm" type="button" onClick={() => setForm(null)}>취소</Button>
      </span>
    </li>
  )
  // 연도별 묶음은 종료 연도(없으면 시작 연도) 기준. 둘 다 없으면 '연도 모름'으로 맨 아래
  return (
    <div>
      {/* 직접 입력한 실적과 자료함 서류에서 읽은 실적(11-09)을 연도별로 함께 */}
      <YearGroups items={[...list.map((r, i) => ({ manual: r, i })), ...evidence.map((f) => ({ file: f, doc: docRecord(f) }))]} year={(x) => ('manual' in x ? recordYear(x.manual) : x.doc.year)} render={(x) => {
        if ('file' in x) {
          const d = x.doc
          return <RecordRow key={x.file.id} title={d.title ?? '사업명 없음'} amount={!d.amount ? '금액 모름' : /\d/.test(d.amount) ? won(Number(d.amount.replace(/\D/g, ''))) : d.amount} meta={d.client ?? ''} period={docPeriodText(d.period) || undefined} file={x.file.name} src="user"
            actions={<span className="company-item-actions"><Link to="/documents" className="company-text-btn">자료함에서 보기</Link></span>} />
        }
        const { manual: r, i } = x
        return form === i ? <Fragment key={i}>{formRow}</Fragment> : (
        <RecordRow key={i} title={r.title} src="input"
          meta={[r.client, PARTY_ROLES.find((y) => y.code === r.role)?.name].filter(Boolean).join(' · ')}
          amount={recordAmount(r)}
          period={periodText(r.start, r.end)} contract={r.contract ? koDateText(r.contract) : undefined} state={completionText(r.status, r.done)} total={shareOf(r) !== null ? `전체 ${won(Number(r.amount))} · 지분 ${r.share}%` : undefined}
          actions={<span className="company-item-actions"><button type="button" onClick={() => open(i)}>수정</button><button type="button" onClick={() => removeAt(i)} aria-label={`${r.title} 삭제`}>삭제</button></span>} />
        )
      }} />
      {form === 'new' ? <ul className={`company-patent-list ${list.length + evidence.length ? 'company-record-after' : ''}`}>{formRow}</ul> : form === null && (
        <div className={`company-record-add ${list.length + evidence.length ? 'company-record-after' : ''}`}>
          {/* 11-09: 단추 옆 안내 문장('공공 자료에 없는 실적도 넣으면 …')은 뺐다(사용자 요청) */}
          <Button type="button" onClick={() => open('new')} size="sm" className="company-add-btn">실적 추가</Button>
        </div>
      )}
      {/* 11-12: 실적을 찾지 못한 서류는 '확인 전'에 두지 않고 여기 한 줄로(고를 게 없어서, 사용자 결정) */}
      {(missed > 0 || waiting > 0) && <p className={`company-record-missed ${list.length + evidence.length ? 'company-record-after' : ''}`}>{[missed > 0 && `서류 ${missed}건에서 실적을 찾지 못했습니다`, waiting > 0 && `서류 ${waiting}건은 자동 추출을 기다리는 중입니다`].filter(Boolean).join(' · ')} · <Link to="/documents">자료함에서 보기</Link></p>}
    </div>
  )
}

// always: '출처·기준일 보기'를 접어 둬도 늘 보인다(공공 값과 직접 입력이 다를 때 — 무엇이 맞는지 확인하려면 출처가 필요해서, 11-02)
// at: 출처에서 확인한 날짜(프로필 응답 lastCheckedAt). 없으면 예전 예시 기준일
// label: 서버가 준 출처 이름(있으면 SOURCE[src] 대신)
function SourceLine({ src, sub, at, label, always = false }: { src: SourceKey; sub?: string; at?: string; label?: string; always?: boolean }) {
  return (
    <span className={`company-source mt-0.5 block text-[13px] text-faint ${always ? 'is-always' : ''}`}>
      {sub && `${sub} · `}
      {label ?? SOURCE[src]}
      {src !== 'user' && src !== 'input' && ` · ${at ?? COLLECTED_AT}`}
    </span>
  )
}

// original은 공공 자료 값(없으면 빈 글). label · src는 공공 값과 다를 때 확인창에 쓴다
type Draft = { value: string; original: string; label: string; src: SourceKey }
type EditMode = { editing: boolean; drafts: Record<string, Draft>; setDraft: (id: string, draft: Draft) => void; save: () => void; cancel: () => void }
/** 직접 입력을 저장 · 삭제한 뒤 안내(API warnings REANALYSIS_PENDING) */
const REANALYSIS_TOAST = '저장했습니다. 바뀐 회사 정보로 분석을 다시 하고 있습니다.'
const REANALYSIS_DELETED_TOAST = '직접 입력한 값을 지웠습니다. 바뀐 회사 정보로 분석을 다시 하고 있습니다.'
/** 값 뒤 조사 '으로/로': 받침이 있으면(ㄹ 받침 제외) '으로' */
const ro = (word: string) => {
  const code = word.charCodeAt(word.length - 1) - 0xac00
  return code >= 0 && code <= 11171 && code % 28 !== 0 && code % 28 !== 8 ? '으로' : '로'
}

/** 공공 자료와 다른 값 확인(API 409 SOURCE_CONFLICT). 취소하면 아무것도 저장하지 않고 고치던 화면으로 돌아간다 */
// sourceLabel · at: 서버 계정은 409 응답의 출처 이름 · 기준일(없으면 기준일을 빼고 말한다)
type ConflictItem = Draft & { id: string; next: string; sourceLabel?: string; at?: string | null }
function ConflictDialog({ items, onCancel, onConfirm }: { items: ConflictItem[]; onCancel: () => void; onConfirm: () => void }) {
  return <Modal title="공공 자료와 다른 값" onClose={onCancel}>
    <div className="modal-scroll px-5 py-5">
      <ul className="divide-y divide-line">
        {items.map((d) => <li key={d.id} className="py-3 first:pt-0 last:pb-0">
          <p className="text-[13px] text-faint">{d.label}</p>
          <p className="mt-1 text-[15px] leading-relaxed">공공 자료({d.sourceLabel ?? SOURCE[d.src]}{d.at === null ? '' : ` · ${d.at ?? COLLECTED_AT} 기준`})에는 <b>{d.original}</b>{ro(d.original)} 되어 있습니다.</p>
          <p className="mt-0.5 text-[15px]">입력한 값 <b>{d.next}</b></p>
        </li>)}
      </ul>
      <p className="mt-4 text-[15px] font-semibold">입력한 값으로 저장할까요?</p>
      <p className="mt-1 text-[13px] text-muted">공공 자료 값은 그대로 남고, 입력한 값은 '직접 입력'으로 따로 보입니다.</p>
    </div>
    <footer className="flex justify-end gap-2 border-t border-line p-4"><Button type="button" variant="line" size="md" onClick={onCancel}>취소</Button><Button type="button" variant="fill" size="md" onClick={onConfirm}>입력한 값으로 저장</Button></footer>
  </Modal>
}
const EditContext = createContext<EditMode>({ editing: false, drafts: {}, setDraft: () => {}, save: () => {}, cancel: () => {} })

/*
 * 서버 계정의 직접 입력(API 6.11). 칸이 저장 · 삭제를 부르면 서버에 보내고 프로필을 다시 받는다.
 * 409 SOURCE_CONFLICT면 확인창(ask)을 띄우고, 확인하면 confirmConflict + acknowledgedObservationId로 다시 보낸다(그사이 공공 값이 또 바뀌면 다시 묻는다).
 * 412 VERSION_CONFLICT(다른 곳에서 먼저 고침)면 기억한 버전을 버리고 새로 불러온다
 */
type ServerConflict = { item: ConflictItem; confirm: () => void; cancel: () => void }
type ServerFields = {
  /** 저장(없으면 새로, 이 브라우저에서 저장한 적이 있으면 수정). 성공하면 true */
  // quiet: 성공 안내를 띄우지 않는다(여러 칸을 한꺼번에 저장하는 재무 탭은 탭이 한 번만 안내)
  save: (field: string, label: string, input: string, scope?: Record<string, unknown>, quiet?: boolean) => Promise<boolean>
  remove: (field: string, scope?: Record<string, unknown>, quiet?: boolean) => Promise<void>
  /**
   * 한 건씩 따로인 항목(면허 · 인증 · 실적)은 항목 ID로 다룬다. itemId가 없으면 새로, 있으면 그 항목을 고친다(범위는 못 바꾼다).
   * 값 모양은 부르는 쪽이 서버 모양 그대로 준다. 성공하면 true
   */
  saveItem: (field: string, label: string, scope: Record<string, unknown>, value: unknown, itemId?: string) => Promise<boolean>
  removeItem: (itemId: string) => Promise<boolean>
  /** 공공 자료에서 가져온 특허 · 실적을 판정 근거에서 뺀다(API 6.11C). 되돌리는 API는 없다 */
  exclude: (targetType: 'PATENT' | 'PERFORMANCE_RECORD', targetKey: string) => Promise<boolean>
}
const ServerFieldContext = createContext<ServerFields | null>(null)
type Confirm = { confirmConflict?: boolean; acknowledgedObservationId?: string }
const reanalysing = (warnings: { code: string }[]) => warnings.some((w) => w.code === 'REANALYSIS_PENDING')

// 11-09: 저장 · 삭제는 화면을 먼저 바꾸고(patch) 서버에는 뒤에서 보낸다. 실패하면 되돌리고 알린다.
// 프로필 다시 받기는 이 회사의 보내는 중인 요청이 모두 끝났을 때 한 번만(중간에 받으면 아직 안 보낸 값이 잠깐 예전 값으로 돌아가 보여서).
// 11-09 사용자 요청: 시연 계정처럼 저장 뒤 '다시 분석합니다' 알림도 띄운다. 여러 칸을 한꺼번에 보내도 다 끝난 뒤 한 번만(quiet는 부르는 쪽이 따로 알림)
const inflight: Record<string, number> = {}
const done: Record<string, { saved: boolean; removed: boolean }> = {}
function serverFieldsFor(companyId: string, { reload, ask, patch }: { reload: () => Promise<unknown>; ask: (conflict: ServerConflict | null) => void; patch: (fn: (view: ProfileView) => ProfileView) => void }): ServerFields {
  const run = async <T,>(op: () => Promise<T>, kind?: 'saved' | 'removed'): Promise<T> => {
    inflight[companyId] = (inflight[companyId] ?? 0) + 1
    try {
      const result = await op()
      if (kind && result !== false) (done[companyId] ??= { saved: false, removed: false })[kind] = true
      return result
    } finally {
      inflight[companyId] -= 1
      if (!inflight[companyId]) {
        await reload()
        const d = done[companyId]
        delete done[companyId]
        if (d?.saved) showToast(REANALYSIS_TOAST)
        else if (d?.removed) showToast(REANALYSIS_DELETED_TOAST)
      }
    }
  }
  const attempt = async (send: (confirm: Confirm) => ReturnType<typeof createItem>, confirm: Confirm, key: string, field: string, label: string, input: string): Promise<boolean> => {
    try {
      const { data } = await send(confirm)
      watchReanalysis(companyId, data.dispatchRequestId)
      if (key !== 'id:new') rememberItem(companyId, key, data)
      // 항목 ID와 필드 · 범위로도 기억한다(면허 · 인증 · 실적 · 특허는 이것으로 찾아 고치고 지운다)
      rememberItem(companyId, `id:${data.itemId}`, data)
      rememberItem(companyId, `ref:${itemKey(data.field, data.scope ?? {})}`, data)
      return true
    } catch (error) {
      if (!(error instanceof ApiError)) throw error
      if (error.code === 'SOURCE_CONFLICT') {
        const d = error.details as unknown as ConflictDetails
        const original = text(field, d.publicValue)
        return new Promise<boolean>((resolve) => ask({
          item: { id: key, label, original, next: input, value: input, src: 'fsc', sourceLabel: d.sourceLabel, at: d.effectiveDate ? dateKo(d.effectiveDate) : null },
          confirm: () => { ask(null); void attempt(send, { confirmConflict: true, acknowledgedObservationId: d.observationId }, key, field, label, input).then(resolve) },
          cancel: () => { ask(null); resolve(false) },
        }))
      }
      if (error.code === 'VERSION_CONFLICT') {
        rememberItem(companyId, key, null)
        showToast('다른 곳에서 먼저 고친 값이라 새로 불러왔습니다. 다시 입력해 주십시오.')
        return false
      }
      showToast(error.fieldErrors[0]?.reason ?? error.message)
      return false
    }
  }
  const destroy = async (key: string, known: { itemId: string; itemVersion: number }): Promise<boolean> => {
    try {
      const { data } = await deleteItem(companyId, known.itemId, known.itemVersion)
      watchReanalysis(companyId, data.dispatchRequestId)
      rememberItem(companyId, key, null)
      return true
    } catch (error) {
      if (!(error instanceof ApiError)) throw error
      if (error.code === 'VERSION_CONFLICT') rememberItem(companyId, key, null)
      showToast(error.message)
      return false
    }
  }
  return {
    save: async (field, label, input, scope = {}, quiet = false) => {
      const parsed = toServerValue(field, input)
      if ('error' in parsed) { showToast(parsed.error); return false }
      const target = parsed.asField ?? field
      const fullScope = { ...scope, ...parsed.scope }
      const key = itemKey(target, fullScope)
      patch((v) => setLocal(v, target, fullScope, parsed.value))
      const send = (confirm: Confirm) => {
        const known = knownItem(companyId, key)
        return known
          ? updateItem(companyId, known.itemId, { itemVersion: known.itemVersion, value: parsed.value, ...confirm })
          : createItem(companyId, { field: target, ...(Object.keys(fullScope).length ? { scope: fullScope } : {}), value: parsed.value, ...confirm })
      }
      return run(() => attempt(send, {}, key, target, label, input), quiet ? undefined : 'saved')
    },
    remove: async (field, scope = {}, quiet = false) => {
      const target = field === 'npsSubscriberCount' ? 'employeeCount' : field
      const key = itemKey(target, scope)
      const known = knownItem(companyId, key)
      // 조회 응답의 memberItem(194)으로 찾는다. 없으면 회원이 넣은 값이 없는 것(공공 값만)
      if (!known) return showToast('직접 넣은 값이 없어 지울 것이 없습니다. 공공 자료에서 가져온 값은 지울 수 없습니다.')
      patch((v) => removeLocal(v, target, scope))
      await run(() => destroy(key, known), quiet ? undefined : 'removed')
    },
    saveItem: async (field, label, scope, value, itemId) => {
      const key = itemId?.startsWith('ref:') ? itemId : `id:${itemId ?? 'new'}`
      const known = itemId ? knownItem(companyId, key) : null
      if (itemId && !known) { showToast('이 값을 찾지 못했습니다. 화면을 새로 고친 뒤 다시 시도해 주십시오.'); return false }
      const ids = [itemId, known?.itemId].filter((x): x is string => !!x)
      patch((v) => field === 'project' ? saveProjectLocal(v, value, known ? ids : undefined) : known ? updateMemberLocal(v, ids, value) : setLocal(v, field, Object.keys(scope).length ? scope : { itemKey: `local-${Date.now()}` }, value))
      const send = (confirm: Confirm) => known
        ? updateItem(companyId, known.itemId, { itemVersion: known.itemVersion, value, ...confirm })
        : createItem(companyId, { field, ...(Object.keys(scope).length ? { scope } : {}), value, ...confirm })
      return run(() => attempt(send, {}, key, field, label, label), 'saved')
    },
    exclude: async (targetType, targetKey) => {
      patch((v) => excludeLocal(v, targetType, targetKey))
      return run(async () => {
        try {
          const { data } = await excludeCollected(companyId, { targetType, targetKey })
          watchReanalysis(companyId, data.dispatchRequestId)
          return true
        } catch (error) {
          if (!(error instanceof ApiError)) throw error
          showToast(error.message)
          return false
        }
      }, 'removed')
    },
    removeItem: async (itemId) => {
      const key = itemId.startsWith('ref:') ? itemId : `id:${itemId}`
      const known = knownItem(companyId, key)
      if (!known) { showToast('이 값을 찾지 못했습니다. 화면을 새로 고친 뒤 다시 시도해 주십시오.'); return false }
      patch((v) => removeMemberLocal(v, [itemId, known.itemId]))
      return run(() => destroy(key, known), 'removed')
    },
  }
}

/**
 * 재무 탭 저장(서버 계정): 전과 비교해 바뀐 칸만 보낸다. 금액은 회계연도마다 따로(범위 fiscalYear, 연결 · 별도는 묻지 않아 UNKNOWN),
 * 신용평가는 평가한 곳(범위 agency)마다 따로. 비운 칸은 지운다. 저장 안내는 재무 탭이 한 번 띄운다
 */
async function saveFinanceToServer(server: ServerFields, before: FinanceState, after: FinanceState) {
  // 다 보낸 뒤 할 일(먼저 채울 정보의 재무)을 다시 정하도록 기다릴 수 있게 모은다
  const sent: Promise<unknown>[] = []
  for (const year of new Set([...Object.keys(before.years), ...Object.keys(after.years)])) {
    for (const f of FIN_FIELDS) {
      const was = before.years[year]?.[f.key] ?? '', now = after.years[year]?.[f.key] ?? ''
      if (was === now) continue
      const scope = { fiscalYear: Number(year), consolidation: 'UNKNOWN' }
      // 11-09: 칸마다 기다리지 않고 한꺼번에 보낸다(화면 값은 먼저 바뀌어 있다)
      if (now) sent.push(Promise.resolve(server.save(FINANCE_FIELD[f.key], `${year}년 ${f.label}`, now, scope, true)))
      else sent.push(Promise.resolve(server.remove(FINANCE_FIELD[f.key], scope, true)))
    }
  }
  const was = before.credit, now = after.credit
  if (was.agency !== now.agency || was.grade !== now.grade) {
    if (was.agency && was.grade && (was.agency !== now.agency || !now.grade)) sent.push(Promise.resolve(server.remove('creditRating', { agency: was.agency }, true)))
    if (now.agency && now.grade) sent.push(Promise.resolve(server.save('creditRating', '신용평가등급', now.grade, { agency: now.agency }, true)))
  }
  await Promise.allSettled(sent)
}

/**
 * 탭 위의 수정 막대: 평소엔 '정보 수정' 하나. 누르면 탭 안의 값이 모두 입력칸이 되고, 저장 · 취소 줄을 탭 맨 아래에도 하나 더 둔다
 * (화면 위에 붙이면 오른쪽 위 개발 검토 단추(z-40)에 가려져서 붙이지 않는다)
 */
function EditBar({ editing, changed, onStart, onCancel, onSave }: { editing: boolean; changed: number; onStart: () => void; onCancel: () => void; onSave: () => void }) {
  return (
    <div className={`mt-6 flex flex-wrap items-center justify-between gap-3 ${editing ? 'rounded-lg border border-line bg-white px-4 py-2.5' : ''}`}>
      <p className="text-[14px] text-muted">{/* 11-03: '공공 데이터 값은 그대로 두고 …' 뒷문장은 뺐다(입력칸에서 공공 값을 바로 고치는데 '그대로 둔다'고 해서 어긋나 보임) */}{editing ? (changed ? `${changed}개 값을 고쳤습니다.` : '고칠 값을 바꾼 뒤 저장합니다.') : '공공 데이터에서 모은 값입니다. 실제와 다르면 직접 입력을 함께 남길 수 있습니다.'}</p>
      {editing ? (
        <span className="flex gap-2">
          <Button type="button" onClick={onCancel} variant="line" size="md">취소</Button>
          <Button variant="fill" onClick={onSave}>저장</Button>
        </span>
      ) : (
        <Button type="button" onClick={onStart} variant="line" size="md"><Pencil className="size-4" />정보 수정</Button>
      )}
    </div>
  )
}

/**
 * 고칠 수 있는 값: 평소엔 값과 출처. 탭의 '정보 수정'을 누르면 입력칸으로 바뀐다(Enter 저장 · Esc 취소).
 * 공공 데이터 값은 덮어쓰지 않는다(API 6.11). 고친 값은 원래 값 아래에 '직접 입력'으로 따로 적고, 값이 다르면 충돌로 표시한다.
 * 판정은 확인된 공공 자료를 먼저 쓰고 충돌은 자동으로 확정하지 않는다. 지우면 직접 입력만 사라진다
 */
// empty(빈 이유 글)는 데이터에 남겨 두지만 화면에는 쓰지 않는다(11-02: 빈 칸은 '입력하기'만)
// display: 읽을 때만 쓰는 모양(예: 본사 '서울특별시 · 서초구…', 설립일 '… · 업력 11년'). 입력 · 저장은 value로 한다
// readonly(11-04): 판정에 늘 공공 값을 쓰는 칸(조달업체 등록 · 제재)은 고쳐도 판정이 안 바뀌어 수정 · 삭제를 두지 않는다
// field · userValue · srcLabel: 프로필 응답에서 만든 칸(서버 계정이면 직접 입력을 서버에 저장하고, 회원 값은 userValue로 받는다)
// needed(11-09 사용자 결정): 지금 판정에 필요한 칸('먼저 채울 정보'에 오른 칸)만 '입력하기'를 남색으로, 나머지는 흰 단추
function EditableValue({ id, label, value, display, src, sub, at, empty, placeholder, unit, align = 'left', readonly = false, field, userValue, srcLabel, needed = false }: { id: string; label: string; value: string; display?: string; src: SourceKey; sub?: string; at?: string; empty?: string; placeholder?: string; unit?: string; align?: 'left' | 'right'; readonly?: boolean; field?: string; userValue?: string; srcLabel?: string; needed?: boolean }) {
  const { edits, editInfo } = useStore()
  const { editing, drafts, setDraft, save, cancel } = useContext(EditContext)
  const server = useContext(ServerFieldContext)
  const onServer = !!server && !!field
  const edited = onServer ? userValue : edits[id]
  // 빈 칸의 '입력하기'(11-02): 탭 전체가 아니라 이 칸 하나만 입력칸으로 연다. Enter · 저장으로 넣고 Esc · 취소로 닫는다
  const [single, setSingle] = useState(false)
  const [one, setOne] = useState('')
  // unit이 있으면 숫자만 받고 저장할 땐 단위를 붙인다(예: 12 → '12명')
  const digits = (v: string) => v.replace(/\D/g, '')
  const { locked } = useAccess()
  // 11-04: 값이 있는 칸도 줄마다 '수정'으로 그 칸만 연다(탭 전체 '정보 수정' 대신). 공공 값과 같게 저장하면 직접 입력을 지운다
  const saveOne = () => {
    const v = one.trim()
    if (onServer) {
      if (!v) return
      const next = unit ? `${Number(v)}${unit}` : v
      // 11-09: 입력칸을 바로 닫고 값을 먼저 보인다(서버는 뒤에서, 실패하면 되돌리고 알림)
      setSingle(false); setOne('')
      // 공공 값과 같게 고치면 직접 입력을 지운다(서버 계정도 같은 규칙)
      if (next === value && edited) { void server!.remove(field!); return }
      void server!.save(field!, label, next)
      return
    }
    if (v) { const next = unit ? `${Number(v)}${unit}` : v; editInfo(id, next === value ? null : next); if (!locked) showToast(REANALYSIS_TOAST) } setSingle(false); setOne('')
  }
  const openOne = () => { const now = edited ?? value; setOne(unit ? digits(now) : now); setSingle(true) }
  const removeOne = () => { if (onServer) { void server!.remove(field!); return } editInfo(id, null); if (!locked) showToast(REANALYSIS_DELETED_TOAST) }
  // 수정 · 삭제(줄에 마우스를 올리면). 삭제는 회사가 넣은 값에만: 공공 자료 값은 지울 수 없다(API 6.11, 공공 값은 덮어쓰지 않음)
  const rowActions = readonly ? null : (
    <span className="company-item-actions is-row">
      <button type="button" onClick={openOne}>수정</button>
      {edited && <button type="button" onClick={removeOne} aria-label={`${label} 직접 입력 삭제`}>삭제</button>}
    </span>
  )
  const closeOne = () => { setSingle(false); setOne('') }

  if (editing) {
    // 공공 자료에서 온 값은 지울 수 없다(API 6.11: 공공 값은 덮어쓰지 않고 직접 입력을 따로 남긴다). 비우고 저장하면 그대로라 헷갈려서(11-02) 바로 알린다.
    // 회사가 넣은 값만 있던 칸은 비우고 저장하면 지워지고 다시 '입력하기'가 된다
    const clearedPublic = !!value && drafts[id] !== undefined && !drafts[id].value.trim()
    return (
      <span className={`mt-1 flex flex-col ${align === 'right' ? 'items-end' : ''}`}>
        {clearedPublic && <span role="status" className="order-last mt-1 text-[13px] font-semibold text-muted">공공 자료 값은 지울 수 없습니다. 실제와 다르면 바른 값을 넣어 주세요.</span>}
        <input
          value={drafts[id]?.value ?? edited ?? value}
          onChange={(e) => setDraft(id, { value: unit ? (digits(e.target.value) ? `${Number(digits(e.target.value))}${unit}` : '') : e.target.value, original: value, label, src })}
          inputMode={unit ? 'numeric' : undefined}
          // Enter는 막고 저장만: 막지 않으면 같은 Enter가 막 열린 확인창의 첫 버튼(닫기)까지 눌러 창이 바로 닫힌다
          onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); save() } if (e.key === 'Escape') cancel() }}
          aria-label={`${label} 고치기`}
          placeholder={placeholder}
          className={`h-9 w-full min-w-0 rounded-md border bg-white px-3 text-[15px] outline-none focus:border-ink sm:max-w-[320px] ${drafts[id] ? 'border-indigo' : 'border-line-strong'} ${align === 'right' ? 'text-right' : ''}`}
        />
      </span>
    )
  }

  // 값 없음(API missing.reason): 공공 값이 없으면 이유를 옅게. 회사만 넣는 항목은 넣은 값이 곧 값이라 '공공 자료와 다름'을 붙이지 않는다
  // 회사가 넣어야 하는 빈 값은 회색 칸에 '입력하기'(11-02: 채울 곳이 글자 사이에서 바로 보이게). 누르면 그 칸만 입력칸이 된다
  // 빈 칸은 모두 같은 모양(11-02: 지사만 글자 단추라 헷갈림): 회색 줄 + '입력하기' 단추. '입력 전' 글자는 단추가 이미 말하므로 두지 않는다.
  // 공공 자료가 값을 비워 준 칸(예: 나라장터에 등록한 지사 없음, API 6.11 · 119번 회원 지점)은 그 이유를 단추 아래 작게
  if (single) return (
    <span className="company-one">
      <input autoFocus value={one} onChange={(e) => setOne(unit ? digits(e.target.value) : e.target.value)} onKeyDown={(e) => { if (e.key === 'Enter') saveOne(); if (e.key === 'Escape') closeOne() }} aria-label={`${label} 입력`} placeholder={placeholder} inputMode={unit ? 'numeric' : undefined} className={unit ? 'is-number' : undefined} />
      {unit && <span className="company-one-unit">{unit}</span>}
      <Button type="button" onClick={saveOne} disabled={!one.trim()} variant="fill" size="sm">저장</Button>
      <Button variant="line" size="sm" type="button" onClick={closeOne}>취소</Button>
    </span>
  )
  // 보기만 하는 칸이 비어 있으면 빈 이유만(서버 계정: 서버가 직접 입력을 받지 않는 칸)
  if (!value && !edited && readonly) return <span className="text-[15px] text-faint">{empty ?? '값 없음'}</span>
  if (!value && !edited) return (
    <>
      {/* 공공 자료가 값을 비워 준 이유(예: 나라장터에 등록한 지사 없음)는 11-02에 뺐다(사용자 요청). 빈 칸은 모두 '입력하기'만 */}
      <span className="company-empty"><Button variant={needed ? 'fill' : 'line'} size="sm" onClick={() => setSingle(true)}>입력하기</Button></span>
    </>
  )
  if (!value) return (
    <>
      <span className="company-multi-item"><span className="text-[16px] font-semibold">{edited}</span>{rowActions}</span>
      <SourceLine src="input" sub={sub} />
    </>
  )

  return (
    <>
      {/* 11-04: 직접 입력이 있으면 그 값을 위에 크게(판정도 회사가 넣은 값을 대표값으로 쓴다, API 119번 MANUAL_REVIEW).
          원래 공공 자료 값은 아래 작은 글씨로 늘 보여 무엇과 다른지 알 수 있게. 회색 상자는 뺐다 */}
      <span className="company-multi-item"><span className="text-[16px] font-semibold">{edited ?? display ?? value}</span>{rowActions}</span>
      {edited ? (
        // 11-09: 아래 줄은 '공공 자료 값 (주)카카오'만 늘 보인다(내용이 많다는 사용자 의견). 무엇과 다른지는 판정에 바로 걸려서 숨기지 않고,
        // '회사 직접 입력' · 출처 이름은 자세히 보기를 켜면(company-source)
        <span className={`company-user-value ${align === 'right' ? 'justify-end' : ''}`}>
          <span>공공 자료 값 {display ?? value}</span>
          <span className="company-source">· {srcLabel ?? SOURCE[src]} · 위 값은 회사 직접 입력</span>
        </span>
      ) : <SourceLine src={src} sub={sub} at={at} label={srcLabel} />}
    </>
  )
}

/**
 * SW 기술자(11-05): 총원 하나 대신 등급별 인원(API 6.11 WORKFORCE swEngineerCount, scope grade SPECIAL · ADVANCED · INTERMEDIATE · BEGINNER).
 * 공고가 '고급 기술자 2명 이상'처럼 등급으로 보기 때문. 칸 하나를 열면 네 등급을 한꺼번에 넣고 저장. 예전에 총원만 넣은 값은 '등급 모름'(UNKNOWN)으로 보인다
 */
const SW_GRADES = [{ code: 'SPECIAL', name: '특급' }, { code: 'ADVANCED', name: '고급' }, { code: 'INTERMEDIATE', name: '중급' }, { code: 'BEGINNER', name: '초급' }] as const
// serverCounts: 서버 계정이면 프로필의 등급별 인원(swEngineerCount, 범위 grade). 저장은 바뀐 등급만 하나씩 서버에 보낸다(0이면 지운다)
function SwEngineerItem({ serverCounts }: { serverCounts?: Record<string, number> }) {
  const { edits, editInfo } = useStore()
  const { locked } = useAccess()
  const server = useContext(ServerFieldContext)
  const id = 'staff:SW 기술자'
  const raw = edits[id]
  const counts: Record<string, number> = serverCounts ?? (() => { try { return raw ? JSON.parse(raw) : {} } catch { const n = Number(raw?.replace(/\D/g, '')); return n ? { UNKNOWN: n } : {} } })()
  const total = Object.values(counts).reduce((a, b) => a + b, 0)
  const [open, setOpen] = useState(false)
  const [draft, setDraft] = useState<Record<string, string>>({})
  const start = () => { setDraft(Object.fromEntries(SW_GRADES.map((g) => [g.code, counts[g.code] ? String(counts[g.code]) : '']))); setOpen(true) }
  // 11-09: 바로 닫고 값을 먼저 보인다. 등급마다 따로 보내되 한꺼번에(하나씩 기다리면 중간에 예전 값이 잠깐 보여서)
  const saveToServer = (wanted: Record<string, number>) => {
    setOpen(false)
    for (const grade of new Set([...Object.keys(counts), ...Object.keys(wanted)])) {
      const before = counts[grade] ?? 0, after = wanted[grade] ?? 0
      if (after === before) continue
      if (after > 0) void server!.save('swEngineerCount', 'SW 기술자', String(after), { grade })
      else void server!.remove('swEngineerCount', { grade })
    }
  }
  const save = () => {
    const next = Object.fromEntries(Object.entries(draft).filter(([, v]) => Number(v) > 0).map(([k, v]) => [k, Number(v)]))
    if (serverCounts && server) { void saveToServer(next); return }
    editInfo(id, Object.keys(next).length ? JSON.stringify(next) : null)
    if (!locked) showToast(REANALYSIS_TOAST)
    setOpen(false)
  }
  const removeAll = () => {
    if (serverCounts && server) { void saveToServer({}); return }
    editInfo(id, null); if (!locked) showToast(REANALYSIS_DELETED_TOAST)
  }
  const shown = [...SW_GRADES.filter((g) => counts[g.code]).map((g) => `${g.name} ${counts[g.code]}명`), counts.UNKNOWN ? `등급 모름 ${counts.UNKNOWN}명` : ''].filter(Boolean).join(' · ')
  return (
    <div className={`border-b border-line py-3.5 ${!total && !open ? 'is-unfilled' : ''}`}>
      <dt className="text-[13px] text-faint">SW 기술자</dt>
      <dd className="mt-0.5">
        {open ? (
          <span className="company-one company-sw-grades" onKeyDown={(e) => { if (e.key === 'Enter') save(); if (e.key === 'Escape') setOpen(false) }}>
            {SW_GRADES.map((g, i) => (
              <label key={g.code}><span>{g.name}</span><input autoFocus={i === 0} value={draft[g.code] ?? ''} onChange={(e) => setDraft({ ...draft, [g.code]: e.target.value.replace(/\D/g, '').slice(0, 4) })} inputMode="numeric" placeholder="0" className="is-number" aria-label={`${g.name} 기술자 인원`} /><span className="company-one-unit">명</span></label>
            ))}
            <Button type="button" onClick={save} variant="fill" size="sm">저장</Button>
            <Button variant="line" size="sm" type="button" onClick={() => setOpen(false)}>취소</Button>
          </span>
        ) : total ? (
          <>
            <span className="company-multi-item">
              <span className="text-[16px] font-semibold">{total}명 <span className="font-normal text-muted">({shown})</span></span>
              <span className="company-item-actions is-row"><button type="button" onClick={start}>수정</button><button type="button" onClick={removeAll} aria-label="SW 기술자 직접 입력 삭제">삭제</button></span>
            </span>
            <SourceLine src="input" />
          </>
        ) : <span className="company-empty"><Button variant="line" size="sm" onClick={start}>입력하기</Button></span>}
      </dd>
    </div>
  )
}

/**
 * 자격 보유 인력(11-06): 자격 이름 + 인원 줄을 여러 개(API 6.11 WORKFORCE qualifiedStaffCount, 범위 qualification = 자격 이름, 값 0 이상 정수).
 * 자격은 목록에서 고른다(사용자 결정: 공고 조건과 이름이 정확히 맞게). 목록에 없으면 '직접 입력'. 한 사람이 여러 자격을 가질 수 있어 합계는 보이지 않는다
 */
const QUALIFICATIONS = ['정보관리기술사', '컴퓨터시스템응용기술사', '정보통신기술사', '정보시스템감리사', '정보처리기사', '정보처리산업기사', '정보보안기사', '빅데이터분석기사', '정보통신기사', '전자계산기조직응용기사', 'PMP', 'CISA', 'CISSP']
const OTHER_QUAL = '__other'
type QualRow = { pick: string; name: string; count: string }
function QualifiedStaffItem({ serverCounts }: { serverCounts?: Record<string, number> }) {
  const { edits, editInfo } = useStore()
  const { locked } = useAccess()
  const server = useContext(ServerFieldContext)
  const id = 'staff:자격 보유 인력'
  const raw = edits[id]
  const counts: Record<string, number> = serverCounts ?? (() => { try { const v = raw ? JSON.parse(raw) : {}; return v && typeof v === 'object' ? v : {} } catch { return {} } })()
  const names = Object.keys(counts).filter((k) => counts[k] > 0)
  const [rows, setRows] = useState<QualRow[] | null>(null)
  const [error, setError] = useState('')
  const toRow = (name: string): QualRow => QUALIFICATIONS.includes(name) ? { pick: name, name, count: String(counts[name]) } : { pick: OTHER_QUAL, name, count: String(counts[name]) }
  const start = () => { setError(''); setRows(names.length ? names.map(toRow) : [{ pick: '', name: '', count: '' }]) }
  const set = (i: number, patch: Partial<QualRow>) => setRows((r) => r!.map((row, j) => (j === i ? { ...row, ...patch } : row)))
  // 11-09: 바로 닫고 값을 먼저 보인다(자격마다 따로, 한꺼번에 보낸다)
  const saveToServer = (wanted: Record<string, number>) => {
    setRows(null)
    for (const q of new Set([...Object.keys(counts), ...Object.keys(wanted)])) {
      const before = counts[q] ?? 0, after = wanted[q] ?? 0
      if (after === before) continue
      if (after > 0) void server!.save('qualifiedStaffCount', '자격 보유 인력', String(after), { qualification: q })
      else void server!.remove('qualifiedStaffCount', { qualification: q })
    }
  }
  const save = () => {
    const next: Record<string, number> = {}
    for (const r of rows ?? []) {
      const name = (r.pick === OTHER_QUAL ? r.name : r.pick).trim(), n = Number(r.count)
      if (!name && !n) continue
      if (!name) { setError('자격을 골라 주십시오.'); return }
      if (!(n > 0)) { setError(`${name} 인원을 입력해 주십시오.`); return }
      if (next[name]) { setError(`${name}이(가) 두 번 들어 있습니다.`); return }
      next[name] = n
    }
    if (serverCounts && server) { void saveToServer(next); return }
    editInfo(id, Object.keys(next).length ? JSON.stringify(next) : null)
    if (!locked) showToast(REANALYSIS_TOAST)
    setRows(null)
  }
  const removeAll = () => {
    if (serverCounts && server) { void saveToServer({}); return }
    editInfo(id, null); if (!locked) showToast(REANALYSIS_DELETED_TOAST)
  }
  const shown = names.map((n) => `${n} ${counts[n]}명`).join(' · ')
  // 이미 고른 자격은 다른 줄의 목록에서 뺀다(같은 자격을 두 줄에 넣지 않게)
  const taken = (i: number) => new Set((rows ?? []).filter((_, j) => j !== i).map((r) => r.pick).filter((p) => p && p !== OTHER_QUAL))
  return (
    <div className={`border-b border-line py-3.5 ${!names.length && !rows ? 'is-unfilled' : ''}`}>
      <dt className="text-[13px] text-faint">자격 보유 인력</dt>
      <dd className="mt-0.5">
        {rows ? (
          <div className="company-qual-form" onKeyDown={(e) => { if ((e.target as HTMLElement).tagName !== 'INPUT') return; if (e.key === 'Enter') save(); if (e.key === 'Escape') setRows(null) }}>
            {rows.map((r, i) => (
              <span key={i} className="company-one">
                {/* 11-06: 브라우저 기본 select 대신 공용 고르기 메뉴(Dropdown inline). 기본 모양이 다른 입력칸과 달라 보여서(사용자 요청) */}
                <Dropdown variant="inline" autoFocus={i === rows.length - 1 && !r.pick} value={r.pick} placeholder="자격 고르기" label={`${i + 1}번째 자격`}
                  onChange={(v) => set(i, { pick: v, name: v === OTHER_QUAL ? '' : v })}
                  options={[...QUALIFICATIONS.filter((q) => !taken(i).has(q)).map((q) => ({ value: q, label: q })), { value: OTHER_QUAL, label: '목록에 없음(직접 입력)' }]} />
                {r.pick === OTHER_QUAL && <input autoFocus value={r.name} onChange={(e) => set(i, { name: e.target.value.slice(0, 40) })} placeholder="자격 이름" className="is-short" aria-label="자격 이름" />}
                <input value={r.count} onChange={(e) => set(i, { count: e.target.value.replace(/\D/g, '').slice(0, 4) })} inputMode="numeric" placeholder="0" className="is-number" aria-label={`${r.name || '자격'} 인원`} />
                <span className="company-one-unit">명</span>
                {rows.length > 1 && <Button variant="line" size="sm" type="button" onClick={() => setRows(rows.filter((_, j) => j !== i))} aria-label={`${r.name || '이 줄'} 빼기`}>빼기</Button>}
              </span>
            ))}
            <span className="company-one">
              <Button variant="line" size="sm" type="button" onClick={() => setRows([...rows, { pick: '', name: '', count: '' }])}>+ 자격 추가</Button>
              <Button type="button" onClick={save} variant="fill" size="sm">저장</Button>
              <Button variant="line" size="sm" type="button" onClick={() => setRows(null)}>취소</Button>
            </span>
            {error && <p role="alert" className="text-[13px] text-hot">{error}</p>}
          </div>
        ) : names.length ? (
          <>
            <span className="company-multi-item">
              <span className="text-[16px] font-semibold">{shown}</span>
              <span className="company-item-actions is-row"><button type="button" onClick={start}>수정</button><button type="button" onClick={removeAll} aria-label="자격 보유 인력 직접 입력 삭제">삭제</button></span>
            </span>
            <SourceLine src="input" />
          </>
        ) : <span className="company-empty"><Button variant="line" size="sm" onClick={start}>입력하기</Button></span>}
      </dd>
    </div>
  )
}

/** 아직 값이 없는 칸인지(공공 자료에도 없고 직접 입력도 없음). 출처와 상관없이 같은 모양으로 줄 전체에 옅은 바탕을 깐다(11-02) */
function useUnfilled(id: string, value: string) {
  const { edits } = useStore()
  return !value && !edits[id]
}

// wide: 두 칸 배치에서 줄 전체를 쓴다(값이 긴 칸, 11-03)
// extra: 칸 아래에 붙는 줄(직원 수의 국민연금 사업장, 11-06 A안)
function Item({ id, label, value, display, src, sub, at, caption, empty, placeholder, unit, wide = false, readonly = false, field, userValue, srcLabel, extra }: { id: string; label: string; value: string; display?: string; src: SourceKey; sub?: string; at?: string; caption?: string; empty?: string; placeholder?: string; unit?: string; wide?: boolean; readonly?: boolean; field?: string; userValue?: string; srcLabel?: string; extra?: ReactNode }) {
  // 서버 계정 칸은 회원 값(userValue)이 있으면 채운 칸
  const unfilled = useUnfilled(id, value) && !userValue
  return (
    <div className={`border-b border-line py-3.5 ${unfilled ? 'is-unfilled' : ''} ${wide ? 'company-span-2' : ''} ${extra ? 'company-inline-sources' : ''}`}>
      <dt className="text-[13px] text-faint">{label}</dt>
      <dd className="mt-0.5">
        <EditableValue id={id} label={label} value={value} display={display} src={src} sub={sub} at={at} empty={empty} placeholder={placeholder} unit={unit} readonly={readonly} field={field} userValue={userValue} srcLabel={srcLabel} />
        {caption && <span className="company-field-basis">{caption}</span>}
        {extra}
      </dd>
    </div>
  )
}

// 탭을 옮겨도 입력한 값이 남도록 재무 입력값은 페이지가 들고 있고, 바꿀 때마다 'finance:form'에 저장한다(새로고침해도 남음)
// confirmed: 증빙에서 읽은 값을 회사가 직접 확인했는지(ERD 079 company_document_value_reviews — 검토자는 회사 회원)
// 11-04(API 6.11 FINANCIAL에 맞춤): 값은 회계연도마다 따로(scope fiscalYear), 연도마다 연결 · 별도(consolidation, 고르지 않으면 UNKNOWN),
// 금액은 원 단위(amount · KRW, 쉼표 포함 문자열로 둠). 신용평가등급은 연도와 따로 평가 기관(agency) + 등급(grade)
type FinBasis = 'OFS' | 'CFS'
type FinanceState = { saved: boolean; proof: string | null; confirmed?: boolean; year: string; years: Record<string, Record<string, string>>; basis: Record<string, FinBasis | undefined>; credit: { agency?: string; grade?: string } }
// 11-05: 연도를 고정하지 않는다. 기본은 화면 기준 날짜(TODAY)에서 끝난 해부터 세 해(공고가 흔히 보는 '최근 3년'),
// '이전 연도 추가'로 한 해씩 늘릴 수 있고, 값을 넣은 해는 기본 범위 밖이어도 계속 보인다. 맨 앞이 가장 최근
// 11-05: 설립 연도로 막지 않는다(법인 전환 · 합병 전 재무제표도 있어서, 실적과 같게). 1900년까지
const FIN_FOUNDED = 1900
const FIN_LATEST = TODAY.getFullYear() - 1
const FIN_YEARS = [0, 1, 2].map((i) => String(FIN_LATEST - i)).filter((y) => Number(y) >= FIN_FOUNDED)
const finYearsOf = (f: FinanceState, extra: string[] = []) => [...new Set([...FIN_YEARS, ...Object.keys(f.years).filter((y) => finFilled(f, y)), ...extra])].sort((a, b) => Number(b) - Number(a))
// API 6.9 FINANCE 순서(11-02): 매출 · 영업이익 · 순이익 · 자산 · 부채 · 자본 · 자본금
const FIN_FIELDS: { key: string; label: string; hint?: string; group: string }[] = [
  { key: 'revenue', label: '매출액', group: '손익' },
  { key: 'op', label: '영업이익', hint: '손실이면 앞에 - 를 붙입니다', group: '손익' },
  { key: 'net', label: '당기순이익', hint: '손실이면 앞에 - 를 붙입니다', group: '손익' },
  { key: 'assets', label: '자산총계', group: '재무상태' },
  { key: 'debt', label: '부채총계', group: '재무상태' },
  { key: 'equity', label: '자본총계', hint: '자본잠식이면 앞에 - 를 붙입니다', group: '재무상태' },
  { key: 'capital', label: '자본금', group: '재무상태' },
]
const FIN_GROUPS = [
  { title: '손익', desc: '매출액 조건과 맞춰 봅니다' },
  { title: '재무상태', desc: '부채비율 · 자본금 조건과 맞춰 봅니다' },
]
const EMPTY_FINANCE: FinanceState = { saved: false, proof: null, year: FIN_YEARS[0], years: {}, basis: {}, credit: {} }
/** 예전 저장 모양(한 해 · 천 원 · 신용등급이 같은 목록)을 새 모양으로 옮긴다 */
function readFinance(raw: string | undefined): FinanceState {
  try {
    const old = JSON.parse(raw ?? 'null')
    if (!old) return EMPTY_FINANCE
    if (old.years) return { ...EMPTY_FINANCE, ...old }
    const { credit, ...nums } = (old.values ?? {}) as Record<string, string>
    const toWon = (v: string) => { const n = Number(v.replace(/,/g, '')); return Number.isFinite(n) ? (n * 1000).toLocaleString() : v }
    return { ...EMPTY_FINANCE, saved: !!old.saved, proof: old.proof ?? null, confirmed: old.confirmed, year: old.year ?? FIN_YEARS[0], years: { [old.year ?? FIN_YEARS[0]]: Object.fromEntries(Object.entries(nums).map(([k, v]) => [k, toWon(v)])) }, credit: credit ? { grade: credit } : {} }
  } catch { return EMPTY_FINANCE }
}
const finFilled = (f: FinanceState, year: string) => FIN_FIELDS.filter((x) => f.years[year]?.[x.key]).length
const finFilledAll = (f: FinanceState) => Object.keys(f.years).reduce((n, y) => n + finFilled(f, y), 0) + (f.credit.grade ? 1 : 0)
/** 원 단위 금액을 반올림 없이 읽어 준다(음수는 앞에 -) */
const wonRead = (v: string) => { const n = Number(v.replace(/,/g, '')); return Number.isFinite(n) && v.replace(/[-,]/g, '') ? `${n < 0 ? '-' : ''}${wonExact(Math.abs(n))}` : '' }

/**
 * 재무 정보: 공공 자료에서 가져오지 않는다(DART 미사용). 모든 회사가 직접 입력한다.
 * 11-05: '재무제표 파일로 채우기'(올려서 값 읽기)는 MVP 이후로 빠져 없앴다(BE 결정).
 * 재무 조건이 있는 공고는 이 값이 들어오기 전까지 '회사 정보 필요'로 남는다(BE3 COMPANY_INFO_REQUIRED)
 * 기준연도·단위·증빙을 함께 받고, 검증 단계(미검증 → 서류 제출 → 추출값 확인)를 보여 준다.
 * 증빙에서 AI가 읽은 값은 운영자가 아니라 회사가 직접 확인한다(ERD 077 추출 → 078 추출값 → 079 회사 회원의 검토)
 */
function Finance({ state, onChange }: { state: FinanceState; onChange: (s: FinanceState) => void; blocking?: number }) {
  const { locked } = useAccess()
  // 11-05: 재무는 칸이 많아(7칸 × 여러 해 + 신용) 다른 탭처럼 한 칸씩 열지 않고 한꺼번에 넣고 저장 한 번(사용자 요청).
  // 고치는 동안은 draft에만 두고, 저장을 눌러야 반영 · 재판정
  const pick = (f: FinanceState) => ({ years: f.years, basis: f.basis, credit: f.credit })
  // 표에 보이는 연도: 기본 세 해 + 값을 넣은 해 + '이전 연도 추가'로 늘린 해
  const [added, setAdded] = useState<string[]>([])
  const [sel, setSel] = useState(FIN_YEARS[0])
  const [draft, setDraft] = useState(() => pick(state))
  const saved = JSON.stringify(pick(state))
  const dirty = JSON.stringify(draft) !== saved
  const shownYears = finYearsOf({ ...state, years: draft.years }, added)
  // 다음에 넣을 해: 가장 최근 해부터 내려가며 아직 표에 없는 첫 해(중간 해를 뺐으면 그 해부터 다시)
  const nextYear = Array.from({ length: FIN_LATEST - FIN_FOUNDED + 1 }, (_, i) => String(FIN_LATEST - i)).find((y) => !shownYears.includes(y))
  useEffect(() => { setDraft(pick(state)) }, [saved]) // eslint-disable-line react-hooks/exhaustive-deps
  const withCell = (d: typeof draft, y: string, key: string, v: string) => { const row = { ...(d.years[y] ?? {}) }; if (v) row[key] = v; else delete row[key]; return { ...d, years: { ...d.years, [y]: row } } }
  const setCell = (y: string, key: string, v: string) => setDraft((d) => withCell(d, y, key, v))
  // 11-05: '재무 정보 저장' 단추를 없앴다(애매해서, 사용자 요청). 칸에서 나가거나(blur) Enter를 누르면 그때까지 넣은 값을 저장 · 재판정한다
  const saveAll = (d = draft, extra: Partial<FinanceState> = {}) => {
    const clean = Object.fromEntries(Object.entries(d.years).map(([y, row]) => [y, Object.fromEntries(Object.entries(row).filter(([, v]) => v && v !== '-'))]))
    const next = { ...state, ...d, years: clean, ...extra }
    onChange({ ...next, saved: finFilledAll(next) > 0 || !!next.credit.agency })
    if (!locked) showToast(REANALYSIS_TOAST)
  }
  const saveIfChanged = () => { if (dirty) saveAll() }
  // 11-11: Enter = 입력 끝(칸에서 나가며 저장). 마우스가 칸 위에 남아 있어도 '눌러서 고치기' 회색 테두리를 띄우지 않고, 마우스가 칸을 벗어나면 다시 띄운다
  const finEnter = {
    onKeyDown: (e: ReactKeyboardEvent<HTMLInputElement>) => { if (e.key === 'Enter') { e.currentTarget.dataset.settled = ''; e.currentTarget.blur() } },
    onMouseLeave: (e: ReactMouseEvent<HTMLInputElement>) =>{ delete e.currentTarget.dataset.settled },
  }
  const format =(v: string, allowNegative = true) => {
    const neg = allowNegative && v.trim().startsWith('-')
    // 11-05: 15자리(999조 원대)까지만. 그보다 크면 말이 안 되고, 숫자 정밀도도 깨져 읽어 주는 값이 틀려져서
    const digits = v.replace(/\D/g, '').slice(0, 15)
    return digits ? `${neg ? '-' : ''}${Number(digits).toLocaleString()}` : neg ? '-' : ''
  }

  return (
    <Card>
      <div className="company-groups">
        {/* 11-05: 연도는 실적처럼 왼쪽 세로 칸. 누르면 오른쪽 칸이 그 해로 바뀐다. 저장은 모든 해를 한 번에. 칸 아래에 '84억 2,000만 원'처럼 읽어 준다.
            '재무제표 종류(별도 · 연결)' 칸은 뺐다(대부분 자회사가 없어 필요 없는 질문이라서). 서버에는 consolidation UNKNOWN으로 보낸다 */}
        {/* 11-05 A안: 맨 위 '회계연도' 한 줄에서 해를 고르면 아래 손익 · 재무상태가 함께 그 해로 바뀐다(연도 칸을 묶음마다 두니 애매해서) */}
        <Group title="회계연도">
          <div className="company-fin-years" role="tablist" aria-label="회계연도">
            {shownYears.map((y) => (
              <button key={y} type="button" role="tab" aria-selected={y === sel} onClick={() => setSel(y)} className="company-fin-year">{y}</button>
            ))}
            {/* 5년을 보는 공고도 있어서 한 해씩 더 넣을 수 있게(제한 없음, 1900년까지). 넣은 뒤 비워 둔 해는 '빼기' */}
            {nextYear && <button type="button" onClick={() => { setAdded([...added, nextYear]); setSel(nextYear) }} className="company-fin-year-add" aria-label={`이전 연도(${nextYear}년) 추가`}>+ 이전</button>}
            {added.includes(sel) && !finFilled({ ...state, years: draft.years }, sel) && <button type="button" onClick={() => { setAdded(added.filter((x) => x !== sel)); setSel(FIN_YEARS[0]) }} className="company-fin-year-remove">{sel}년 빼기</button>}
          </div>
        </Group>
        {FIN_GROUPS.map((g) => (
          <Group key={g.title} title={g.title}>
            <div className="company-fin-fields">
              {FIN_FIELDS.filter((f) => f.group === g.title).map((f) => {
                const v = draft.years[sel]?.[f.key] ?? ''
                return (
                  <label key={f.key}>
                    <span>{f.label}{f.key === 'equity' && <small> · 자본잠식은 -</small>}</span>
                    <AmountInput value={v} format={(raw) => format(raw, !!f.hint)} onValue={(next) => setCell(sel, f.key, next)} {...finEnter} onBlur={saveIfChanged} placeholder="—" aria-label={`${sel}년 ${f.label} (원)`} />
                    <small>{wonRead(v)}</small>
                  </label>
                )
              })}
            </div>
          </Group>
        ))}
        {/* 신용평가등급은 연도와 따로(API scope agency): 평가한 곳 + 등급. 칸 이름 모양은 재무제표 칸과 같게(11-05) */}
        <Group title="신용">
          <div className="company-fin-fields is-text">
            <label><span>평가한 곳</span><input value={draft.credit.agency ?? ''} onChange={(e) => setDraft((d) => ({ ...d, credit: { ...d.credit, agency: e.target.value || undefined } }))} {...finEnter} onBlur={saveIfChanged} placeholder="예: 한국기업데이터" /></label>
            <label><span>신용평가등급</span><input value={draft.credit.grade ?? ''} onChange={(e) => setDraft((d) => ({ ...d, credit: { ...d.credit, grade: e.target.value.toUpperCase() || undefined } }))} {...finEnter} onBlur={saveIfChanged} placeholder="예: BB+" /></label>
          </div>
        </Group>
      </div>
    </Card>
  )
}


/**
 * 쉼표가 붙는 금액 칸(11-11 버그 수정): 칸마다 값을 '1,234,567'로 다시 쓰면 브라우저가 커서를 맨 뒤로 보내서,
 * 중간에 넣거나 지우면 커서가 튀었다. 커서 앞 숫자 개수를 세어 다시 쓴 값의 같은 자리에 커서를 돌려놓는다.
 * 쉼표 바로 옆에서 Backspace · Delete를 누르면 쉼표 대신 그 너머 숫자를 지운다(쉼표만 지우면 다시 붙어 아무 일도 안 일어나서)
 */
function AmountInput({ value, format, onValue, onKeyDown, ...rest }: Omit<InputHTMLAttributes<HTMLInputElement>, 'value' | 'onChange'> & { value: string; format: (raw: string) => string; onValue: (next: string) => void }) {
  const ref = useRef<HTMLInputElement>(null)
  const caret = useRef<number | null>(null)
  useLayoutEffect(() => {
    const el = ref.current
    if (el && caret.current !== null && document.activeElement === el) el.setSelectionRange(caret.current, caret.current)
    caret.current = null
  })
  return (
    <input ref={ref} {...rest} value={value} inputMode="numeric"
      onKeyDown={(e) => {
        const el = e.currentTarget, at = el.selectionStart ?? 0
        if (at === el.selectionEnd) {
          if (e.key === 'Backspace' && el.value[at - 1] === ',') el.setSelectionRange(at - 1, at - 1)
          if (e.key === 'Delete' && el.value[at] === ',') el.setSelectionRange(at + 1, at + 1)
        }
        onKeyDown?.(e)
      }}
      onChange={(e) => {
        const raw = e.target.value
        const next = format(raw)
        // 커서 앞에 있던 숫자(와 맨 앞 '-') 개수만큼 다시 쓴 값에서 지나간 자리
        const keep = raw.slice(0, e.target.selectionStart ?? raw.length).replace(/[^\d-]/g, '').length
        let pos = 0
        for (let seen = 0; pos < next.length && seen < keep; pos++) if (/[\d-]/.test(next[pos])) seen++
        caret.current = pos
        onValue(next)
      }} />
  )
}

/** 정해진 칸이 있는 답이 어느 탭에 반영되는지 */
const STORED: Record<string, { tab: Tab; label: string }> = {
  registration: { tab: 'procurement', label: '등록·인증' },
  software: { tab: 'procurement', label: '등록·인증' },
  isms: { tab: 'procurement', label: '등록·인증' },
  small: { tab: 'basic', label: '기본 정보' },
}

/** 답한 정보에서 질문을 질문문 대신 짧은 항목 이름으로(답이 정보로 읽히게) */
const ANSWERED_NAME: Record<string, string> = { isms: 'ISMS 인증', small: '기업 구분', registration: '경쟁입찰참가자격 등록', software: '소프트웨어사업자 신고' }

/**
 * 답한 정보 한 줄(11-02): 평소엔 저장된 답을 값으로 보여 주고 '바꾸기'만 둔다. 누르면 그 줄에만 선택지가 열리고, 고르면 저장하고 닫는다
 */
// 11-04: '바꾸기' → '수정', 그 옆 '삭제'(onClear가 있을 때). 삭제하면 답이 지워져 다시 '먼저 채울 정보'로 돌아간다
function AnsweredRow({ title, sub, value, options, onClear }: { title: string; sub?: ReactNode; value: string; options: { label: string; on: boolean; pick: () => void }[]; onClear?: () => void }) {
  const [open, setOpen] = useState(false)
  return (
    <li className="ask-item">
      <div className="ask-q"><p className="ask-q-title">{title}</p>{sub && <p className="ask-q-sub">{sub}</p>}</div>
      {open ? (
        <div className="ask-actions">
          {options.map((o) => <button key={o.label} type="button" aria-pressed={o.on} onClick={() => { o.pick(); setOpen(false) }} className={o.on ? 'ask-btn is-primary' : 'ask-btn'}>{o.label}</button>)}
          <button type="button" onClick={() => setOpen(false)} className="ask-skip">취소</button>
        </div>
      ) : (
        <div className="ask-answer">
          <span className="ask-value">{value}</span>
          <button type="button" onClick={() => setOpen(true)} className="ask-skip">수정</button>
          {onClear && <button type="button" onClick={onClear} className="ask-skip">삭제</button>}
        </div>
      )}
    </li>
  )
}

/**
 * 답한 정보(11-02, 답할 질문과 짝): 답할 질문 · AI 대화에서 답한 것을 한곳에 모은다. 답할 질문과 같은 남색 판 · 같은 묶음 이름(자격·인증 · 특허 · 실적 · 기타).
 * 질문처럼 보이지 않게 항목 이름 + 저장된 답으로 보여 주고, 바꾸고 싶을 때만 '바꾸기'로 선택지를 연다(고르면 그 답으로 다시 판정).
 * 정해진 칸이 있는 답(ISMS → 자격·인증 등)은 그 탭에도 반영됐다고 알리고, 정해진 칸이 없는 답(BE1 제안 field: other + otherKey)은
 * '기타'로 여기에만 둔다. 같은 otherKey를 묻는 다른 공고에도 이 답을 쓴다
 */
// example=false(서버 계정, 11-06): 예시 회사 답 · 특허 · 문의 · 기타는 빼고 실제로 넣은 재무만. 없으면 '아직 채운 정보가 없습니다' 틀만 보인다
function Answered({ example = true, finance, patents, onPatent, onGo }: { example?: boolean; finance: FinanceState; patents: typeof PATENTS; onPatent: (no: string, mine: boolean | null) => void; onGo: (t: Tab) => void }) {
  const { notices, answers, answer, inquiries, setInquiry, edits, editInfo } = useStore()
  // 답할 질문의 기타 묶음에서 답한 것(edits['other:키'])도 여기 기타로 온다
  const otherAnswered = example ? EXTRA_PENDING.filter((x) => edits[`other:${x.otherKey}`]) : []
  const extraInfo = example ? EXTRA_INFO : []
  // 인증 답(GS · CSAP)은 기타가 아니라 자격·인증 묶음에(11-03)
  const otherRow = (x: (typeof EXTRA_PENDING)[number], reflect: boolean) => {
    const now = edits[`other:${x.otherKey}`]
    const asked = notices.filter((n) => x.noticeIds.includes(n.id))
    const from = asked[0] ? `${asked[0].title}${asked.length > 1 ? ` 외 ${asked.length - 1}건` : ''}에서 물어봄 · ` : ''
    return (
      <AnsweredRow key={x.otherKey} title={x.title} value={now} sub={reflect ? <>{from}{reflected('procurement', '등록·인증')}</> : `${from}같은 조건을 묻는 공고에도 이 답을 씁니다`}
        options={x.options.map((o) => ({ label: o, on: now === o, pick: () => editInfo(`other:${x.otherKey}`, o) }))} onClear={() => editInfo(`other:${x.otherKey}`, null)} />
    )
  }
  // '모름'은 뺐다(11-02). 있음 · 없음처럼 실제로 답한 것만
  const answered = example ? QUESTIONS.filter((q) => answers[q.id]) : []
  // 특허는 11-03부터 백엔드가 우리 것만 가져와 처음부터 '우리 회사 특허'다. 회사가 채운 정보가 아니라서, 처음 값과 다르게 고친 것만 여기에 둔다
  const checked = !example ? [] : patents.filter((p) => p.mine !== null && p.mine !== PATENTS.find((x) => x.no === p.no)?.mine)
  const replied = !example ? [] : notices.filter((n) => inquiries[n.id] === 'yes' || inquiries[n.id] === 'no')
  const [extra, setExtra] = useState<Record<string, string>>(() => Object.fromEntries(EXTRA_INFO.map((x) => [x.otherKey, x.answer])))
  // 재무: 먼저 채울 정보의 '입력하기'로 넣은 값. 고치는 건 재무 탭에서(입력칸이 많아 여기서 펼치지 않는다)
  const financeFilled = finance.saved ? finFilledAll(finance) : 0
  const total = answered.length + checked.length + replied.length + extraInfo.length + otherAnswered.length + (financeFilled ? 1 : 0)
  const reflected = (tab: Tab, label: string) => <button type="button" onClick={() => onGo(tab)} className="underline underline-offset-2 hover:text-ink">{label}에 반영</button>
  return (
    // 11-03 C-2: 이미 끝난 정보라 할 일('먼저 채울 정보')의 짙은 남색 판 대신 다른 탭과 같은 흰 바탕 · 회색 테두리 상자(is-light)
    <section aria-label="채운 정보" className="ask-panel is-light mt-6">
      {/* 11-12: 채운 정보가 있을 때의 머리말('채운 정보는 판정에 바로 씁니다' · '바꾸면 …')은 뺐다(탭 이름을 되풀이할 뿐이라, 사용자 결정). 빈 화면 안내만 둔다 */}
      {!total && <div className="ask-lead">
        <p className="ask-title">아직 채운 정보가 없습니다</p>
        <p className="ask-note">판정에 필요한 정보에서 답한 내용이 여기에 모입니다.</p>
      </div>}
      {/* 기업 구분은 기본 정보, 나머지 자격 질문은 자격·인증(11-02, 먼저 채울 정보와 같은 묶음) */}
      {[{ title: '기본 정보', list: answered.filter((q) => q.id === 'small') }, { title: '등록·인증', list: answered.filter((q) => q.id !== 'small') }].filter((g) => g.list.length > 0 || g.title === '등록·인증' && (otherAnswered.some((x) => x.cert) || extraInfo.some((x) => x.cert))).map((g) => (
        <AskGroup key={g.title} title={g.title}>
          {g.list.map((q) => {
            const now = answers[q.id]!
            const asked = notices.filter((n) => n.pending === q.id)
            const name = (v: string) => q.yesNo ? (v === 'yes' ? '있음' : '없음') : q.options.find((o) => o.value === v)?.label ?? v
            return (
              <AnsweredRow key={q.id} title={ANSWERED_NAME[q.id] ?? q.question} value={name(now)}
                sub={<>{asked[0] && `${asked[0].title}${asked.length > 1 ? ` 외 ${asked.length - 1}건` : ''} · 판정 ${statusSummary(asked[0].status)} · `}{reflected(STORED[q.id].tab, STORED[q.id].label)}</>}
                options={q.options.map((o) => ({ label: name(o.value), on: now === o.value, pick: () => answer(q.id, o.value) }))} onClear={() => answer(q.id, null)} />
            )
          })}
          {/* 11-04: 시연용 답(ISO 37001 등)도 삭제할 수 있게. 빈 글('')로 지우면 답하지 않은 것으로 보고 여기서 빠진다(자격·인증 탭의 묻는 인증으로 돌아감) */}
          {g.title === '등록·인증' && extraInfo.filter((x) => x.cert && (edits[`other:${x.otherKey}`] ?? x.answer)).map((x) => {
            const now = edits[`other:${x.otherKey}`] ?? x.answer
            return <AnsweredRow key={x.otherKey} title={x.title} value={now} sub={<>{x.notice}에서 물어봄 · {reflected('procurement', '등록·인증')}</>}
              options={x.options.map((o) => ({ label: o, on: now === o, pick: () => editInfo(`other:${x.otherKey}`, o) }))} onClear={() => editInfo(`other:${x.otherKey}`, '')} />
          })}
          {g.title === '등록·인증' && otherAnswered.filter((x) => x.cert).map((x) => otherRow(x, true))}
        </AskGroup>
      ))}
      {financeFilled > 0 && (
        <AskGroup title="재무">
          <li className="ask-item">
            <div className="ask-q"><p className="ask-q-title">재무 정보</p><p className="ask-q-sub">{finYearsOf(finance).filter((y) => finFilled(finance, y)).map((y) => `${y}년`).join(' · ')}{finance.credit.grade && ' · 신용등급'} · {financeFilled}칸 입력</p></div>
            <div className="ask-answer">
              <span className="ask-value">입력함</span>
              <button type="button" onClick={() => onGo('finance')} className="ask-skip">재무 탭에서 수정</button>
            </div>
          </li>
        </AskGroup>
      )}
      {checked.length > 0 && (
        <AskGroup title="특허">
          {checked.map((p) => (
            <AnsweredRow key={p.no} title={p.title} value={p.mine ? '포함' : '제외'} sub={<>{p.no} · {reflected('patents', '특허')}</>}
              options={[{ label: '포함', on: p.mine === true, pick: () => onPatent(p.no, true) }, { label: '제외', on: p.mine === false, pick: () => onPatent(p.no, false) }]} />
          ))}
        </AskGroup>
      )}
      {replied.length > 0 && (
        <AskGroup title="실적">
          {replied.map((n) => (
            <AnsweredRow key={n.id} title={`${n.agency} 실적 인정 범위`} value={inquiries[n.id] === 'yes' ? '실적 인정' : '인정 불가'} sub={`${n.title} · 판정 ${statusSummary(n.status)}`}
              options={[{ label: '실적 인정', on: inquiries[n.id] === 'yes', pick: () => setInquiry(n.id, 'yes') }, { label: '인정 불가', on: inquiries[n.id] === 'no', pick: () => setInquiry(n.id, 'no') }]} onClear={() => setInquiry(n.id, 'sent')} />
          ))}
        </AskGroup>
      )}
      {/* 기타(BE1 11-02 제안의 추가 확인 정보): 항목 사전에 없는 조건. 지금은 예시 값이라 고친 답은 이 화면에만 남는다 */}
      {(extraInfo.some((x) => !x.cert && extra[x.otherKey]) || otherAnswered.some((x) => !x.cert)) && <AskGroup title="기타">
        {extraInfo.filter((x) => !x.cert && extra[x.otherKey]).map((x) => (
          <AnsweredRow key={x.otherKey} title={x.title} value={extra[x.otherKey]} sub={`${x.notice}에서 물어봄 · 같은 조건을 묻는 공고에도 이 답을 씁니다`}
            options={x.options.map((o) => ({ label: o, on: extra[x.otherKey] === o, pick: () => setExtra((e) => ({ ...e, [x.otherKey]: o })) }))} onClear={() => setExtra((e) => { const next = { ...e }; delete next[x.otherKey]; return next })} />
        ))}
        {otherAnswered.filter((x) => !x.cert).map((x) => otherRow(x, false))}
      </AskGroup>}
    </section>
  )
}

/**
 * 관심 분야: 회사에 연결된 회원이면 바꾼다(11-05 BE: 일반 회원도 변경). 관리자 후보는 지금 분야만 본다(회사 확인 뒤에 변경).
 * 홈 화면의 관심 분야 바꾸기(ui.tsx InterestPicker)도 같은 규칙
 */
function Interests({ showLabel = true }: { showLabel?: boolean }) {
  const { user, fields } = useStore()
  const { status } = useAccess()
  // 11-03: '관심 분야' 탭에서는 수정 창 대신 분야 칩을 바로 펼친다(showLabel=false가 그 탭). 다른 곳(예시 아닌 회사의 관심 분야 칸)은 지금처럼 한 줄 + 수정 창
  if (status === 'verified') return showLabel ? <InterestPicker showLabel /> : <InterestInline />
  const interests = fields.filter((f) => !recordFieldsOf(user).includes(f))
  return (
    <div className="company-interest-readonly">
      <p className="text-[16px] font-semibold">{interests.length ? interests.join(' · ') : '아직 고른 관심 분야가 없습니다'}</p>
      <p className="mt-1 text-[13px] text-muted">관심 분야는 회사 확인을 마치면 바꿀 수 있습니다.</p>
    </div>
  )
}

/** 숨긴 공고: 공고 상세에서 '관심 없음'을 누른 공고. 고른 이유는 다음 추천에 반영하고, '다시 보기'로 언제든 풀 수 있다 */
function HiddenNotices() {
  return <ServerHiddenNotices />
}

/** 11-12: 서버 상태로 진행·마감·미확정을 나눈다. 마감일만으로 상태를 추측하지 않는다. */
function HiddenNoticeList({ rows, status }: { rows: HiddenNoticeRow[] | null; status?: string | null }) {
  const { hide } = useStore()
  if (status) return <Card><p className="text-[15px] text-muted">{status}</p></Card>
  if (!rows) return <Card><p className="text-[15px] text-muted">불러오는 중입니다.</p></Card>
  const left = (r: HiddenNoticeRow, none: number) => (r.deadline ? daysLeft(r.deadline) : none)
  const open = rows.filter(r => r.group === 'open').sort((a, b) => left(a, 9999) - left(b, 9999))
  const closed = rows.filter(r => r.group === 'closed').sort((a, b) => left(b, -9999) - left(a, -9999))
  const unknown = rows.filter(r => r.group === 'unknown')
  const row = (r: HiddenNoticeRow) => {
    const isEnded = r.group === 'closed'
    const deadlineText = r.deadline ? `${r.provisional ? '잠정 마감' : '마감'} ${r.group === 'open' && daysLeft(r.deadline) >= 0 ? dday(r.deadline) : dateKo(r.deadline)}` : '마감일 확인 필요'
    const meta = [r.status === 'CANCELLED' && '취소된 공고', r.agency, deadlineText, !r.deadline && r.number].filter(Boolean).join(' · ')
    return (
      <li key={r.id} className={`company-hidden-row ${isEnded ? 'is-expired' : ''}`}>
        <span className="min-w-0">
          <Link to={`/notices/${r.id}`} className="block text-[16px] font-semibold hover:underline">{r.title}</Link>
          <span className="company-record-meta block">{meta}</span>
        </span>
        <button type="button" onClick={() => { hide(r.id, null); showToast('맞춤 공고에 다시 보이게 했습니다', () => hide(r.id, ''), 3000) }} title="맞춤 공고에 다시 보이기" aria-label={`${r.title} 다시 보기`} className="company-unhide"><EyeOff size={16} /></button>
      </li>
    )
  }
  return (
    <Card>
      {rows.length ? (
        <div className="company-groups">
          {open.length > 0 && <Group title={`진행 중 ${open.length}건`}><ul className="company-patent-list">{open.map(row)}</ul></Group>}
          {unknown.length > 0 && <Group title={`상태 확인 필요 ${unknown.length}건`}><ul className="company-patent-list">{unknown.map(row)}</ul></Group>}
          {closed.length > 0 && <Group title={`마감·취소 ${closed.length}건`}><ul className="company-patent-list">{closed.map(row)}</ul></Group>}
        </div>
      ) : (
        <p className="text-[15px] text-muted">숨긴 공고가 없습니다. 공고 상세에서 눈 모양 단추로 숨기면 여기에 모입니다.</p>
      )}
    </Card>
  )
}

/** 숨긴 공고 응답의 기관·상태·마감을 사용한다. 다른 목록이나 시연 값으로 보충하지 않는다. */
function ServerHiddenNotices() {
  const { hidden } = useStore()
  const [items, setItems] = useState<HiddenNoticeItem[] | null>(null)
  const [error, setError] = useState<string | null>(null)
  const ids = Object.keys(hidden).sort().join(',')
  useEffect(() => {
    let alive = true
    listHiddenNotices()
      .then((list) => { if (alive) { setItems(list.filter((i) => i.accessible)); setError(null) } })
      .catch((e: unknown) => { if (alive) setError(e instanceof ApiError ? e.message : '숨긴 공고를 불러오지 못했습니다.') })
    return () => { alive = false }
  }, [ids])
  const rows = items && items.filter(i => i.noticeId in hidden).map(hiddenNoticeRow)
  return <HiddenNoticeList rows={rows} status={error} />
}

