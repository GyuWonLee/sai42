import { itemPageRanges } from '../../../shared/lib/pageRanges'
import { AnimatePresence } from 'motion/react'
import { companyIdOf } from '../../../shared/api/companyScope'
import { getDeletionImpact, type DeletionImpact } from '../api/documentApi'
import { useEffect, useRef, useState, type ReactNode } from 'react'
import { ArrowLeft, ArrowRight, ArrowUpRight, ChevronDown, ChevronRight, Download, FileText, LoaderCircle, Pencil, RotateCw, Trash2, Upload, X } from 'lucide-react'
import { useSearchParams } from 'react-router'
import { Link } from '../../../shared/motion/NavigationMotion'
import { useDocuments } from '../model/DocumentsProvider'
import { useOriginal } from '../model/useOriginal'
import { useAppliedItems } from '../model/useAppliedItems'
import { useDocumentTodos } from '../model/useDocumentTodos'
import { useAssistantPage } from '../../chat/components/Assistant'
import Modal from '../../../shared/ui/Modal'
import { btn, input } from '../../../shared/ui/controlStyles'
import { Button, buttonClass } from '../../../shared/ui/Button'
import { Dropdown } from '../../../shared/ui/Dropdown'
import { Tabs } from '../../../shared/ui/Tabs'
import Pagination from '../../../shared/ui/Pagination'
import { ACCEPTED_FILES, deletionImpact, directInputAt, manualNote, processingNote, processingOf, readsAutomatically, DOCUMENT_KINDS, downloadMemo, fileIssue, inferKind, kindLabel, type DocumentKind, type ExtractedValue, type ValueDecision, type WorkspaceDocument } from '../lib/documents'
import { preparationDraft } from '../../preparation/lib/preparationDraft'
import { useStore } from '../../../app/store'
import PageHeader from '../../../shared/ui/PageHeader'
import { LockedBanner, useAccess, useCandidateGuard } from '../../auth/components/CompanyAccess'
import { showToast } from '../../../shared/ui/Toast'
import { canViewOriginal, VIEW_NOTE, type ViewStatus } from '../api/documentApi'
import { LOCKED_TOAST } from '../../auth/lib/verification'
import NoticeDetailDeck from '../../notices/components/NoticeDetailDeck'
import '../../notices/styles/notice-detail-cards.css'
import './documents-deck.css'
import DocumentChecklist from '../components/DocumentChecklist'
import CandidateReview from '../components/CandidateReview'
import { focusedQualification, matchesQualificationDocument, qualificationDocument } from '../../notices/lib/qualificationGuide'
import { noticeDocuments, requirementItemId } from '../../preparation/lib/documentRequirements'
import { requirementFiles } from '../lib/documentReadiness'

/*
 * 자료함: 회사가 올린 자료(PDF · HWP · HWPX, 파일당 20MB)와 앱 안 준비 메모.
 * API 6.12 기준: 올릴 때 종류(다섯 가지)와 표시 이름만 보내고, 올린 뒤에는 고치거나 내려받지 않는다. 잘못 올렸으면 지우고 다시 올린다.
 * 그래서 파일을 고르면 바로 올리지 않고 종류를 확인하는 단계를 한 번 둔다. 여러 파일은 한 파일씩 차례로 올린다(요청 하나에 파일 하나).
 * 자료는 회사 전체 것이다. 공고와의 연결은 준비 항목에서 한다(PRE-003A). 이 공고용 서류를 여기서 올리면 그 준비 항목에 바로 연결한다.
 * 준비 메모(.md)는 자료함에 올리는 파일이 아니라 앱 안에서만 편집하는 메모라 형식 제한 · 처리 · 판정과 관계없다.
 * 삭제는 되돌릴 수 없어서, 지우기 전에 이 자료로 판정한 공고가 몇 건 무효가 되는지 먼저 보여 준다
 */
