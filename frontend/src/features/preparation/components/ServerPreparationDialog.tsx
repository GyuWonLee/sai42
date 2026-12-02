import { useCallback, useEffect, useId, useMemo, useRef, useState, type ReactNode } from 'react'
import { ArrowUpRight, ChevronDown, MoreHorizontal, Paperclip, UserRound, X } from 'lucide-react'
import { DatePicker } from '../../../shared/ui/DatePicker'
import { useStore } from '../../../app/store'
import { Link } from '../../../shared/motion/NavigationMotion'
import Modal from '../../../shared/ui/Modal'
import { Button, buttonClass } from '../../../shared/ui/Button'
import { CheckBox, Field } from '../../../shared/ui/Field'
import { InfoGroup } from '../../../shared/ui/Section'
import { input } from '../../../shared/ui/controlStyles'
import ApiProblem from '../../../shared/ui/ApiProblem'
import { ApiError } from '../../../shared/api/httpClient'
import { showToast } from '../../../shared/ui/Toast'
import { formatNoticeDate, noticeDeadlineLabel } from '../../notices/api/noticeApi'
import { preparationApi, type CompanyDocument, type ItemChanged, type ItemInput, type PreparationDetail, type PreparationItem, type PreparationSummary } from '../api/preparationApi'
import { PREPARATION_STATUS_LABEL, requirementLabel, canSetNotApplicable, itemDeadlineInput, itemDeadlineInstant } from '../lib/serverPreparation'
import { useServerPreparation } from '../model/ServerPreparationProvider'
import { useMemberDirectory, type MemberDirectory } from '../model/useMemberDirectory'
import { preparationAssignee } from '../lib/preparationAssignee'
import PreparationDocumentStatus from './PreparationDocumentStatus'
import PreparationAssignee from './PreparationAssignee'
import PreparationDocumentPicker from './PreparationDocumentPicker'
import { linkSelectedDocuments, pendingDocumentSelections, type DocumentSelection, type DocumentLinkBatch } from '../lib/documentLinks'

type MutationResult = ItemChanged | PreparationSummary | { preparation: PreparationSummary } | unknown[]
type Run = (action: () => Promise<MutationResult>) => Promise<boolean>

