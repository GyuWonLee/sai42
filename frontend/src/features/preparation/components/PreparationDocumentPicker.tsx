import { Dropdown } from '../../../shared/ui/Dropdown'
import { useRef, useState, type ReactNode } from 'react'
import { ArrowLeft, Paperclip, Search, X } from 'lucide-react'
import ApiProblem from '../../../shared/ui/ApiProblem'
import { Button } from '../../../shared/ui/Button'
import type { CompanyDocument, PreparationItem } from '../api/preparationApi'
import { documentSelectionKey, pendingDocumentSelections, type DocumentLinkBatch, type DocumentSelection } from '../lib/documentLinks'
import { requirementLabel } from '../lib/serverPreparation'
import PreparationDocumentStatus from './PreparationDocumentStatus'

type Props = {
  items: PreparationItem[]
  documents: CompanyDocument[]
  loaded: boolean
  error: Error | null
  disabled: boolean
  hasDeadline: boolean
  libraryLink: ReactNode
  reload: () => void
  suggest: () => Promise<boolean>
  apply: (selected: DocumentSelection[]) => Promise<DocumentLinkBatch | null>
  unlink: (itemId: string, documentId: string) => Promise<boolean>
  onBack: () => void
}

export default function PreparationDocumentPicker({ items, documents, loaded, error, disabled, hasDeadline, libraryLink, reload, suggest, apply, unlink, onBack }: Props) {
  const [selected, setSelected] = useState<DocumentSelection[]>([])
  const [result, setResult] = useState<DocumentLinkBatch | null>(null)
  const [submitting, setSubmitting] = useState(false)
  const submittingRef = useRef(false)
  const pending = pendingDocumentSelections(items, selected)
  const selectedKeys = new Set(pending.map(documentSelectionKey))
  const byId = new Map(documents.map(document => [document.documentId, document]))
  const locked = disabled || submitting
  const documentName = (id: string) => byId.get(id)?.displayName || byId.get(id)?.originalName || '연결된 자료'
  const choose = (choice: DocumentSelection, enabled: boolean) => {
    setResult(null)
    setSelected(current => enabled ? [...current, choice] : current.filter(existing => documentSelectionKey(existing) !== documentSelectionKey(choice)))
  }
  async function submit() {
    if (submittingRef.current || locked || pending.length === 0) return
    submittingRef.current = true
    setSubmitting(true)
    try {
      const outcome = await apply(pending)
      if (!outcome) return
      setResult(outcome)
      setSelected(outcome.failed.map(({ itemId, documentId }) => ({ itemId, documentId })))
      if (outcome.failed.length === 0) onBack()
    } finally { submittingRef.current = false; setSubmitting(false) }
  }

  return <section className="be2-document-picker" aria-labelledby="preparation-document-picker-title" aria-busy={submitting}>
    <div className="be2-picker-heading">
      <Button size="sm" disabled={submitting} onClick={onBack}><ArrowLeft size={16} aria-hidden />체크리스트로</Button>
      <h4 id="preparation-document-picker-title">자료 연결</h4>
      {loaded && !error && documents.length > 0 && <Button size="sm" disabled={locked} onClick={() => void suggest()}><Search size={14} aria-hidden />추천 자료 찾기</Button>}
    </div>
    <ApiProblem error={error} fallbackMessage="보관 자료를 불러오지 못했습니다. 다시 시도해 주세요." retry={reload} />
    {!loaded && !error && <p className="be2-muted" role="status">보관 자료를 불러오는 중</p>}
    {result && result.failed.length > 0 && <div role="status" className="be2-picker-result"><strong>{result.linked.length > 0 ? `${result.linked.length}개 연결됨 · ` : ''}{result.failed.length}개 확인 필요</strong><ApiProblem error={result.failed[0].error} fallbackMessage="선택된 자료만 다시 연결해 주세요." /></div>}
    {loaded && !error && documents.length === 0 && <div className="be2-picker-empty"><Paperclip size={24} aria-hidden /><p>자료함에 서류를 추가한 뒤 연결할 수 있습니다.</p>{libraryLink}</div>}
    {(documents.length > 0 || items.some(item => item.documents.length > 0)) && <div className="be2-picker-items">
      {items.map(item => {
        const confirmed = item.documents.filter(document => document.linkStatus === 'CONFIRMED')
        const proposed = item.documents.filter(document => document.linkStatus === 'PROPOSED' && byId.has(document.documentId))
        const choices = pending.filter(choice => choice.itemId === item.itemId)
        const available = documents.filter(document => !confirmed.some(link => link.documentId === document.documentId) && !proposed.some(link => link.documentId === document.documentId) && !choices.some(choice => choice.documentId === document.documentId))
        const manuallySelected = choices.filter(choice => !proposed.some(link => link.documentId === choice.documentId))
        const requirement = requirementLabel(item)
        return <section className="be2-picker-item" key={item.itemId} aria-labelledby={`picker-${item.itemId}`}>
          <div className="be2-picker-item-heading"><h5 id={`picker-${item.itemId}`}>{item.title}</h5><span className="be2-tag" data-warning={requirement.unconfirmed}>{requirement.label}</span>{item.requiredCondition && <p>{item.requiredCondition}</p>}</div>
          <div className="be2-picker-choices">
            {confirmed.map(document => <div className="be2-picker-file is-linked" key={document.documentId}><Paperclip size={14} aria-hidden /><div><span>{documentName(document.documentId)}</span><PreparationDocumentStatus document={document} hasDeadline={hasDeadline} compact /></div><button type="button" className="be2-file-remove" aria-label={`${item.title}에서 ${documentName(document.documentId)} 연결 해제`} disabled={locked} onClick={() => void unlink(item.itemId, document.documentId)}><X size={14} aria-hidden /></button></div>)}
            {!item.notApplicable && proposed.map(document => {
              const choice = { itemId: item.itemId, documentId: document.documentId }
              const checked = selectedKeys.has(documentSelectionKey(choice))
              return <div className={`be2-picker-proposal${checked ? ' is-selected' : ''}`} key={document.documentId}><label><input type="checkbox" aria-label={`${item.title}에 ${documentName(document.documentId)} 연결 선택`} checked={checked} disabled={locked || !!error} onChange={event => choose(choice, event.target.checked)} /><span><span className="be2-picker-recommendation">추천</span>{documentName(document.documentId)}<PreparationDocumentStatus document={document} hasDeadline={hasDeadline} compact /></span></label><button type="button" disabled={locked} aria-label={`${item.title}의 ${documentName(document.documentId)} 추천 거절`} onClick={async () => { if (await unlink(item.itemId, document.documentId)) choose(choice, false) }}>거절</button></div>
            })}
            {manuallySelected.map(choice => <div className="be2-picker-file is-selected" key={choice.documentId}><Paperclip size={14} aria-hidden /><span>{documentName(choice.documentId)}</span><small>선택됨</small><button type="button" className="be2-file-remove" aria-label={`${item.title}의 ${documentName(choice.documentId)} 선택 취소`} disabled={locked} onClick={() => choose(choice, false)}><X size={14} aria-hidden /></button></div>)}
            {!item.notApplicable && available.length > 0 && <Dropdown label={`${item.title} 연결 자료 선택`} value="" placeholder={confirmed.length || proposed.length || choices.length ? '다른 자료 선택' : '자료 선택'} disabled={locked || !!error} options={available.map(document => ({ value: document.documentId, label: document.displayName || document.originalName }))} onChange={value => { if (value) choose({ itemId: item.itemId, documentId: value }, true) }} />}
          </div>
        </section>
      })}
    </div>}
    <footer className="be2-picker-footer"><span aria-live="polite">{pending.length > 0 ? `${pending.length}개 선택` : '연결할 자료를 선택해 주세요'}</span><div><Button disabled={submitting} onClick={onBack}>취소</Button><Button variant="fill" disabled={locked || pending.length === 0 || !!error} onClick={() => void submit()}>{submitting ? '연결하는 중' : `선택한 자료${pending.length > 0 ? ` ${pending.length}개` : ''} 연결`}</Button></div></footer>
  </section>
}