type Pending = { id: string; file: File; kind: DocumentKind }
export default function Documents() {
  const { notices, user, answers, reviewNotes, answerTexts, preparing, submitted, judged, itemDocs, forgetDocument, linkDocument } = useStore()
  const { files, loaded, saving, error, save, remove } = useDocuments()
  const [params, setParams] = useSearchParams(), [query, setQuery] = useState('')
  // 검색(11-05): 칠 때마다 거르지 않고, 치기를 멈추고 잠깐 뒤(SEARCH_DELAY_MS)나 Enter를 누르면 거른다(바로바로 바뀌면 정신없어서)
  const [typed, setTyped] = useState('')
  useEffect(() => { const timer = window.setTimeout(() => setQuery(typed), SEARCH_DELAY_MS); return () => window.clearTimeout(timer) }, [typed])
  const clearSearch = () => { setTyped(''); setQuery('') }
  const notice = notices.find(n => n.id === params.get('notice'))
  const condition = focusedQualification(notice, params)
  const focus = condition && qualificationDocument(condition)
  // 준비 목록 · 서류 안내에서 고른 서류
  const need = notice && !focus ? noticeDocuments(notice).find(r => r.id === params.get('need')) : undefined
  const kind = focus?.kind ?? (DOCUMENT_KINDS.some(item => item.id === params.get('kind')) ? params.get('kind')! : 'all')
  function setParam(key: 'kind' | 'need', value: string) { const next = new URLSearchParams(params); if (value === 'all' || next.get(key) === value) next.delete(key); else next.set(key, value); setParams(next, { replace: true, preventScrollReset: true }); clearSearch() }
  const returnToReview = params.get('from') === 'review' || (notice && !preparing.includes(notice.id))
  const reviewPath = notice ? `/notices/${notice.id}` : '/home'
  const [viewing, setViewing] = useState<WorkspaceDocument | null>(null), [deleting, setDeleting] = useState<WorkspaceDocument | null>(null), [pending, setPending] = useState<Pending[]>([]), [issues, setIssues] = useState<string[]>([]), [message, setMessage] = useState(''), [progress, setProgress] = useState('')
  const { status, locked } = useAccess()
  useAssistantPage({ key: `documents-${notice?.id ?? 'all'}`, label: '자료함', notice, suggestions: ['진행 상황 보여줘', '회사 정보 보여줘'] })
  const uploaded = files.filter(file => file.draftText === undefined)
  const needFiles = need && notice ? requirementFiles(need, notice.id, uploaded, itemDocs) : undefined
  // 올린 자료와 앱 안 준비 메모는 나눠 보여 준다
  const shown = (needFiles ?? uploaded).filter(file => (needFiles || kind === 'all' || (!focus && !notice) || file.kind === kind) && (!condition || matchesQualificationDocument(file, condition)) && searchKey(file.name).includes(searchKey(query))).sort((a, b) => b.updatedAt.localeCompare(a.updatedAt))
  const memos = focus ? [] : files.filter(file => file.draftText !== undefined && (!notice || file.noticeId === notice.id)).sort((a, b) => b.updatedAt.localeCompare(a.updatedAt))
  const memoOf = notice ? memos.find(f => f.noticeId === notice.id) : undefined
  // 서류 이름(조건 · 고른 서류)으로 알아보는 자료는, 파일 이름에 그 말이 없으면 표시 이름 앞에 서류 이름을 붙여 보낸다
  const target = focus ?? (need && { kind: need.type, label: need.label, match: need.match })
  const displayName = (file: File) => target?.match && !target.match.test(file.name) ? `${target.label} · ${file.name}` : file.name
  // 형식 · 크기가 맞는 파일만 종류 확인으로 넘긴다. 맞지 않는 파일은 이유를 남기고 건너뛴다
  function pickFiles(selected: File[]) {
    setMessage('')
    if (selected.length > 20) { setIssues(['한 번에 20개까지 고를 수 있습니다.']); return }
    setIssues(selected.map(fileIssue).filter((issue): issue is string => !!issue))
    const fallback = kind !== 'all' ? kind as DocumentKind : undefined
    setPending(selected.filter(file => !fileIssue(file)).map(file => { const inferred = inferKind(file.name); return { id: crypto.randomUUID(), file, kind: target?.kind ?? (inferred === 'OTHER' && fallback ? fallback : inferred) } }))
  }
  async function uploadPending() {
    const added: WorkspaceDocument[] = []
    for (const [index, item] of pending.entries()) {
      setProgress(`${index + 1}/${pending.length} 올리는 중 · ${item.file.name}`)
      const document: WorkspaceDocument = { id: item.id, name: displayName(item.file), file: item.file, kind: item.kind, updatedAt: new Date().toISOString(), ...(!readsAutomatically({ kind: item.kind, name: item.file.name }) ? {} : { processing: 'processing' as const, attempts: 1 }) }
      if (!(await save([document]))) break
      added.push(document)
      if (need && notice && !need.common) linkDocument(notice.id, requirementItemId(need), document.id, true)
    }
    setProgress('')
    setPending(pending.filter(item => !added.some(d => d.id === item.id)))
    // 11-09: 올린 뒤 성공 문구(n개 자료를 올렸습니다 · 종류별 안내)는 띄우지 않는다. 올린 자료는 목록에 바로 보이고, 종류별 안내는 올리기 전에 이미 보여 줬다
  }
  async function createDraft(newVersion = false) {
    if (!notice || !user) return
    if (memoOf && !newVersion) { setViewing(memoOf); return }
    const text = preparationDraft(notice, user, answers, reviewNotes[notice.id] ?? [], answerTexts)
    const document: WorkspaceDocument = { id: crypto.randomUUID(), name: `${user.company}_${notice.title}_공고준비메모${newVersion ? '_새버전' : ''}.md`, file: new Blob([text], { type: 'text/markdown;charset=utf-8' }), draftText: text, kind: 'OTHER', noticeId: notice.id, updatedAt: new Date().toISOString() }
    if (await save([document])) { setViewing(document); setMessage(newVersion ? '기존 준비 메모를 보존하고 새 버전을 만들었습니다.' : '회사 정보와 답변으로 공고 준비 메모를 만들었습니다.') }
  }
  // 준비 메모 줄의 아이콘 단추: 다른 단추와 같은 36px · --radius-lg(11-12: 둥근 회색 바탕 정리)
  const icon = 'grid size-9 place-items-center rounded-[var(--radius-lg)] text-muted hover:text-ink hover:shadow-[inset_0_0_0_1px_var(--color-line-strong)]'
  const startUpload = () => {
    if (status !== 'verified') { showToast(LOCKED_TOAST[status]); return }
    document.getElementById('document-upload')?.click()
  }
  const filters = !focus && !need
  // 11-09: 공고 · 조건 · 서류 없이 들어온 첫 화면은 종류별 묶음으로 보여 준다(공고에서 들어온 화면은 예전 목록)
  const grouped = filters && !notice
  const deckRoot = useRef<HTMLDivElement>(null)
  const linkedGroup = DOC_GROUPS.find(g => g.id === params.get('group')) ?? DOC_GROUPS.find(g => g.kinds.includes(kind as DocumentKind))
  const selectGroup = (id: string) => {
    const next = new URLSearchParams(params)
    next.set('group', id)
    next.delete('kind')
    setParams(next, { replace: true, preventScrollReset: true })
  }
  const original = useOriginal()
  const applied = useAppliedItems(uploaded)
  // 재무 숫자를 넣었는지(회사 정보 '먼저 채울 정보'와 같은 기준). 아직이면 재무 자료도 할 일로 묶음 안 맨 위에
  const { financeSaved, financeFilled } = useDocumentTodos()
  // 종류 탭 · 공고에서 들어온 목록은 DOCUMENT_PAGE_SIZE(10)개씩 쪽을 나눈다. 탭이나 검색어가 바뀌면 첫 쪽으로
  const [page, setPage] = useState(1)
  useEffect(() => { setPage(1) }, [kind, query, need?.id])
  // 할 일이 있는 자료(올렸는데도 입력이 필요한 자료): 값 확인(CONFIRM_VALUES) · 다시 읽기(REPROCESS) · 미리보기 변환 실패 ·
  // 아직 숫자를 넣지 않은 재무 자료(11-09: 재무는 읽지 않아 직접 넣어야 함. 넣으면 할 일이 아니다)
  const financePending = (file: WorkspaceDocument) => { const p = processingOf(file); return p?.nextAction === 'DIRECT_INPUT' && p.directInputSection === 'FINANCE' && !financeSaved }
  const needsAction = (file: WorkspaceDocument) => { const next = processingOf(file)?.nextAction; return next === 'CONFIRM_VALUES' || next === 'REPROCESS' || file.remote?.viewStatus === 'CONVERSION_FAILED' || financePending(file) }
  const todo = shown.filter(needsAction)
  const rest = shown.filter(file => !needsAction(file))
  // 할 일이 있는 자료를 맨 위로(한 목록 안에서)
  const ledgerFiles = [...todo, ...rest]
  const ranges = itemPageRanges(ledgerFiles.length, DOCUMENT_PAGE_SIZE)
  const pageCount = Math.max(1, ranges.length)
  const currentPage = Math.min(page, pageCount)
  const range = ranges[currentPage - 1]
  const pageFiles = range ? ledgerFiles.slice(range.start, range.end) : []
  const groups = DOC_GROUPS.map(g => ({ ...g, files: ledgerFiles.filter(file => g.kinds.includes(file.kind)) }))
  const matchingMemos = memos.filter(file => searchKey(file.name).includes(searchKey(query)))
  const activeGroup = (linkedGroup ?? DOC_GROUPS[0]).id
  const changePage = (next: number) => { setPage(next); document.getElementById('document-list')?.scrollIntoView({ block: 'start', behavior: 'smooth' }) }
  // 넣은 값 목록을 펼친 자료(11-09 C안)
  const [openApplied, setOpenApplied] = useState<string[]>([])
  const uploadButton = <Button type="button" disabled={!loaded || saving} variant="fill" size="md" className={`document-upload-btn ${locked ? 'is-locked' : ''}`} onClick={() => startUpload()}><Upload className="size-4" />자료 등록</Button>
  const candidateGuard = useCandidateGuard()
  // 자료에서 얻은 정보 칸(11-09 종류별 묶음): 문장('실적 1건을 넣었습니다') 대신 얻은 값을 바로 보여 준다.
  const resultOf = (file: WorkspaceDocument) => {
    // 아직 정하지 않은 읽은 값 수. 처리 중 · 실패 · 확인 완료면 0
    const toConfirm = file.reviewedAt || file.processing === 'processing' || file.processing === 'failed' ? 0 : file.extraction?.values.filter(v => !v.decision).length ?? 0
    const at = confirmAt(file, uploaded)
    const processing = processingOf(file)
    const direct = directInputAt(processing)
    const stored = processing?.status === 'UNSUPPORTED' || processing?.status === 'NO_CANDIDATES'
    const appliedTo = applied(file)
    const open = openApplied.includes(file.id)
    const word = file.kind === 'PROJECT_EVIDENCE' ? '실적' : file.kind === 'CERTIFICATE' ? '인증' : '값'
    // 11-12 B안: 얻은 정보가 주인공(16px 굵게). 할 일 줄에만 위에 남색 한 줄(확인할 것 · 입력할 것). 읽기 실패는 '읽지 못함' + 다시 읽기 단추만(11-13: 남색 줄과 겹쳐 애매)
    const value = (title: string, sub?: ReactNode, action?: ReactNode, need?: string) => <>{need && <p className="doc-need">{need}</p>}<p className="doc-value">{title}</p>{sub && <p className="doc-value-sub">{sub}</p>}{action && <div className="mt-2">{action}</div>}</>
    if (processing?.status === 'PROCESSING') return <span className="ledger-quiet">읽는 중</span>
    // 11-11 WAITING: 자동 추출 대기. 서버가 이어서 읽지만 기다리는 동안 직접 입력으로 안내
    // 할 일 단추 앞에 까닭 한 줄(11-12: 단추만 있으면 왜 해야 하는지 몰라서)
    const because = (text: string, action?: ReactNode, need?: string) => <>{need && <p className="doc-need">{need}</p>}<p className="doc-value-sub">{text}</p>{action && <div className="mt-2">{action}</div>}</>
    // 직접 입력 단추는 어디서나 같은 남색 단추(11-12: 대기 줄만 흰 단추였다)
    if (processing?.status === 'WAITING') return value('자동 추출 대기', processing.reason === 'GMS_DAILY_LIMIT' ? '내일 이어서 읽습니다' : '읽기 한도가 풀리면 이어서 읽습니다', direct ? <Link to={direct.to} className={buttonClass('fill', 'md')}>{direct.label}</Link> : undefined, direct ? '입력할 것' : undefined)
    if (processing?.nextAction === 'REPROCESS' || file.remote?.viewStatus === 'CONVERSION_FAILED') return because(file.remote?.viewStatus === 'CONVERSION_FAILED' && processing?.nextAction !== 'REPROCESS' ? '원본 보기용 변환을 못 함' : '읽지 못함', canReprocess(file) ? <RetryButton id={file.id} /> : undefined)
    // 재무는 한 칸이라도 넣었으면 '재무 탭에 입력함 ›'만(11-12: 몇 칸인지는 서버가 주지 않는 FE 계산이라 숫자를 뺐다). 아니면 직접 입력 단추
    if (stored && direct && processing?.directInputSection === 'FINANCE' && financeFilled) return <Link to={direct.to} className="doc-value-link">재무 탭에 입력함<ChevronRight className="size-4" aria-hidden /></Link>
    if (stored) return direct ? value(processing?.directInputSection === 'FINANCE' ? '재무 숫자' : `${word} 값`, processing?.directInputSection === 'FINANCE' ? '재무 자료는 읽지 않음' : '자동으로 읽지 못함', <Link to={direct.to} className={buttonClass('fill', 'md')}>{direct.label}</Link>, '입력할 것') : <span className="doc-kept">보관</span>
    if (processing?.status === 'CONFIRMED') {
      if (!appliedTo) return <span className="ledger-quiet">회사 정보에 넣음</span>
      if (!appliedTo.items.length) return <span className="ledger-quiet">{appliedTo.edited ? `고친 값 ${appliedTo.edited}건` : '넣은 값 없음'}</span>
      const [first, ...more] = appliedTo.items
      // 끝난 줄: 얻은 값 뒤에 그 값이 있는 회사 정보 탭으로 가는 길
      const tabName = first.to.includes('records') ? '실적 탭' : first.to.includes('procurement') ? '등록·인증 탭' : '회사 정보'
      return value(first.title, <>{[first.year, first.detail].filter(Boolean).join(' · ') || `${appliedTo.word} · 회사 정보에 넣음`}<Link to={first.to} className="doc-value-link is-quiet">{tabName}에서 보기<ChevronRight className="size-4" aria-hidden /></Link>{more.length > 0 && <button type="button" className="doc-value-more" aria-expanded={open} onClick={() => setOpenApplied(list => open ? list.filter(id => id !== file.id) : [...list, file.id])}>외 {more.length}건<ChevronDown className="size-4" aria-hidden /></button>}</>)
    }
    const found = shortName(file.extraction?.values.find(v => ['사업명', '인증명', '등록 분야'].includes(v.label))?.value)
    const reviewLabel = word === '값' ? '추출 내용 확인' : `${word} 확인`
    if (file.remote && processing?.nextAction === 'CONFIRM_VALUES') return value(`${word} ${processing.candidateCount ?? 0}건 찾음`, `AI가 찾은 ${word} · 맞으면 회사 정보에 넣음`, <Button type="button" variant="fill" size="md" onClick={() => setViewing(file)}>{reviewLabel}</Button>, '확인할 것')
    if (toConfirm > 0) return value(found ?? `${word} 1건 찾음`, `AI가 찾은 ${word} · 맞으면 회사 정보에 넣음`, at ? <Link to={at.to} className={buttonClass('fill', 'md')}>{reviewLabel}</Link> : <Button type="button" variant="fill" size="md" onClick={() => setViewing(file)}>{reviewLabel}</Button>, '확인할 것')
    return <span className="doc-kept">보관</span>
  }
  // 판정에 쓰지 않고 보관만 하는 자료(포트폴리오 · 기타 등): 이름은 그대로 읽히게, 오른쪽 '보관'만 흐리게
  const isKept = (file: WorkspaceDocument) => { const p = processingOf(file); return (p?.status === 'UNSUPPORTED' || p?.status === 'NO_CANDIDATES') && !directInputAt(p) }
  const nameButton = (file: WorkspaceDocument) => <button type="button" onClick={() => original.viewable(file) ? void original.open(file) : setViewing(file)} className="document-name" data-original={original.viewable(file) || undefined} title={original.viewable(file) ? '새 탭에서 원본 열기' : undefined} disabled={original.opening === file.id}>{shownName(file.name)}{original.viewable(file) && <><ArrowUpRight className="document-name-open" aria-hidden /><span className="sr-only">(새 탭에서 원본 열기)</span></>}</button>
  // '외 n건'을 펼치면 줄 아래로 나머지 넣은 값
  const appliedList = (file: WorkspaceDocument) => { const appliedTo = applied(file); return openApplied.includes(file.id) && appliedTo && appliedTo.items.length > 1 ? <ul className="ledger-applied-list" aria-label={`${file.name}에서 회사 정보에 넣은 값`}>{appliedTo.items.slice(1).map(item => <li key={item.key}><span>{[item.year, item.title, item.detail].filter(Boolean).join(' · ')}</span><Link to={item.to} className="ledger-action is-quiet">{item.to.includes('records') ? '실적 탭' : item.to.includes('procurement') ? '등록·인증 탭' : '회사 정보'}</Link></li>)}</ul> : null }
  const renderRow = (file: WorkspaceDocument) => {
    const result = resultOf(file)
    return <li key={file.id} className="ledger-row">
      <div className="ledger-name">{nameButton(file)}<p className="ledger-meta">{file.remote?.reviewPending && <b>관리자 재확인 대기 · </b>}{kindLabel(file.kind)} · {fileMeta(file)}</p></div>
      <div className="ledger-result">{result}</div>
      <button type="button" disabled={saving} className="ledger-delete" aria-label={`${file.name} 삭제`} onClick={() => setDeleting(file)}>삭제</button>
      {appliedList(file)}
    </li>
  }
  const toolbar = <div className="document-toolbar">
        <input className="document-search" aria-label="자료 검색" type="search" value={typed} onChange={event => setTyped(event.target.value)} onKeyDown={event => { if (event.key === 'Enter') setQuery(typed) }} placeholder="자료 이름 검색" />
        {uploadButton}
      </div>
  const uploadForm = <PendingUpload items={pending} label={target?.label} displayName={displayName} busy={saving || !!progress} onChange={setPending} onCancel={() => setPending([])} onUpload={() => void uploadPending()} />
  const memoList = (visibleMemos: WorkspaceDocument[]) => visibleMemos.length > 0 && <section className="mt-8" aria-labelledby="document-memos">
      <h2 id="document-memos" className="text-base font-semibold">준비 메모</h2>
      <p className="mt-1 text-[13px] text-muted">앱 안에서만 편집하는 메모입니다. 자료함에 올린 자료가 아니라 판정 근거로 쓰지 않고, 다운로드하면 .md 파일로 받습니다.</p>
      <ul className="workspace-panel mt-3 divide-y divide-line px-5">{visibleMemos.map(file => <li data-document-row key={file.id} className="flex flex-wrap items-center gap-3 py-4"><div className="min-w-0 flex-1 basis-48"><button type="button" onClick={() => setViewing(file)} className="break-words text-left text-[15px] font-semibold hover:text-indigo">{file.name.replace(/\.md$/, '')}</button><p className="mt-1 text-[13px] text-faint">{notices.find(n => n.id === file.noticeId)?.title ?? '연결 공고 없음'} · {new Date(file.updatedAt).toLocaleDateString('ko-KR')} 수정</p></div><div className="flex items-center gap-1"><button type="button" className={icon} aria-label={`${file.name} 편집`} onClick={() => setViewing(file)}><Pencil className="size-4" /></button><button type="button" className={icon} aria-label={`${file.name} 다운로드`} onClick={() => downloadMemo(file)}><Download className="size-4" /></button><button type="button" disabled={saving} className={`${icon} text-muted`} aria-label={`${file.name} 삭제`} onClick={() => setDeleting(file)}><Trash2 className="size-4" /></button></div></li>)}</ul>
    </section>
  return <div className={`workspace-page documents-page mx-auto max-w-6xl px-5 pb-36 pt-10 sm:px-8${grouped ? ' document-deck-page' : ''}`} {...candidateGuard}>
    {notice && <Link to={returnToReview ? reviewPath : `/prepare?notice=${notice.id}`} className="mb-5 inline-flex items-center gap-1 text-sm font-semibold text-muted"><ArrowLeft className="size-4" />{returnToReview ? '공고 검토로' : '준비 목록으로'}</Link>}
    {/* 11-09 A안: 왼쪽 막대는 메뉴 이름이 평소에 안 보여서, 첫 화면에 작은 화면 이름을 둔다(큰 제목은 노션처럼 보여서 쓰지 않는다).
        공고 · 조건으로 들어온 화면은 메뉴와 이름이 달라 아래 PageHeader에 제목을 둔다 */}
    {grouped && <header className="document-page-header"><h1 className="page-name">자료함</h1>{toolbar}</header>}
    {/* 11-05 B안: 종류 탭이 있으면 검색칸 · 자료 등록을 탭 줄 오른쪽 끝에 둔다(맨 위에 단추만 몰린 빈 줄이 생기지 않게).
        탭이 없는 화면(조건 · 서류 하나로 들어온 화면)은 자료 등록을 제목 줄에 둔다 */}
    {(focus || notice || need) && <PageHeader title={focus?.label ?? (notice ? '이 공고의 준비 자료' : undefined)} eyebrow={notice ? notice.agency : undefined} description={notice?.title} action={!filters ? uploadButton : undefined} />}
    <LockedBanner what="자료 등록" className="mt-6" />
    {focus && condition && <section className="workspace-panel my-7 p-5 sm:p-6"><h2 className="text-base font-semibold">확인할 조건</h2><p className="mt-2 text-[15px] leading-relaxed">{condition.clause}</p><p className="mt-3 text-sm leading-relaxed text-muted">{shown.length ? '등록한 자료의 내용을 확인해야 합니다.' : '조건을 확인할 수 있는 자료를 등록하면 함께 확인합니다.'} 파일 등록과 참여 자격 충족은 별도로 확인합니다.</p></section>}
    {notice && !focus && <DocumentChecklist notice={notice} files={files} links={itemDocs} selected={need?.id ?? ''} onPick={id => setParam('need', id)} />}
    <input id="document-upload" type="file" multiple accept={ACCEPTED_FILES} hidden onChange={event => { const selected = Array.from(event.target.files ?? []); event.target.value = ''; if (selected.length) pickFiles(selected) }} />
    {/* 11-05: 이름표 달린 큰 거르기 상자 대신 다른 화면과 같은 탭(종류 · 개수) + 오른쪽 끝 검색칸 · 자료 등록. 좁으면 둘이 탭 아래 줄로 */}
    {filters && !grouped && <div className="document-filters">
      <div className="document-filters-tabs"><Tabs<string> plainCount value={kind} onChange={value => { if (value !== kind) setParam('kind', value) }} items={[{ id: 'all', label: '전체' }, ...DOCUMENT_KINDS].map(k => ({ value: k.id, label: k.label, count: k.id === 'all' ? uploaded.length : uploaded.filter(f => f.kind === k.id).length }))} /></div>
      {toolbar}
    </div>}
    {/* 파일을 고르면 종류 확인 칸은 자료 등록 단추 바로 아래에 */}
    {pending.length > 0 && (grouped
      ? <Modal title="자료 등록" onClose={() => { if (!saving && !progress) setPending([]) }}>{uploadForm}</Modal>
      : uploadForm)}
    {need && <p className="my-5 text-sm text-muted"><span className="font-semibold text-ink">{need.label}</span> · {need.common ? '자료함에서 이 서류로 보이는 자료입니다.' : '준비 목록에서 이 서류에 연결한 자료입니다. 여기서 올리면 바로 연결합니다.'} <button type="button" className="font-semibold text-indigo hover:underline" onClick={() => setParam('need', need.id)}>모든 자료 보기</button></p>}
    {notice && !focus && <section className="mb-7 flex flex-wrap items-center justify-between gap-4 rounded-[8px] border border-line bg-white p-5"><div><h2 className="text-[17px] font-bold">답변으로 준비 메모 만들기</h2></div><Button type="button" disabled={!loaded || saving} onClick={() => void createDraft()} variant="fill" size="md" className="document-upload-btn"><FileText className="size-4" />{memoOf ? '준비 메모 편집' : '공고 준비 메모 만들기'}</Button></section>}
    {(issues.length > 0 || error) && <div role="alert" className="mb-4 space-y-1 text-sm text-hot">{issues.map(issue => <p key={issue}>{issue}</p>)}{error && <p>{error}</p>}</div>}
    <p role="status" className="mb-3 text-sm text-indigo">{progress || message}</p>
    {!loaded ? <p className="py-12 text-center text-muted">자료를 불러오는 중입니다.</p> : grouped ? <div className="document-deck-root" ref={deckRoot} data-auto-page-controls>
      <NoticeDetailDeck key={query} root={deckRoot} rowListLabel="자료 분류" active={activeGroup} onChange={selectGroup} slidePages balanceLastPage={false}
        overviewHeader={null} tabs={groups.map(g => ({ value: g.id, label: g.label, count: g.files.length + (g.id === 'etc' ? matchingMemos.length : 0) }))}
        panels={Object.fromEntries(groups.map(g => [g.id, <section className="document-category" key={g.id}>
          {g.files.length > 0 ? <>
            <div className="doc-groups-head" aria-hidden><span>자료</span><span /><span>자료에서 얻은 정보</span><span /></div>
            <ul>{g.files.map(file => <li data-document-row key={file.id} className={`doc-item${isKept(file) ? ' is-kept' : ''}`}>
              <div className="min-w-0">{nameButton(file)}<p className="ledger-meta">{file.remote?.reviewPending && <b>관리자 재확인 대기 · </b>}{g.kinds.length > 1 ? `${kindLabel(file.kind)} · ` : ''}{fileMeta(file)}</p></div>
              <DocLink />
              <div className="doc-item-result">{resultOf(file)}</div>
              <button type="button" disabled={saving} className="ledger-delete" aria-label={`${file.name} 삭제`} onClick={() => setDeleting(file)}>삭제</button>
              {appliedList(file)}
            </li>)}</ul>
          </> : !(g.id === 'etc' && matchingMemos.length) && <p className="doc-group-empty">{query ? '이 분류에 검색 결과가 없습니다.' : '아직 등록한 자료가 없습니다.'}</p>}
          {g.id === 'etc' && memoList(matchingMemos)}
        </section>]))} />
    </div> : shown.length === 0 ? <section className="workspace-panel px-5 py-10 text-center"><h2 className="text-xl font-semibold">{focus ? '이 조건에 등록한 자료가 없습니다.' : need ? `‘${need.label}’로 쓸 자료가 없습니다.` : uploaded.length ? '검색 결과가 없습니다.' : '아직 등록한 자료가 없습니다.'}</h2><p className="mt-2 text-sm text-muted">{focus || need ? '상단의 자료 등록에서 파일을 선택할 수 있습니다.' : uploaded.length ? '검색어나 종류를 바꿔 다시 찾을 수 있습니다.' : notice ? '위 서류 안내에서 서류를 고르고 자료를 등록할 수 있습니다.' : '조달 등록증·실적증명서 등 회사 공통 자료부터 등록하면 됩니다.'}</p>{!focus && !need && (kind !== 'all' || query) && <button type="button" className={`${btn.text} mt-4 text-sm`} onClick={() => { setParam('kind', 'all') }}>모든 자료 보기</button>}</section> : <><div id="document-list" className="ledger scroll-mt-24"><div className="ledger-head" aria-hidden><span>자료</span><span>자료에서 얻은 정보</span><span /></div><ul className="ledger-rows">{pageFiles.map(renderRow)}</ul></div><Pagination page={currentPage} pageCount={pageCount} onChange={changePage} label="자료 쪽 이동" /></>}
    {!grouped && memoList(memos)}
    {memoOf && <button type="button" disabled={saving} onClick={() => void createDraft(true)} className="mt-6 text-sm font-semibold text-indigo underline underline-offset-4">최신 답변으로 새 준비 메모 만들기</button>}
    {notice && <div className="mt-8 flex flex-wrap items-center justify-end gap-4">
      {focus && <Link to={`/documents?notice=${notice.id}&from=review`} className={btn.text}>이 공고의 전체 자료</Link>}
      <Link to={returnToReview ? reviewPath : `/prepare?notice=${notice.id}`} className={buttonClass('line', 'md')}>{returnToReview ? '공고 검토 이어가기' : '준비 목록 이어가기'}<ArrowRight className="size-4" /></Link>
    </div>}
    <AnimatePresence>{viewing && (viewing.draftText !== undefined
      ? <MemoEditor key={viewing.id} file={viewing} onClose={() => setViewing(null)} onSave={async file => { if (await save([file])) { setViewing(null); setMessage('준비 메모를 저장했습니다.') } }} saving={saving} />
      : <DocumentInfo key={viewing.id} file={viewing} onClose={() => setViewing(null)} onDelete={() => { setDeleting(viewing); setViewing(null) }} />)}</AnimatePresence>
    <AnimatePresence>{deleting && <DeleteDialog key={deleting.id} file={deleting} impact={deletionImpact(deleting, notices.filter(n => judged.includes(n.id) || preparing.includes(n.id) || submitted.includes(n.id)), itemDocs)} saving={saving} onClose={() => setDeleting(null)} onDelete={async () => {
      if (!(await remove(deleting.id))) return
      forgetDocument(deleting.id)
      setMessage(deleting.draftText !== undefined ? '준비 메모를 삭제했습니다.' : '자료를 삭제했습니다.')
      setDeleting(null)
    }} />}</AnimatePresence>
  </div>
}