export default function ServerPreparationDialog({ preparationId, onClose }: { preparationId: string; onClose: () => void }) {
  const { user } = useStore()
  const { companyId, changed, removed, enabled } = useServerPreparation()
  const directory = useMemberDirectory(companyId, user?.id, enabled)
  const [detail, setDetail] = useState<PreparationDetail | null>(null)
  const [documents, setDocuments] = useState<CompanyDocument[]>([])
  const documentNames = useMemo(() => new Map(documents.map(document => [document.documentId, document.displayName || document.originalName])), [documents])
  const [documentError, setDocumentError] = useState<Error | null>(null)
  const [documentsLoaded, setDocumentsLoaded] = useState(false)
  const [error, setError] = useState<Error | null>(null)
  const [loading, setLoading] = useState(true)
  const [busy, setBusy] = useState(false)
  const [reviewed, setReviewed] = useState(false)
  const [confirmation, setConfirmation] = useState<'stop' | 'delete' | null>(null)
  const [showDocumentPicker, setShowDocumentPicker] = useState(false)
  const [managingItems, setManagingItems] = useState(false)
  // 담당자로 고를 같은 기업 회원(6.8B). 못 받으면 빈 목록 → '내가 담당'만
  const lock = useRef(false)
  const mounted = useRef(true)
  useEffect(() => { mounted.current = true; return () => { mounted.current = false } }, [])

  const load = useCallback(async (signal?: AbortSignal) => {
    setLoading(true)
    try { const data = await preparationApi.detail(companyId, preparationId, signal); if (mounted.current && !signal?.aborted) { setDetail(data); setReviewed(false) } }
    catch (cause) { if (mounted.current && !signal?.aborted) setError(cause instanceof Error ? cause : new Error('준비 내용을 불러오지 못했습니다.')) }
    finally { if (mounted.current && !signal?.aborted) setLoading(false) }
  }, [companyId, preparationId])
  const loadDocuments = useCallback(async (signal?: AbortSignal) => {
    setDocumentError(null)
    try { const data = await preparationApi.documents(companyId, signal); if (mounted.current && !signal?.aborted) { setDocuments(data); setDocumentsLoaded(true) } }
    catch (cause) { if (mounted.current && !signal?.aborted) setDocumentError(cause instanceof Error ? cause : new Error('보관 자료를 불러오지 못했습니다.')) }
  }, [companyId])
  useEffect(() => {
    const controller = new AbortController()
    void load(controller.signal); void loadDocuments(controller.signal)
    return () => controller.abort()
  }, [load, loadDocuments])

  const run: Run = async action => {
    if (lock.current) return false
    lock.current = true; setBusy(true); setError(null)
    try {
      const result = await action()
      const summary = Array.isArray(result) ? undefined : 'preparation' in result ? result.preparation : result
      changed(summary)
      if (!mounted.current) return false
      if (summary) setDetail(previous => previous ? { ...previous, preparation: summary, items: !Array.isArray(result) && 'item' in result ? previous.items.some(i => i.itemId === result.item.itemId) ? previous.items.map(i => i.itemId === result.item.itemId ? result.item : i) : [...previous.items, result.item] : previous.items } : previous)
      await load()
      return true
    } catch (cause) {
      if (!mounted.current) return false
      setError(cause instanceof Error ? cause : new Error('변경하지 못했습니다.'))
      if (cause instanceof ApiError && cause.status === 412) { await load(); changed() }
      return false
    } finally { lock.current = false; if (mounted.current) setBusy(false) }
  }
  const summary = detail?.preparation
  const editableItems = detail?.items.filter(item => item.creationSource === 'USER') ?? []
  const stopped = summary?.status === 'STOPPED'
  const canManage = !!user && (user.role === '관리자' || user.id === summary?.startedByUserId)
  const disabled = busy || loading || stopped
  async function deletePreparation() {
    if (lock.current || !canManage) return
    lock.current = true
    setBusy(true)
    setError(null)
    try {
      const result = await preparationApi.remove(companyId, preparationId)
      removed(result.preparationId)
      if (mounted.current) { onClose(); showToast('참여 준비를 삭제했습니다.') }
    } catch (cause) {
      if (cause instanceof ApiError && cause.code === 'RESOURCE_NOT_FOUND' && cause.status === 404) {
        removed(preparationId)
        if (mounted.current) { onClose(); showToast('이미 삭제된 참여 준비입니다.') }
      } else if (mounted.current) {
        setError(cause instanceof Error ? cause : new Error('참여 준비를 삭제하지 못했습니다.'))
      }
    } finally {
      lock.current = false
      if (mounted.current) setBusy(false)
    }
  }
  async function connectSelected(selected: DocumentSelection[]): Promise<DocumentLinkBatch | null> {
    if (lock.current || !detail || disabled) return null
    lock.current = true; setBusy(true); setError(null)
    try {
      const batch = await linkSelectedDocuments(pendingDocumentSelections(detail.items, selected), choice => preparationApi.link(companyId, preparationId, choice.itemId, choice.documentId, true))
      const changes = batch.linked.map(link => link.change)
      changed(changes.at(-1)?.preparation)
      if (!mounted.current) return batch
      // Apply each successful response before refreshing; failed pairs remain selected in the picker.
      if (changes.length > 0) {
        setDetail(previous => previous ? changes.reduce((value, change) => ({ ...value, preparation: change.preparation, items: value.items.map(item => item.itemId === change.item.itemId ? change.item : item) }), previous) : previous)
        showToast(`${changes.length}개 자료를 연결했습니다.`)
      }
      await load()
      return batch
    } catch (cause) {
      if (mounted.current) setError(cause instanceof Error ? cause : new Error('자료를 연결하지 못했습니다.'))
      return null
    } finally { lock.current = false; if (mounted.current) setBusy(false) }
  }
  return <Modal title="참여 준비" onClose={onClose}>
    <div className="modal-scroll be2-dialog-body" aria-busy={busy || loading}>
      <ApiProblem error={error} fallbackMessage="준비 내용을 처리하지 못했습니다. 다시 불러온 뒤 시도해 주세요." retry={() => { setError(null); void load() }} />
      {loading && !detail && <p role="status">준비 내용을 불러오는 중</p>}
      {detail && summary && <>
        <div className="be2-preparation-heading">
          <div className="min-w-0">
            <h3>{summary.title || '공고명 확인 필요'}</h3>
            {!showDocumentPicker && <div className="be2-preparation-meta">
              <p>{noticeDeadlineLabel(summary.representativeDeadline)}{summary.representativeDeadline?.provisional && '(잠정)'} {formatNoticeDate(summary.representativeDeadline?.at ?? null)}{summary.corrected && ' · 정정 공고'}</p>
              {summary.status !== 'IN_PROGRESS' && <span className="be2-preparation-state">{PREPARATION_STATUS_LABEL[summary.status]}</span>}
              {summary.reconfirmationCount > 0 && <span className="be2-preparation-warning">정정 재확인 {summary.reconfirmationCount}건</span>}
            </div>}
          </div>
          <div className="be2-preparation-actions">
            <Link className={buttonClass('line', 'sm')} to={`/notices/${encodeURIComponent(summary.announcementId)}`} onClick={onClose}>공고 보기<ArrowUpRight size={14} aria-hidden /></Link>
            {!showDocumentPicker && (stopped || canManage) && <PreparationMoreMenu
              stopped={stopped} disabled={busy || loading}
              showDelete={canManage} onDelete={() => setConfirmation('delete')}
              resumeDisabled={summary.noticeCancelled || summary.noticeStatus === 'CANCELLED'}
              onStop={() => setConfirmation('stop')} onResume={() => { setConfirmation(null); void run(() => preparationApi.resume(companyId, preparationId)) }}
            />}
          </div>
        </div>
        {showDocumentPicker ? <div className="be2-panel be2-picker-panel"><PreparationDocumentPicker items={detail.items} documents={documents} loaded={documentsLoaded} error={documentError} disabled={!!disabled} hasDeadline={!!summary.representativeDeadline?.at} reload={() => void loadDocuments()}
          libraryLink={<Link className={buttonClass('line', 'sm')} to="/documents" onClick={onClose}>자료함 열기</Link>}
          suggest={() => run(() => preparationApi.suggest(companyId, preparationId))} apply={connectSelected}
          unlink={(itemId, documentId) => run(() => preparationApi.link(companyId, preparationId, itemId, documentId, false))}
          onBack={() => setShowDocumentPicker(false)} /></div> : <>
          {confirmation === 'stop' && !stopped && <div className="be2-stop-confirm"><p>준비를 중단할까요? 기존 항목은 보관됩니다.</p><div><Button size="sm" autoFocus disabled={busy} onClick={async () => { if (await run(() => preparationApi.stop(companyId, preparationId))) setConfirmation(null) }}>중단 확인</Button><Button size="sm" disabled={busy} onClick={() => setConfirmation(null)}>취소</Button></div></div>}
          {confirmation === 'delete' && canManage && <div className="be2-stop-confirm">
            <p><strong>팀 전체의 참여 준비를 삭제할까요?</strong></p>
            <p>체크리스트와 자료 연결, 준비 이력이 함께 삭제되며 복구할 수 없습니다. 개인 저장 공고, 공고 메모와 자료함 파일은 유지됩니다.</p>
            <div><Button size="sm" autoFocus disabled={busy} onClick={() => setConfirmation(null)}>취소</Button>
              <Button size="sm" disabled={busy || loading} onClick={() => void deletePreparation()}>삭제 확인</Button></div>
          </div>}
          <div className="company-groups be2-preparation-groups">
            <InfoGroup title="준비 서류" desc={`필수 ${summary.requiredCount}개 중 ${summary.completedRequiredCount}개 완료`}
              aside={<Button size="sm" disabled={busy || loading} onClick={() => setShowDocumentPicker(true)}><Paperclip size={14} aria-hidden />자료 연결</Button>}>
              {(detail.requirementSource !== 'EXTRACTED' || managingItems || (!stopped && editableItems.length > 0)) && <div className="be2-checklist-heading">
                <div>
                  {detail.requirementSource === 'NOT_EXTRACTED' && <p className="be2-checklist-note">제출 서류 원문 확인 필요</p>}
                  {detail.requirementSource === 'NONE_FOUND' && <p className="be2-checklist-note">공고에서 확인된 별도 제출 서류 없음</p>}
                </div>
                {(managingItems || (!stopped && editableItems.length > 0)) && <Button size="sm" disabled={busy || loading} aria-expanded={managingItems} onClick={() => setManagingItems(value => !value)}>{managingItems ? '관리 닫기' : '항목 관리'}</Button>}
              </div>}
              {managingItems ? <PreparationItemManager items={editableItems} disabled={!!disabled}
                update={(item, body) => run(() => preparationApi.updateItem(companyId, preparationId, item.itemId, { ...body, version: item.version }))}
                remove={item => run(() => preparationApi.deleteItem(companyId, preparationId, item.itemId))}
              /> : <ul className="be2-checklist">{detail.items.map(item => <PreparationItemRow key={item.itemId} item={item} summary={summary} companyId={companyId} documentNames={documentNames} directory={directory} disabled={!!disabled} run={run} userId={user!.id} />)}</ul>}
              {detail.items.length === 0 && detail.requirementSource === 'EXTRACTED' && <p className="be2-muted">등록된 준비 항목이 없습니다.</p>}
              {!stopped && !managingItems && <details className="be2-add-item"><summary className="fold-summary text-sm font-semibold">준비 항목 추가<ChevronDown className="size-4" aria-hidden /></summary><ItemForm disabled={!!disabled} submit={body => run(() => preparationApi.addItem(companyId, preparationId, body))} /></details>}
            </InfoGroup>
            <InfoGroup title="제출 항목 확인">
              <p className="be2-muted">{summary.checklistVerificationStatus === 'VERIFIED' ? '제출 항목 확인 완료' : summary.checklistVerificationStatus === 'RECONFIRMATION_REQUIRED' ? '공고 또는 항목이 바뀌었습니다. 원문과 다시 대조하세요.' : '제출할 항목을 원문과 대조하세요.'}</p>
              {summary.checklistVerificationStatus !== 'VERIFIED' && <div className="be2-verification">
                <PreparationCheck checked={reviewed} disabled={!!disabled} onChange={setReviewed}>{summary.requiredCount === 0 ? '미확정 항목을 포함해 원문을 대조했고, 필수 제출 항목이 없음을 확인했습니다.' : '제출 항목과 조건을 원문에 대조해 확인했습니다.'}</PreparationCheck>
                <Button variant="fill" disabled={!!disabled || !reviewed} onClick={() => void run(() => preparationApi.verify(companyId, summary, summary.requiredCount === 0))}>제출 항목 확인 완료</Button>
              </div>}
            </InfoGroup>
          </div>
        </>}
      </>}
    </div>
  </Modal>
}

