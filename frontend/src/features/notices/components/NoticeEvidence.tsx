import { Dropdown } from '../../../shared/ui/Dropdown'
import { createContext, useContext, useEffect, useId, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { ArrowUpRight, FileText, X } from 'lucide-react'
import type { Notice } from '../data/notices'
import { evidenceLocation, evidenceUrl, noticeEvidence, type NoticeEvidence } from '../lib/noticeEvidence'
import NoticeText from './NoticeText'

type Preview = { ref: NoticeEvidence; anchor: HTMLElement }
type EvidenceContext = {
  refs: NoticeEvidence[]
  selected: string | null
  preview: Preview | null
  tooltipId: string
  show: (id: string, anchor: HTMLElement) => void
  hide: () => void
  open: (id: string, anchor: HTMLElement) => void
}
const Evidence = createContext<EvidenceContext | null>(null)

/** One shared preview and document drawer, irrespective of the number of citations. */
export function NoticeEvidenceProvider({ notice, hasCompanyEvidence = false, children }: { notice: Notice; hasCompanyEvidence?: boolean; children: ReactNode }) {
  const refs = useMemo(() => noticeEvidence(notice, hasCompanyEvidence), [notice, hasCompanyEvidence])
  const [preview, setPreview] = useState<Preview | null>(null)
  const [selected, setSelected] = useState<string | null>(null)
  const timeout = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)
  const returnFocus = useRef<HTMLElement | null>(null)
  const tooltipId = useId()
  const clear = () => { clearTimeout(timeout.current) }
  const hide = () => { clear(); timeout.current = setTimeout(() => setPreview(null), 130) }
  const show = (id: string, anchor: HTMLElement) => {
    clear()
    if (selected) return
    const ref = refs.find(item => item.id === id)
    if (ref) setPreview({ ref, anchor })
  }
  const open = (id: string, anchor: HTMLElement) => {
    clear()
    setPreview(null)
    returnFocus.current = anchor
    setSelected(id)
  }
  useEffect(() => () => clearTimeout(timeout.current), [])
  useEffect(() => {
    if (!preview) return
    const dismiss = () => setPreview(null)
    // Closing the document can restore scroll after the next pointer enter.
    // Keep an actively hovered source anchored instead of discarding its new preview.
    const onScroll = () => setPreview(current => current?.anchor.matches(':hover') ? { ...current } : null)
    const onKey = (event: KeyboardEvent) => { if (event.key === 'Escape') dismiss() }
    window.addEventListener('scroll', onScroll, { capture: true, passive: true })
    window.addEventListener('resize', dismiss)
    document.addEventListener('keydown', onKey)
    return () => {
      window.removeEventListener('scroll', onScroll, true)
      window.removeEventListener('resize', dismiss)
      document.removeEventListener('keydown', onKey)
    }
  }, [preview])

  const current = refs.find(ref => ref.id === selected)
  return <Evidence.Provider value={{ refs, selected, preview, tooltipId, show, hide, open }}>
    {children}
    {preview && createPortal(<EvidencePreview key={preview.ref.id} preview={preview} id={tooltipId} onEnter={clear} onLeave={hide} />, document.body)}
    {current && createPortal(<EvidenceDrawer refs={refs} current={current} title={notice.title} onSelect={setSelected} onClose={() => setSelected(null)} returnFocus={returnFocus.current} />, document.body)}
  </Evidence.Provider>
}

/** Review popovers stay mounted while their source dialog owns focus. */
export function useSourceDialogOpen() {
  return !!useContext(Evidence)?.selected
}

export function SourceText({ source, children, className = '', preview = true }: { source: string; children: ReactNode; className?: string; preview?: boolean }) {
  const context = useContext(Evidence)
  const ref = context?.refs.find(item => item.id === source)
  if (!context || !ref) return <span className={className || undefined}>{children}</span>
  return <button type="button" className={`notice-source-text ${className}`}
    aria-haspopup="dialog"
    aria-describedby={preview && context.preview?.ref.id === source ? context.tooltipId : undefined}
    data-source-id={source} data-active={context.selected === source || undefined} data-preview={context.preview?.ref.id === source || undefined}
    onPointerEnter={event => { if (preview && event.pointerType !== 'touch') context.show(source, event.currentTarget) }}
    onPointerLeave={context.hide} onFocus={event => { if (preview) context.show(source, event.currentTarget) }} onBlur={context.hide}
    onClick={event => context.open(source, event.currentTarget)}>{children}<span className="sr-only"> · 출처 보기</span></button>
}