/**
 * 읽은 값 확인은 그 값이 들어갈 회사 정보 탭에서 한다(11-05): 이미 있는 값과 나란히 봐야 같은 것인지 알 수 있어서.
 * 실적 증빙 → 실적 탭. 재무 서류는 11-05부터 값을 읽지 않고 보관만(재무제표 읽기는 MVP 이후). 인증서 · 기타는 아직 탭에 자리가 없어 자료함 창에서 확인한다
 */
function confirmAt(file: WorkspaceDocument, _files?: WorkspaceDocument[]) {
  if (file.kind === 'PROJECT_EVIDENCE') return { to: '/company?tab=records', label: '실적 탭에서 확인' }
  return undefined
}

/** 종류별 묶음(11-09). 포트폴리오 · 기타는 판정에 쓰지 않는 보관 자료라 한 묶음. 설명 문구는 두지 않는다(사용자: 주저리 설명 빼기) */
const DOC_GROUPS: { id: string; label: string; kinds: DocumentKind[] }[] = [
  { id: 'evidence', label: '실적 증빙', kinds: ['PROJECT_EVIDENCE'] },
  { id: 'cert', label: '인증서', kinds: ['CERTIFICATE'] },
  { id: 'finance', label: '재무', kinds: ['FINANCIAL'] },
  { id: 'etc', label: '포트폴리오 · 기타', kinds: ['PORTFOLIO', 'OTHER'] },
]
/** 11-12 바안: 자료 → 얻은 정보 이음(점선 + 끝 찬 점). 넓을 때는 가로, 좁을 때는 자료 이름 아래에서 꺾여 들어간다 */
function DocLink() {
  return <span className="doc-link" aria-hidden>
    <svg className="doc-link-flat" viewBox="0 0 64 22" preserveAspectRatio="xMidYMid meet"><path d="M4 11 H54" stroke="currentColor" strokeWidth="1.5" strokeDasharray="1.5 4" strokeLinecap="round" fill="none" /><circle cx="59" cy="11" r="2.5" className="doc-link-dot" /></svg>
    <svg className="doc-link-bend" viewBox="0 0 28 22"><path d="M8 -8 V11 H20" stroke="currentColor" strokeWidth="1.5" strokeDasharray="1.5 4" strokeLinecap="round" fill="none" /><circle cx="24" cy="11" r="2.5" className="doc-link-dot" /></svg>
  </span>
}