function PreparationMoreMenu({ stopped, disabled, showDelete, resumeDisabled, onStop, onResume, onDelete }: { stopped: boolean; disabled: boolean; showDelete: boolean; resumeDisabled: boolean; onStop: () => void; onResume: () => void; onDelete: () => void }) {
  const [open, setOpen] = useState(false)
  const ref = useRef<HTMLDivElement>(null)
  const trigger = useRef<HTMLButtonElement>(null)
  const id = useId()
  useEffect(() => {
    if (!open) return
    const outside = (event: Event) => { if (!ref.current?.contains(event.target as Node)) setOpen(false) }
    document.addEventListener('pointerdown', outside)
    document.addEventListener('focusin', outside)
    return () => { document.removeEventListener('pointerdown', outside); document.removeEventListener('focusin', outside) }
  }, [open])
  return <div className="be2-preparation-more" ref={ref} onKeyDown={event => {
    if (event.key === 'Escape' && open) { event.preventDefault(); event.stopPropagation(); setOpen(false); trigger.current?.focus() }
  }}>
    <button ref={trigger} type="button" className="be2-more-trigger" aria-label="참여 준비 더보기" aria-expanded={open} aria-controls={id} disabled={disabled} onClick={() => setOpen(value => !value)}><MoreHorizontal size={20} aria-hidden /></button>
    {open && <div id={id} role="group" aria-label="준비 관리" className="be2-preparation-menu">
      <button type="button" disabled={disabled || (stopped && resumeDisabled)} onClick={() => { setOpen(false); trigger.current?.focus(); if (stopped) onResume(); else onStop() }}>{stopped ? '준비 재개' : '준비 중단'}</button>
      {showDelete && <button type="button" disabled={disabled} onClick={() => { setOpen(false); trigger.current?.focus(); onDelete() }}>참여 준비 삭제</button>}
    </div>}
  </div>
}

