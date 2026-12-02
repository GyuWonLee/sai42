import type { MouseEventHandler } from 'react'
import { useEffect, useRef, useState } from 'react'
import { Link } from '../../../shared/motion/NavigationMotion'
import { listDocumentPage, type DocumentView } from '../../documents/api/documentApi'
import { chatApi, type InformationDocumentStatus } from '../api/chatApi'
import { documentNeedsRefresh, informationStatusLabel } from '../lib/chatInformation'

export function ChatDocumentPicker({ companyId, value, onChange, disabled, onLeave }: { companyId: string; value: string; onChange: (id: string) => void; disabled: boolean; onLeave: MouseEventHandler<HTMLAnchorElement> }) {
  const [items, setItems] = useState<DocumentView[]>([])
  const [cursor, setCursor] = useState<string | null>(null)
  const [loading, setLoading] = useState(false)
  const [loaded, setLoaded] = useState(false)
  const [error, setError] = useState('')
  const active = useRef<AbortController | null>(null)
  const load = async (more = false) => {
    if (active.current) return
    const controller = new AbortController(); active.current = controller
    setLoading(true); setError('')
    try {
      const page = await listDocumentPage(companyId, more ? cursor : null, controller.signal)
      if (controller.signal.aborted) return
      if (page.hasNext && (!page.nextCursor || more && page.nextCursor === cursor)) throw new Error('Invalid cursor')
      setItems(previous => [...(more ? previous : []), ...page.items].filter((item, index, all) => all.findIndex(other => other.documentId === item.documentId) === index))
      setCursor(page.hasNext ? page.nextCursor : null); setLoaded(true)
    } catch { if (!controller.signal.aborted) setError('자료 목록을 불러오지 못했습니다. 다시 확인해 주세요.') }
    finally { if (active.current === controller) active.current = null; if (!controller.signal.aborted) setLoading(false) }
  }
  useEffect(() => () => { active.current?.abort() }, [])
  return <div className="assistant-info-documents">
    <p>자료 연결 후 추출값을 확인해야 회사 정보에 반영됩니다.</p>
    {!loaded && <button type="button" disabled={loading || disabled} onClick={() => void load()}>자료 목록 불러오기</button>}
    {loaded && <label>연결할 자료<select value={value} onChange={event => onChange(event.target.value)} disabled={disabled || loading}><option value="">자료 선택</option>{items.map(item => <option key={item.documentId} value={item.documentId}>{item.displayName || item.originalName}{item.adminChangeReviewPending ? ' · 재확인 대기' : ''}</option>)}</select></label>}
    {loaded && !items.length && <p>등록된 자료가 없습니다.</p>}
    {cursor && <button type="button" disabled={loading || disabled} onClick={() => void load(true)}>자료 더 보기</button>}
    {loading && <p role="status">자료 목록을 불러오고 있습니다.</p>}
    {error && <p role="alert">{error} <button type="button" onClick={() => void load(loaded && !!cursor)} disabled={disabled || loading}>다시 불러오기</button></p>}
    <Link to="/documents" onClick={onLeave}>자료함에서 업로드·확인</Link>
  </div>
}

export function ChatDocumentProgress({ conversationId, requestId, documentId, onLeave }: { conversationId: string; requestId: string; documentId: string; onLeave: MouseEventHandler<HTMLAnchorElement> }) {
  const [status, setStatus] = useState<InformationDocumentStatus | null>(null)
  const [error, setError] = useState('')
  const [attempt, retry] = useState(0)
  useEffect(() => {
    const controller = new AbortController()
    let timer: ReturnType<typeof setTimeout> | undefined, polls = 0
    setStatus(null); setError('')
    const read = async () => {
      try {
        const next = await chatApi.documentStatus(conversationId, requestId, documentId, controller.signal)
        if (controller.signal.aborted) return
        setStatus(next)
        if (documentNeedsRefresh(next) && ++polls < 12) timer = setTimeout(() => void read(), 5000)
      } catch { if (!controller.signal.aborted) { setStatus(null); setError('연결한 자료의 현재 상태를 확인하지 못했습니다.') } }
    }
    void read()
    return () => { controller.abort(); clearTimeout(timer) }
  }, [conversationId, requestId, documentId, attempt])
  return <section className="assistant-document-progress" aria-label="연결 자료 처리 상태">
    <b>연결 자료 처리 상태</b>
    {error ? <p role="alert">{error}</p> : !status ? <p role="status">자료 상태를 확인하고 있습니다.</p> : <>
      <dl>{([['업로드', status.uploadStatus], ['문서 읽기', status.parsingStatus], ['정보 추출', status.extractionStatus], ['사용자 확인', status.confirmationStatus], ['회사 정보 반영', status.profileApplicationStatus]] as const).map(([label, code]) => <div key={label}><dt>{label}</dt><dd>{informationStatusLabel(code)}</dd></div>)}</dl>
      {status.pendingReviewCount != null && status.pendingReviewCount > 0 && <p>확인할 추출값 {status.pendingReviewCount}개</p>}
    </>}
    <div className="assistant-info-actions"><button type="button" onClick={() => retry(value => value + 1)}>자료 상태 새로고침</button><Link to="/documents" onClick={onLeave}>자료함에서 확인</Link></div>
  </section>
}