/** 파일 이름을 읽기 쉽게: 확장자는 떼고(아래 줄에 형식으로), 밑줄 문자는 띄어쓰기로. 실제 이름은 바꾸지 않는다 */
const shownName = (name: string) => name.replace(/\.[a-z0-9]{2,5}$/i, '').replace(/_+/g, ' ').trim() || name
const fileFormat = (name: string) => name.match(/\.([a-z0-9]{2,5})$/i)?.[1].toUpperCase()
/** 'ISMS-P(정보보호 및 …)'처럼 괄호 설명이 붙은 이름은 앞부분만 */
const shortName = (name?: string) => name?.replace(/\s*\(.*\)\s*$/, '').trim() || undefined
/** 목록 아래 줄: 형식 · 날짜(10월 20일, 올해가 아니면 2025년 10월 20일) */
const fileMeta = (file: WorkspaceDocument) => [fileFormat(file.name), longDate(file.updatedAt)].filter(Boolean).join(' · ')
const longDate = (iso: string) => { const d = new Date(iso); return `${d.getFullYear() === new Date().getFullYear() ? '' : `${d.getFullYear()}년 `}${d.getMonth() + 1}월 ${d.getDate()}일` }


// 한 쪽에 보이는 자료 수(종류 탭 · 공고에서 들어온 목록). 11-09 사용자 요청으로 10
const DOCUMENT_PAGE_SIZE = 10