function PreparationCheck({ checked, disabled, onChange, children }: { checked: boolean; disabled: boolean; onChange: (checked: boolean) => void; children: ReactNode }) {
  return <label className="be2-check">
    <input className="sr-only" type="checkbox" checked={checked} disabled={disabled} onChange={event => onChange(event.target.checked)} />
    <CheckBox on={checked} />
    <span>{children}</span>
  </label>
}

function PreparationItemRow({ item, summary, companyId, documentNames, directory, disabled, run, userId }: { item: PreparationItem; summary: PreparationSummary; companyId: string; documentNames: ReadonlyMap<string, string>; directory: MemberDirectory; disabled: boolean; run: Run; userId: string }) {
  const [assigneeOpen, setAssigneeOpen] = useState(false)
  const assigneePanel = useRef<HTMLDivElement>(null)
  const requirement = requirementLabel(item)
  const pending = item.status === 'RECONFIRMATION_REQUIRED'
  const connected = item.documents.filter(document => document.linkStatus === 'CONFIRMED')
  const proposed = item.notApplicable ? [] : item.documents.filter(link => link.linkStatus === 'PROPOSED' && documentNames.has(link.documentId))
  const id = `prep-check-${item.itemId}`
  const assignee = preparationAssignee(item, directory.members, userId)
  const update = (body: Parameters<typeof preparationApi.updateItem>[3]) => run(() => preparationApi.updateItem(companyId, summary.preparationId, item.itemId, body))
  return <li className="be2-item">
    <div className="be2-item-head">
      <PreparationCheck checked={item.checked && !pending && !item.notApplicable} disabled={disabled || pending} onChange={checked => void update({ checked, version: item.version })}>
        {item.title}{' '}<small className="be2-requirement" data-warning={requirement.unconfirmed}>{requirement.label}</small>
      </PreparationCheck>
      {canSetNotApplicable(item) && <Button size="sm" disabled={disabled} onClick={() => void update({ notApplicable: !item.notApplicable, version: item.version })}>{item.notApplicable ? '해당 없음 해제' : '해당 없음'}</Button>}
    </div>
    <div className="be2-item-tools">
      {item.dueAt && <span>기한 <time dateTime={item.dueAt}>{formatNoticeDate(item.dueAt)}</time></span>}
      <button type="button" aria-label={`${item.title} 담당자 설정: ${assignee.label}`} aria-haspopup="dialog" popoverTarget={`${id}-assignee`}><UserRound size={14} aria-hidden />{assignee.label}<ChevronDown size={12} aria-hidden /></button>
      {assignee.departed && <span>이전 담당자: {assignee.name} · 재지정 필요</span>}
    </div>
    <div ref={assigneePanel} id={`${id}-assignee`} popover="auto" role={assigneeOpen ? 'dialog' : undefined} aria-label={`${item.title} 담당자 설정`} className="be2-assignee-popover" onToggle={event => setAssigneeOpen(event.newState === 'open')}>
      <button type="button" className="be2-assignee-close" aria-label="담당자 선택 닫기" popoverTarget={`${id}-assignee`} popoverTargetAction="hide"><X size={16} aria-hidden /></button>
      {assigneeOpen && <PreparationAssignee item={item} userId={userId} directory={directory} disabled={disabled} update={async body => {
        const saved = await update(body)
        if (saved) assigneePanel.current?.hidePopover()
        return saved
      }} />}
    </div>
    {item.requiredCondition && <p className="be2-muted mt-2">조건: {item.requiredCondition}</p>}
    {item.description && !item.defaultItem && <p className="be2-muted mt-2">{item.description}</p>}
    {pending && <div className="be2-inline"><span className="be2-preparation-warning">정정 내용 재확인 필요</span><Button size="sm" disabled={disabled} onClick={() => void run(() => preparationApi.reconfirm(companyId, summary.preparationId, item, summary, true))}>원문 확인 · 준비됨</Button><Button size="sm" disabled={disabled} onClick={() => void run(() => preparationApi.reconfirm(companyId, summary.preparationId, item, summary, false))}>원문 확인 · 준비 전</Button></div>}
    {connected.length > 0 && <ul className="be2-item-files">{connected.map(link => <li key={link.documentId}><Paperclip size={14} aria-hidden /><div><span>{documentNames.get(link.documentId) || '연결된 자료'}</span><PreparationDocumentStatus document={link} hasDeadline={!!summary.representativeDeadline?.at} compact /></div></li>)}</ul>}
    {proposed.length > 0 && <ul className="be2-item-files" aria-label={`${item.title} 추천 자료`}>{proposed.map(link =>
      <li key={link.documentId}><div><span className="be2-picker-recommendation">추천</span>{documentNames.get(link.documentId) || '추천 자료'}</div></li>
    )}</ul>}
  </li>
}

