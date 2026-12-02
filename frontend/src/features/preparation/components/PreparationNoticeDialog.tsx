import { ArrowRight, ArrowUpRight, X } from 'lucide-react'
import { useEffect, useId, useRef, useState, type ReactNode } from 'react'
import { useSearchParams } from 'react-router'
import { Link } from '../../../shared/motion/NavigationMotion'
import AgencyIdentity from '../../../shared/brand/AgencyIdentity'
import { NoticeAmountText, NoticeQueryError, useNoticeGateway } from '../../notices/components/NoticeApiState'
import type { PreparationNoticeOverview } from '../data/preparationPreview'
import { NOTICE_API_STATUS_LABEL, NoticeApiError, formatNoticeDate, noticeDeadlineLabel, originalNoticeUrl } from '../../notices/api/noticeApi'
import { noticePageHref } from '../../notices/api/noticeRuntime'
import '../../notices/styles/notice-api.css'
import '../styles/preparation-notice-dialog.css'
import ServerNoticeActions from '../../notices/components/ServerNoticeActions'
import type { NoticeApiDetail } from '../../notices/api/noticeApi'

export default function PreparationNoticeDialog({ noticeId, preview, checklist, actions = false, extraActions, onClose }: {
  noticeId: string
  preview?: PreparationNoticeOverview
  checklist?: ReactNode
  actions?: boolean
  extraActions?: ReactNode
  onClose: () => void
}) {
  const dialogRef = useRef<HTMLDialogElement>(null)
  const closeRef = useRef<HTMLButtonElement>(null)
  const titleId = useId()
  const { gateway, preview: apiPreview } = useNoticeGateway()
  const [params] = useSearchParams()
  const [attempt, setAttempt] = useState(0)
  const [result, setResult] = useState<{ id: string; data: NoticeApiDetail | null; error: Error | null }>({ id: noticeId, data: null, error: null })

  useEffect(() => {
    const dialog = dialogRef.current!
    const previous = document.activeElement as HTMLElement | null
    const overflow = document.body.style.overflow
    dialog.showModal()
    document.body.style.overflow = 'hidden'
    closeRef.current?.focus({ preventScroll: true })
    return () => {
      dialog.close()
      document.body.style.overflow = overflow
      if (previous?.isConnected) previous.focus({ preventScroll: true })
    }
  }, [])

  useEffect(() => {
    if (preview) return
    const controller = new AbortController()
    let active = true
    setResult({ id: noticeId, data: null, error: null })
    gateway.detail(noticeId, controller.signal).then(data => {
      if (active) setResult({ id: noticeId, data, error: null })
    }).catch(error => {
      if (active) setResult({ id: noticeId, data: null, error: error instanceof NoticeApiError ? error : new NoticeApiError(0) })
    })
    return () => { active = false; controller.abort() }
  }, [gateway, noticeId, preview, attempt])

  const data = preview ?? (result.id === noticeId ? result.data : null)
  const error = result.id === noticeId ? result.error : null
  const source = originalNoticeUrl(data?.originalUrl ?? null)
  const deadline = data?.representativeDeadline ?? null

  return <dialog ref={dialogRef} className={`prep-notice-dialog${checklist ? ' has-checklist' : ''}`} aria-labelledby={titleId}
    onCancel={event => { event.preventDefault(); onClose() }}
    onPointerDown={event => {
      if (event.target !== event.currentTarget) return
      const bounds = event.currentTarget.getBoundingClientRect()
      if (event.clientX < bounds.left || event.clientX > bounds.right || event.clientY < bounds.top || event.clientY > bounds.bottom) onClose()
    }}>
    <header className="prep-popup-header"><span>{checklist ? '참여 준비' : '공고 확인'}{(preview || apiPreview) && <small>예시 데이터</small>}</span><button ref={closeRef} type="button" onClick={onClose} aria-label="공고 확인 닫기"><X size={20} aria-hidden /></button></header>
    <div className="prep-popup-body">
      {data ? <>
        <div className="prep-popup-identity">{data.organization ? <AgencyIdentity name={data.organization} size="compact" /> : <span className="prep-popup-missing">발주기관 확인 필요</span>}<span className="prep-popup-state" data-status={data.status}>{NOTICE_API_STATUS_LABEL[data.status]}</span></div>
        <h2 id={titleId}>{data.title || '공고명 확인 필요'}</h2>
        {data.corrected === true && <p className="prep-popup-number">정정 공고</p>}
        <dl className="prep-popup-facts">
          <div><dt>추정가격</dt><dd><NoticeAmountText amount={data.amount} /></dd></div>
          <div><dt>{noticeDeadlineLabel(deadline)}{deadline?.provisional && ' · 잠정'}</dt><dd className={`prep-popup-date${deadline ? '' : ' prep-popup-missing'}`}>{formatNoticeDate(deadline?.at ?? null)}</dd></div>
        </dl>
        {checklist}
        {extraActions}
        {actions && !preview && !apiPreview && result.data && <ServerNoticeActions noticeId={noticeId} notice={result.data} />}
      </> : <>
        <h2 id={titleId} className="sr-only">공고 확인</h2>
        {error ? <NoticeQueryError error={error} retry={() => setAttempt(value => value + 1)} /> : <p className="prep-popup-loading" role="status">공고를 불러오는 중</p>}
      </>}
    </div>
    {data && <footer className="prep-popup-footer">
      {source && <a className="prep-popup-source" href={source} target="_blank" rel="noopener noreferrer">원문 보기<ArrowUpRight size={14} aria-hidden /></a>}
      <Link className="prep-popup-primary" to={noticePageHref(`/notices/${data.noticeId}`, params)} onClick={onClose}>공고 상세<ArrowRight size={16} aria-hidden /></Link>
    </footer>}
  </dialog>
}