/** 검색은 띄어쓰기 · 밑줄 문자를 빼고 비교한다(목록은 '_'를 띄어쓰기로 보여 줘서, 보이는 대로 쳐도 찾게) */
const searchKey = (text: string) => text.toLowerCase().replace(/[\s_]+/g, '')

// 치기를 멈춘 뒤 이만큼 기다렸다가 거른다
const SEARCH_DELAY_MS = 400

/** 올리기 전 종류 확인: 올린 뒤에는 종류와 이름을 바꿀 수 없어서(API 6.12) 여기서 한 번 확인한다 */
function PendingUpload({ items, label, displayName, busy, onChange, onCancel, onUpload }: { items: Pending[]; label?: string; displayName: (file: File) => string; busy: boolean; onChange: (items: Pending[]) => void; onCancel: () => void; onUpload: () => void }) {
  // 11-09: '올릴 자료 n개' 제목은 뺐다(아래 'n개 올리기' 단추가 같은 말을 해서)
  return <section className="workspace-panel document-pending my-7 p-5" aria-label="올릴 자료">
    <p className="text-sm text-muted">{label ? `‘${label}’ 자료로 올립니다. ` : ''}종류를 확인해 주십시오. 올린 뒤에는 이름과 종류를 바꿀 수 없습니다.</p>
    {/* 올리기 전에 알린다(11-05 BE1): 올렸는데 아무것도 안 채워지는 일을 겪지 않게 */}
    {[...new Set(items.map(item => manualNote({ kind: item.kind, name: item.file.name })).filter(Boolean))].map(note => <p key={note} className="mt-2 text-sm font-semibold text-ink">{note}</p>)}
    <ul className="mt-4 divide-y divide-line">{items.map(item => <li key={item.id} className="flex flex-wrap items-center gap-3 py-3">
      <span className="min-w-0 flex-1 basis-48 break-words text-[15px] font-semibold">{displayName(item.file)}</span>
      {/* 11-09: 종류 고르기를 빼기(X) 바로 옆에 붙인다(사이가 떠 보여서) */}<span className="flex shrink-0 items-center gap-1"><Dropdown<DocumentKind> label={`${item.file.name} 종류`} value={item.kind} onChange={kind => onChange(items.map(x => x.id === item.id ? { ...x, kind } : x))} options={DOCUMENT_KINDS.map(k => ({ value: k.id, label: k.label }))} /><button type="button" className="grid size-9 place-items-center rounded-md text-faint hover:bg-mist hover:text-ink" aria-label={`${item.file.name} 빼기`} onClick={() => onChange(items.filter(x => x.id !== item.id))}><X className="size-4" /></button></span>
    </li>)}</ul>
    <div className="mt-4 flex justify-end gap-2"><Button type="button" variant="line" size="md" onClick={onCancel}>취소</Button><Button type="button" variant="fill" size="md" className="document-upload-btn" disabled={busy} onClick={onUpload}><Upload className="size-4" />{items.length}개 올리기</Button></div>
  </section>
}

