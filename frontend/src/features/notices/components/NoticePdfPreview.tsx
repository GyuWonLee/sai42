import { useEffect, useRef, useState } from 'react'
import type { PDFDocumentLoadingTask, PDFDocumentProxy, RenderTask } from 'pdfjs-dist'

/** Render authenticated bytes locally; PDF support in an embedded browser is not required. */
export default function NoticePdfPreview({ blob, name, onReady }: { blob: Blob; name: string; onReady: () => void }) {
  const host = useRef<HTMLDivElement>(null)
  const canvas = useRef<HTMLCanvasElement>(null)
  const ready = useRef(onReady)
  const [document, setDocument] = useState<PDFDocumentProxy | null>(null)
  const [page, setPage] = useState(1)
  const [width, setWidth] = useState(600)
  const [pending, setPending] = useState(true)
  const [failed, setFailed] = useState(false)
  useEffect(() => { ready.current = onReady }, [onReady])

  useEffect(() => {
    const element = host.current
    if (!element) return
    const observer = new ResizeObserver(([entry]) => setWidth(Math.max(1, Math.floor(entry.contentRect.width))))
    observer.observe(element)
    return () => observer.disconnect()
  }, [])

  useEffect(() => {
    let cancelled = false
    let loading: PDFDocumentLoadingTask | undefined
    setDocument(null); setPage(1); setPending(true); setFailed(false)
    void (async () => {
      const [pdf, worker, buffer] = await Promise.all([
        import('pdfjs-dist'), import('pdfjs-dist/build/pdf.worker.min.mjs?url'), blob.arrayBuffer(),
      ])
      if (cancelled) return
      pdf.GlobalWorkerOptions.workerSrc = worker.default
      loading = pdf.getDocument({ data: new Uint8Array(buffer) })
      const opened = await loading.promise
      if (!cancelled) setDocument(opened)
    })().catch(() => { if (!cancelled) { setFailed(true); setPending(false) } })
    return () => { cancelled = true; void loading?.destroy() }
  }, [blob])

  useEffect(() => {
    const element = canvas.current
    if (!document || !element) return
    let cancelled = false
    let render: RenderTask | undefined
    setPending(true)
    void (async () => {
      const pdfPage = await document.getPage(page)
      if (cancelled) return
      const viewport = pdfPage.getViewport({ scale: Math.min(width, 1200) / pdfPage.getViewport({ scale: 1 }).width })
      const ratio = Math.min(window.devicePixelRatio || 1, 2)
      element.width = Math.ceil(viewport.width * ratio)
      element.height = Math.ceil(viewport.height * ratio)
      element.style.width = `${viewport.width}px`
      element.style.height = `${viewport.height}px`
      const context = element.getContext('2d')
      if (!context) throw new Error('Canvas unavailable')
      render = pdfPage.render({ canvas: element, canvasContext: context, viewport,
        transform: ratio === 1 ? undefined : [ratio, 0, 0, ratio, 0, 0] })
      await render.promise
      if (!cancelled) { setPending(false); ready.current() }
    })().catch(() => { if (!cancelled) { setFailed(true); setPending(false) } })
    return () => { cancelled = true; render?.cancel() }
  }, [document, page, width])

  return <div ref={host} aria-label={`${name} 미리보기`}>
    <div className="be2-inline" style={{ justifyContent: 'center', gap: 12, marginBottom: 12 }}>
      <button type="button" disabled={!document || page <= 1 || pending} onClick={() => setPage(value => value - 1)}>이전 쪽</button>
      <span aria-live="polite">{document ? `${page} / ${document.numPages}쪽` : 'PDF 준비 중'}</span>
      <button type="button" disabled={!document || page >= document.numPages || pending} onClick={() => setPage(value => value + 1)}>다음 쪽</button>
    </div>
    {pending && <p role="status" className="be2-muted">문서를 표시하고 있습니다.</p>}
    {failed && <p role="alert">문서를 표시하지 못했습니다. 원본을 다운로드해 확인해 주세요.</p>}
    <div style={{ maxHeight: '70vh', overflow: 'auto', background: '#f3f4f6' }}>
      <canvas ref={canvas} aria-label={`${name} ${page}쪽`} style={{ display: failed ? 'none' : 'block', visibility: pending ? 'hidden' : 'visible', maxWidth: '100%', margin: '0 auto', background: 'white' }} />
    </div>
  </div>
}