function PreparationItemManager({ items, disabled, update, remove }: {
  items: PreparationItem[]
  disabled: boolean
  update: (item: PreparationItem, body: ItemInput) => Promise<boolean>
  remove: (item: PreparationItem) => Promise<boolean>
}) {
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [action, setAction] = useState<'edit' | 'delete' | null>(null)
  const selectionName = useId()
  const hint = useRef<HTMLParagraphElement>(null)
  const selected = items.find(item => item.itemId === selectedId)
  const actionOpen = !!selected && !!action
  function closeAction() {
    setAction(null)
    hint.current?.focus()
  }
  return <div className="be2-item-manager">
    <div className="be2-item-management-actions">
      <p ref={hint} tabIndex={-1} className="be2-muted">{items.length ? '수정·삭제할 항목을 선택하세요.' : '직접 추가한 항목이 없습니다.'}</p>
      <div>
        <Button size="sm" disabled={disabled || !selected || actionOpen} onClick={() => setAction('edit')}>내용 수정</Button>
        <Button size="sm" disabled={disabled || !selected || actionOpen} onClick={() => setAction('delete')}>항목 삭제</Button>
      </div>
    </div>
    <fieldset className="be2-managed-items" disabled={disabled || actionOpen}>
      <legend className="sr-only">관리할 준비 항목</legend>
      {items.map(item => <label key={item.itemId} className="be2-managed-item" data-selected={selectedId === item.itemId}>
        <input type="radio" name={selectionName} value={item.itemId} checked={selectedId === item.itemId} onChange={() => { setSelectedId(item.itemId); setAction(null) }} />
        <span>{item.title}</span><small className="be2-requirement">{requirementLabel(item).label}</small>
      </label>)}
    </fieldset>
    {selected && action === 'edit' && <ItemForm key={`${selected.itemId}-${selected.version}`} item={selected} disabled={disabled} onCancel={closeAction} submit={async body => {
      const saved = await update(selected, body)
      if (saved) { closeAction(); showToast('항목을 수정했습니다.') }
      return saved
    }} />}
    {selected && action === 'delete' && <div className="be2-item-delete-confirm" role="group" aria-label="항목 삭제 확인">
      <p><strong>{selected.title}</strong> 항목을 삭제할까요?</p>
      {selected.documents.length > 0 && <p className="be2-muted">이 항목의 자료 연결이 해제됩니다. 파일은 자료함에 보관됩니다.</p>}
      <div className="be2-inline">
        <Button size="sm" autoFocus disabled={disabled} onClick={closeAction}>취소</Button>
        <Button size="sm" disabled={disabled} onClick={async () => {
          if (await remove(selected)) {
            setSelectedId(null); setAction(null); hint.current?.focus(); showToast('항목을 삭제했습니다.')
          }
        }}>삭제 확인</Button>
      </div>
    </div>}
  </div>
}