/** 다시 처리(6.12C). 11-06 BE1: 연결 회원 누구나(canManage는 늘 true). 예전 서버를 위해 canManage는 그대로 본다 */
const canReprocess = (file: WorkspaceDocument) => !file.remote || file.remote.canManage
function RetryButton({ id }: { id: string }) {
  const { retry } = useDocuments()
  // 할 일(확인하기 · 다시 읽기)은 장부 안에서도 채운 단추로 둔다(11-09: 밑줄 글자로 바꾸니 할 일이 눈에 안 띈다는 지적)
  return <Button type="button" variant="fill" size="md" onClick={() => void retry(id)}><RotateCw className="size-4" />다시 읽기</Button>
}

/** 삭제 확인: 지우면 되돌릴 수 없다. 이 자료로 판정한 공고와 연결한 준비 항목을 먼저 보여 준다(API deletion-impact) */
function DeleteDialog({ file, impact, saving, onClose, onDelete }: { file: WorkspaceDocument; impact: ReturnType<typeof deletionImpact>; saving: boolean; onClose: () => void; onDelete: () => Promise<void> }) {
  const { error } = useDocuments()
  const { user } = useStore()
  const memo = file.draftText !== undefined
  // 서버 자료(6.12B, 11-06): 지우기 전에 서버가 알려 주는 영향(함께 빠질 회사 정보 · 고쳐서 남는 항목 · AI 처리 취소)을 보여 준다
  const companyId = file.remote ? companyIdOf(user) : null
  const [server, setServer] = useState<DeletionImpact | null | 'error'>(null)
  useEffect(() => {
    if (!companyId || !file.remote) return
    let alive = true
    getDeletionImpact(companyId, file.remote.documentId).then((v) => { if (alive) setServer(v) }).catch(() => { if (alive) setServer('error') })
    return () => { alive = false }
  }, [companyId, file.remote])
  const fieldName = (f: string) => (f === 'project' ? '실적' : f === 'certifications' ? '인증' : '회사 정보')
  return <Modal title={memo ? '준비 메모 삭제' : '자료 삭제'} onClose={onClose}>
    <div className="modal-scroll px-5 py-5">
      <p className="mb-3 break-words text-base font-semibold">{memo ? file.name : shownName(file.name)}</p>
      <div className="space-y-2">
        {companyId ? (server === null ? <p className="text-[15px] text-muted">지우면 무엇이 바뀌는지 확인하고 있습니다.</p> : server === 'error' ? <p className="text-[15px] text-muted">지우면 무엇이 바뀌는지 확인하지 못했습니다. 지워도 되는지 확실하지 않으면 취소해 주십시오.</p> : <>
          {server.removedProfileItems.length > 0 ? <div><p className="text-[15px] font-semibold text-hot">회사 정보에서 {server.removedProfileItems.length}개 항목이 함께 빠집니다</p><p className="mt-1 text-sm text-ink/80">이 자료에서 확인해 넣은 값입니다. 빠지면 관련 공고를 다시 판정합니다.</p><ul className="mt-3 space-y-1 text-sm">{server.removedProfileItems.slice(0, 3).map(i => <li key={i.itemId}>· {fieldName(i.field)} · {i.label ?? '이름 없음'}</li>)}{server.removedProfileItems.length > 3 && <li className="text-muted">외 {server.removedProfileItems.length - 3}개</li>}</ul></div>
            : <p className="text-[15px] leading-relaxed">회사 정보에서 빠지는 항목이 없습니다.</p>}
          {server.keptEditedItemCount > 0 && <p className="text-sm text-muted">이 자료에서 가져와 직접 고친 항목 {server.keptEditedItemCount}개는 그대로 남습니다.</p>}
          {server.processingCancelled && <p className="text-sm text-muted">AI가 이 자료를 읽는 중이라, 지우면 읽기도 멈춥니다.</p>}
        </>) : memo ? <p className="text-[15px] leading-relaxed">앱 안 메모라 판정 결과에는 영향이 없습니다.</p> : impact.judged.length > 0 ? <div><p className="text-[15px] font-semibold text-hot">이 자료로 판정한 공고 {impact.judged.length}건의 결과가 무효가 됩니다</p><p className="mt-1 text-sm text-ink/80">다시 판정할 때까지 그 결과를 현재 판정으로 보여 주지 않습니다.</p><ul className="mt-3 space-y-1 text-sm">{impact.judged.slice(0, 3).map(n => <li key={n.id}>· {n.title}</li>)}{impact.judged.length > 3 && <li className="text-muted">외 {impact.judged.length - 3}건</li>}</ul></div> : <p className="text-[15px] leading-relaxed">{file.reviewedAt ? '이 자료로 판정한 공고가 없습니다.' : '아직 읽은 값을 확인하지 않은 자료라 판정에 쓰지 않았습니다.'} 판정 결과는 바뀌지 않습니다.</p>}
        {!companyId && impact.linkedItems > 0 && <p className="text-sm text-muted">준비 항목 {impact.linkedItems}개에 연결된 자료라 연결도 함께 풀립니다.</p>}
      </div>
      <p className="mt-4 text-sm text-muted">삭제하면 되돌릴 수 없습니다.{memo ? '' : ' 삭제 중에 문제가 생기면 자료는 지워지지 않고 그대로 남습니다.'}</p>
      {error && <p role="alert" className="text-sm text-hot">{error}</p>}
    </div>
    <footer className="document-delete-actions">
      <Button variant="line" onClick={onClose}>취소</Button>
      <Button variant="fill" disabled={saving} onClick={() => void onDelete()}>{saving ? '삭제 중' : '삭제'}</Button>
    </footer>
  </Modal>
}