function EvidencePreview({ preview, id, onEnter, onLeave }: { preview: Preview; id: string; onEnter: () => void; onLeave: () => void }) {
  const ref = useRef<HTMLDivElement>(null)
  useLayoutEffect(() => {
    const box = preview.anchor.getBoundingClientRect()
    const popup = ref.current!
    const width = popup.offsetWidth, height = popup.offsetHeight
    const left = Math.max(12, Math.min(box.left, window.innerWidth - width - 12))
    const top = box.bottom + height + 12 < window.innerHeight ? box.bottom + 8 : Math.max(12, box.top - height - 8)
    popup.style.left = `${left}px`
    popup.style.top = `${top}px`
  }, [preview])
  return <div ref={ref} id={id} role="tooltip" className="notice-evidence-preview notice-detail-overlay" onPointerEnter={onEnter} onPointerLeave={onLeave}>
    <div className="evidence-preview-document"><FileText aria-hidden size={15} /><strong>{preview.ref.document}</strong><span>{preview.ref.page ? `p.${preview.ref.page}` : preview.ref.section}</span></div>
    <p><NoticeText text={preview.ref.text} /></p>
    <span className="evidence-preview-hint">근거 위치 보기 <ArrowUpRight aria-hidden size={13} /></span>
  </div>
}

function EvidenceDrawer({ refs, current, title, onSelect, onClose, returnFocus }: { refs: NoticeEvidence[]; current: NoticeEvidence; title: string; onSelect: (id: string) => void; onClose: () => void; returnFocus: HTMLElement | null }) {
  const ref = useRef<HTMLDialogElement>(null)
  const body = useRef<HTMLDivElement>(null)
  const heading = useId()
  const documents = [...new Set(refs.map(item => item.document))]
  const url = evidenceUrl(current)
  useLayoutEffect(() => {
    const dialog = ref.current!
    const overflow = document.body.style.overflow
    const scrollTop = window.scrollY
    document.body.style.overflow = 'hidden'
    dialog.showModal()
    window.scrollTo({ top: scrollTop, behavior: 'instant' })
    return () => {
      dialog.close()
      document.body.style.overflow = overflow
      returnFocus?.focus({ preventScroll: true })
    }
  }, [returnFocus])
  useLayoutEffect(() => {
    const target = body.current?.querySelector<HTMLElement>('[data-selected="true"]')
    if (target && body.current) body.current.scrollTop = target.offsetTop - 20
  }, [current.id])
  return <dialog ref={ref} aria-labelledby={heading} className="notice-evidence-drawer notice-detail-overlay" onCancel={event => { event.preventDefault(); onClose() }} onPointerDown={event => {
    if (event.target !== event.currentTarget) return
    const rect = event.currentTarget.getBoundingClientRect()
    if (event.clientX < rect.left || event.clientX > rect.right || event.clientY < rect.top || event.clientY > rect.bottom) onClose()
  }}>
    <header className="evidence-drawer-heading"><div><p>출처·근거</p><h2 id={heading}>{current.document}</h2></div><button type="button" onClick={onClose} aria-label="출처 닫기" autoFocus><X size={21} /></button></header>
    <div className="evidence-drawer-meta"><p>{title}</p><div className="evidence-drawer-doc">문서<Dropdown label="문서" value={current.document} options={documents.map(name => ({ value: name, label: name }))} onChange={value => { const first = refs.find(item => item.document === value); if (first) onSelect(first.id) }} /></div><span className="evidence-demo-note">샘플 공고 · 등록된 근거 발췌</span></div>
    <div ref={body} className="evidence-drawer-body" tabIndex={0} aria-label="문서 근거 목록">
      {refs.filter(item => item.document === current.document).map(item => <section key={item.id} id={`evidence-${item.id}`} data-selected={item.id === current.id}>
        <div className="evidence-block-location"><span>{evidenceLocation(item)}</span>{item.id === current.id && <strong>연결된 근거</strong>}</div>
        <h3>{item.title}</h3>
        <p>{item.id === current.id ? <NoticeText text={item.text} /> : item.text}</p>
      </section>)}
    </div>
    <footer>{url ? <a href={url} target="_blank" rel="noopener noreferrer">원문 열기 <ArrowUpRight size={16} /></a> : <span>원문 미연결</span>}<button type="button" onClick={onClose}>요약으로 돌아가기</button></footer>
  </dialog>
}