function ItemForm({ item, disabled, submit, onCancel }: { item?: PreparationItem; disabled: boolean; submit: (body: ItemInput) => Promise<boolean>; onCancel?: () => void }) {
  const [title, setTitle] = useState(item?.title ?? '')
  const [description, setDescription] = useState(item?.description ?? '')
  const [required, setRequired] = useState(item?.required ?? true)
  const [dueAt, setDueAt] = useState(() => itemDeadlineInput(item?.dueAt))
  return <form className="be2-form" onSubmit={async event => { event.preventDefault(); if (await submit({ title: title.trim(), description: description.trim(), required, dueAt: itemDeadlineInstant(dueAt) })) { if (!item) { setTitle(''); setDescription(''); setRequired(true); setDueAt('') } } }}>
    <Field label="항목 이름"><input className={input} autoFocus={!!item} required maxLength={200} value={title} disabled={disabled} onChange={event => setTitle(event.target.value)} /></Field>
    <Field label="설명"><textarea className="form-textarea w-full" rows={2} maxLength={2000} value={description} disabled={disabled} onChange={event => setDescription(event.target.value)} /></Field>
    <div className="be2-form-field"><span aria-hidden>항목 기한 · 한국 시간</span><DatePicker withTime label="항목 기한" value={dueAt} required={!!item?.dueAt} disabled={disabled} onChange={setDueAt} /></div>
    <PreparationCheck checked={required} disabled={disabled} onChange={setRequired}>필수 항목</PreparationCheck>
    <div className="be2-form-actions">
      {onCancel && <Button size="sm" disabled={disabled} onClick={onCancel}>취소</Button>}
      <Button type="submit" variant="fill" size="sm" disabled={disabled || !title.trim()}>{item ? '변경 저장' : '항목 추가'}</Button>
    </div>
  </form>
}