/**
 * 읽은 값 확인(API 6.13): AI가 자료에서 읽은 값을 하나씩 반영 · 수정 · 제외한다.
 * 정한 것만 먼저 저장(일부 확인)하거나, 모두 정한 뒤 확인 완료한다. 확인한 값만 회사 정보에 반영되고 관련 공고를 다시 판정한다.
 * 처리 상태(6.12-1)대로: 처리 중이면 기다림, 실패면 [다시 읽기](권한이 있을 때만), 미지원 · 찾은 값 없음이면 직접 넣는 곳을 보여 준다
 */
export function ExtractionReview({ file, onSave, onConfirmed }: { file: WorkspaceDocument; onSave: (file: WorkspaceDocument) => Promise<boolean>; onConfirmed?: (values: ExtractedValue[]) => void }) {
  const { retry, saving } = useDocuments()
  const processing = processingOf(file)
  if (processing?.status === 'PROCESSING') return <p role="status" className="flex items-center gap-2 text-[14px] text-muted"><LoaderCircle className="size-4 animate-spin" aria-hidden />자료를 읽는 중입니다. 끝나면 읽은 값을 하나씩 확인합니다.</p>
  // 실패 사유는 여러 가지라 코드별 문구 없이 다시 읽기만 안내한다(11-05 BE1). 단추 이름은 11-09 '다시 처리' → '다시 읽기'(무엇을 다시 하는지 보이게)
  if (processing?.status === 'FAILED') return <div role="alert" className="flex flex-wrap items-center gap-3 text-[14px]"><span className="min-w-0 flex-1"><span className="font-semibold text-hot">자료를 읽지 못했습니다.</span> <span className="text-ink/80">파일은 그대로 있습니다. {canReprocess(file) ? '다시 읽기를 누르면 처음부터 다시 읽습니다.' : '올린 사람이나 기업 관리자가 다시 읽게 할 수 있습니다.'}</span></span>{canReprocess(file) && <Button type="button" variant="line" size="md" onClick={() => void retry(file.id)}><RotateCw className="size-4" />다시 읽기</Button>}</div>
  // 미지원 · 찾은 값 없음: 까닭을 알리고 직접 넣는 곳으로 보낸다(포트폴리오 · 기타는 넣을 칸이 없어 보관만)
  if (processing?.status === 'WAITING' || processing?.status === 'UNSUPPORTED' || processing?.status === 'NO_CANDIDATES') { const direct = directInputAt(processing); return <p className="text-[15px] leading-relaxed">{processingNote(file, processing)}{direct && <> <Link to={direct.to} className="document-confirm-link">{direct.label}</Link></>}</p> }
  // 서버 자료: 찾은 후보(상세 extraction)를 카드로 보고 확인한다(6.13)
  if (file.remote && (processing?.status === 'CANDIDATES_READY' || processing?.status === 'CONFIRMED')) return <CandidateReview remote={file.remote} />
  if (!file.extraction?.values.length) return <label className="flex items-center gap-2 text-sm"><input type="checkbox" className="accent-indigo" disabled={saving} checked={!!file.reviewedAt} onChange={event => void onSave({ ...file, reviewedAt: event.target.checked ? new Date().toISOString() : undefined })} />자동으로 읽을 값이 없는 자료입니다. 내용을 직접 확인했습니다</label>
  return <ValueReview key={file.extraction.id} file={file} onSave={onSave} onConfirmed={onConfirmed} />
}

const DECISIONS: { value: ValueDecision; label: string }[] = [{ value: 'accept', label: '반영' }, { value: 'correct', label: '수정' }, { value: 'reject', label: '제외' }]
function ValueReview({ file, onSave, onConfirmed }: { file: WorkspaceDocument; onSave: (file: WorkspaceDocument) => Promise<boolean>; onConfirmed?: (values: ExtractedValue[]) => void }) {
  const { saving } = useDocuments()
  const extraction = file.extraction!
  const [values, setValues] = useState(extraction.values)
  const confirmed = extraction.status === 'confirmed'
  // 수정은 고친 값이 있어야 정한 것으로 센다
  const decided = (v: ExtractedValue) => !!v.decision && (v.decision !== 'correct' || !!v.corrected?.trim())
  const count = values.filter(decided).length
  const set = (id: string, patch: Partial<ExtractedValue>) => setValues(list => list.map(v => (v.id === id ? { ...v, ...patch } : v)))
  async function store(final: boolean) {
    const next = { ...file, extraction: { ...extraction, values, status: final ? 'confirmed' as const : 'partial' as const }, reviewedAt: final ? new Date().toISOString() : file.reviewedAt }
    if (await onSave(next) && final) onConfirmed?.(values)
  }
  return <section className="rounded-[6px] border border-line" aria-label="읽은 값 확인">
    <header className="flex flex-wrap items-baseline justify-between gap-2 border-b border-line px-4 py-3">
      <p className="text-[15px] font-semibold">{confirmed ? '읽은 값을 확인했습니다' : '확인한 값만 회사 정보에 반영하고 관련 공고를 다시 판정합니다'}</p>
      <span className="text-[13px] tabular-nums text-muted">{values.length}개 중 {count}개 정함</span>
    </header>
    <ul className="divide-y divide-line">{values.map(v => <li key={v.id} className="extract-row px-4 py-3">
      <div className="min-w-0">
        <p className="text-[13px] text-muted">{v.label}</p>
        <p className={`text-[15px] font-semibold ${v.decision === 'reject' ? 'text-faint line-through' : ''}`}>{v.decision === 'correct' && v.corrected ? <>{v.corrected} <span className="text-[13px] font-normal text-faint line-through">{v.value}</span></> : v.value}</p>
        <p className="text-[12px] text-faint">원문 {v.evidence}</p>
      </div>
      {confirmed ? <span className="text-[13px] font-semibold text-muted">{DECISIONS.find(d => d.value === v.decision)?.label}</span> : <div className="extract-choice" role="group" aria-label={`${v.label} 처리`}>{DECISIONS.map(d => <button key={d.value} type="button" aria-pressed={v.decision === d.value} onClick={() => set(v.id, { decision: d.value, corrected: d.value === 'correct' ? v.corrected ?? v.value : undefined })}>{d.label}</button>)}</div>}
      {!confirmed && v.decision === 'correct' && <input autoFocus className={`${input} extract-input h-10 text-[15px]`} aria-label={`${v.label} 고친 값`} value={v.corrected ?? ''} onChange={event => set(v.id, { corrected: event.target.value })} />}
    </li>)}</ul>
    {!confirmed && <footer className="flex flex-wrap items-center justify-end gap-2 border-t border-line px-4 py-3">
      <span className="mr-auto text-[13px] text-muted">{count < values.length ? `${values.length - count}개가 남았습니다. 정한 것만 먼저 저장할 수 있습니다.` : '모두 정했습니다.'}</span>
      <Button type="button" variant="line" size="md" disabled={saving || count === 0 || count === values.length} onClick={() => void store(false)}>정한 것만 저장</Button>
      <Button type="button" variant="fill" size="md" className="document-upload-btn" disabled={saving || count < values.length} onClick={() => void store(true)}>확인 완료</Button>
    </footer>}
  </section>
}

/**
 * 서버에 올린 자료의 원본 보기(API 6.12A): 내용을 받아 새 탭에 띄운다(다운로드는 제공하지 않는다).
 * 원본(PDF · 이미지)과 PDF로 바꾼 HWPX · DOCX(CONVERSION_READY, 182)는 단추를 살리고, 변환 중 · 실패 · 미지원은 이유를 글로.
 * 변환 실패는 [다시 읽기](같은 다시 처리 API)로 다시 바꾼다(AI 처리는 끝났어도 된다)
 */
function OriginalButton({ fileId, remote }: { fileId: string; remote: NonNullable<WorkspaceDocument['remote']> }) {
  const { files, retry } = useDocuments()
  const original = useOriginal()
  const note = VIEW_NOTE[remote.viewStatus as ViewStatus] ?? VIEW_NOTE.NOT_SUPPORTED
  if (remote.viewStatus === 'CONVERSION_FAILED') return <span className="text-[13px] text-muted">{note} <button type="button" className="font-semibold text-indigo underline underline-offset-2" onClick={() => void retry(fileId)}>다시 읽기</button></span>
  if (!canViewOriginal(remote.viewStatus)) return <span className="text-[13px] text-muted">{note}</span>
  const file = files.find(f => f.id === fileId)
  const opening = original.opening === fileId
  const open = () => file && original.open(file)
  return <span className="inline-flex flex-col items-start gap-0.5"><button type="button" className={btn.text} disabled={opening} onClick={() => void open()}><FileText className="mr-1 inline size-4" />{opening ? '여는 중' : '원본 보기'}</button>{remote.viewWarning && <span className="text-[12px] text-faint">{remote.viewWarning}</span>}</span>
}

/** 올린 자료 보기: API에 수정 · 내려받기가 없어 이름과 종류는 보기만 하고, 읽은 값 확인(6.13)과 삭제만 한다 */
function DocumentInfo({ file, onClose, onDelete }: { file: WorkspaceDocument; onClose: () => void; onDelete: () => void }) {
  const { files, save } = useDocuments()
  // 처리 상태와 읽은 값은 창을 연 뒤에도 바뀐다(처리 끝 · 일부 저장). 늘 자료함의 최신 값을 쓴다
  const live = files.find(f => f.id === file.id) ?? file
  return <Modal title="자료 정보" onClose={onClose}>
    <div className="modal-scroll space-y-5 px-5 py-5">
      <div><p className="break-words text-[16px] font-semibold">{shownName(live.name)}</p><p className="mt-1 text-[13px] text-muted">{kindLabel(live.kind)} · {fileMeta(live)}</p></div>
      {(() => {
        // 확인할 탭이 있는 자료는 여기서 확인하지 않고 그 탭으로 보낸다(확인은 한 곳에서만)
        const at = !live.reviewedAt && live.processing !== 'processing' && live.processing !== 'failed' && live.extraction?.values.length ? confirmAt(live, files.filter(f => f.draftText === undefined)) : undefined
        return at ? <p className="text-[15px]">찾은 값은 회사 정보에서 확인합니다. <Link to={at.to} className="document-confirm-link">{at.label}</Link></p> : <ExtractionReview file={live} onSave={next => save([next])} />
      })()}
      {/* 이 자료로 지금 회사 정보에 들어가 있는 항목(11-10). 확인 전 자료는 비어 있어 줄을 두지 않는다 */}
      {!!live.remote?.appliedItems?.length && <div>
        <p className="text-[13px] font-semibold text-muted">회사 정보에 반영된 항목 {live.remote.appliedItems.length}개</p>
        <ul className="mt-1 text-[15px]">{live.remote.appliedItems.map(i => <li key={i.itemId}>{i.field === 'project' ? '실적' : i.field === 'certifications' ? '인증' : '회사 정보'} · {i.label ?? '이름 없음'}</li>)}</ul>
        {!!live.remote.editedItemCount && <p className="mt-1 text-[13px] text-muted">이 자료에서 나왔지만 직접 고친 항목 {live.remote.editedItemCount}개는 따로 남아 있습니다</p>}
      </div>}
    </div>
    <footer className="modal-actions flex flex-wrap items-center justify-between gap-3 border-t border-line bg-white px-5 py-4">
      {/* 서버 자료: 원본 보기(6.12A)와 삭제(6.12B, 11-06) */}
      <span className="flex flex-wrap items-center gap-3">{live.remote && <OriginalButton fileId={live.id} remote={live.remote} />}<button type="button" className={`${btn.text} text-hot`} onClick={onDelete}><Trash2 className="mr-1 inline size-4" />자료 삭제</button></span>
      {/* 11-09: 닫기 단추는 뺐다(창 위 X와 같은 일) */}
    </footer>
  </Modal>
}

/** 준비 메모 편집: 앱 안 메모라 이름과 내용을 고치고 .md로 내려받을 수 있다 */
function MemoEditor({ file, onClose, onSave, saving }: { file: WorkspaceDocument; onClose: () => void; onSave: (file: WorkspaceDocument) => Promise<void>; saving: boolean }) {
  const { error } = useDocuments()
  const [edited, setEdited] = useState(file), [issue, setIssue] = useState('')
  return <Modal title="공고 준비 메모 편집" onClose={onClose}><form onSubmit={event => { event.preventDefault(); if (!edited.name.trim()) { setIssue('메모 이름을 입력해 주십시오.'); return } void onSave({ ...edited, name: edited.name.trim(), updatedAt: new Date().toISOString(), file: new Blob([edited.draftText ?? ''], { type: 'text/markdown;charset=utf-8' }) }) }}>
    <div className="modal-scroll space-y-5 px-5 py-5">
      <label htmlFor="draft-content" className="block text-sm font-semibold">준비 메모 내용</label><textarea id="draft-content" className="form-textarea min-h-80 text-[15px] leading-relaxed" value={edited.draftText} maxLength={50000} onChange={event => setEdited({ ...edited, draftText: event.target.value })} /><p className="text-sm text-muted">앱 안에서만 편집하는 메모입니다. 제출 문서는 공식 양식에 맞춰 작성해야 합니다.</p>
      <label className="block text-sm font-semibold">메모 이름<input className={`${input} mt-2`} required maxLength={180} value={edited.name} onChange={event => setEdited({ ...edited, name: event.target.value })} /></label>
      {(issue || error) && <p role="alert" className="text-sm text-hot">{issue || error}</p>}
    </div><footer className="modal-actions flex flex-wrap items-center justify-between gap-3 border-t border-line bg-white px-5 py-4"><button type="button" className={btn.text} onClick={() => downloadMemo(edited)}><Download className="mr-1 inline size-4" />준비 메모 다운로드</button><div className="flex gap-2"><Button type="button" variant="line" size="md" onClick={onClose}>취소</Button><Button type="submit" variant="fill" size="md" className="document-upload-btn" disabled={saving}>{saving ? '저장 중' : '저장'}</Button></div></footer>
  </form></Modal>
}
