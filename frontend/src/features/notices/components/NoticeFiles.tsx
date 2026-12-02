import { Dropdown } from '../../../shared/ui/Dropdown'
import { ChevronDown, FileText } from 'lucide-react'
import { useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { ApiError } from '../../../shared/api/httpClient'
import { UserFacingError } from '../../../shared/api/problemPresentation'
import ApiProblem from '../../../shared/ui/ApiProblem'
import Modal from '../../../shared/ui/Modal'
import { Button } from '../../../shared/ui/Button'
import { noticeExtrasApi, type NoticeDocument, type NoticeChange, type NoticeVersion } from '../api/noticeExtrasApi'
import { formatNoticeDate, originalNoticeUrl, type NoticeApiDetail } from '../api/noticeApi'
import NoticeOriginalReference from './NoticeOriginalReference'
import NoticePdfPreview from './NoticePdfPreview'
import { attachmentViewLabel, distinctHistoricalAttachments, originalMetadata, resolveNoticeDownload, type AttachmentListing } from '../lib/noticeHistory'

const UNAVAILABLE: Record<string, string> = { NOT_DOWNLOADED: '다운로드 준비 중', DOWNLOAD_FAILED: '원본을 내려받지 못했습니다', DELETED: '삭제된 첨부', QUALITY_BLOCKED: '원문 확인이 필요한 첨부', STORAGE_UNAVAILABLE: '파일 저장소에 잠시 연결할 수 없습니다' }
function pause(signal: AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    const finish = () => { signal.removeEventListener('abort', abort); resolve() }
    const timer = window.setTimeout(finish, 4000)
    const abort = () => { window.clearTimeout(timer); reject(new DOMException('Aborted', 'AbortError')) }
    signal.addEventListener('abort', abort, { once: true })
    if (signal.aborted) abort()
  })
}
/** 서버가 보낸 바이트 수를 KB · MB로만 바꿔 보인다 */
/** 파일 형식(11-12): 서버 mimeType으로, 모르는 형식이면 파일 이름의 확장자로 */
const FORMAT: Record<string, string> = { 'application/pdf': 'PDF', 'application/x-hwp': 'HWP', 'application/haansofthwp': 'HWP', 'application/vnd.hancom.hwp': 'HWP', 'application/hwp+zip': 'HWPX', 'application/vnd.hancom.hwpx': 'HWPX', 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet': 'XLSX', 'application/vnd.ms-excel': 'XLS', 'application/vnd.openxmlformats-officedocument.wordprocessingml.document': 'DOCX', 'application/msword': 'DOC', 'application/vnd.openxmlformats-officedocument.presentationml.presentation': 'PPTX', 'application/zip': 'ZIP', 'image/png': 'PNG', 'image/jpeg': 'JPG' }
const fileFormat = (mimeType: string | null | undefined, name: string) => FORMAT[mimeType?.split(';')[0].trim().toLowerCase() ?? ''] ?? name.match(/\.([a-z0-9]{2,5})$/i)?.[1].toUpperCase() ?? null
const fileSize = (bytes: number | null | undefined) => bytes == null ? null : bytes >= 1024 * 1024 ? `${(bytes / 1024 / 1024).toFixed(1)}MB` : `${Math.max(1, Math.round(bytes / 1024))}KB`
/** 차수 이름(11-12): 나라장터 차수 '000'은 최초 공고, '001'부터는 n차 정정 */
const versionName = (order: string | null | undefined, revisionNo?: number) => {
  const n = order != null && /^\d+$/.test(order) ? Number(order) : revisionNo != null ? revisionNo - 1 : null
  return n == null ? '공고' : n === 0 ? '최초 공고' : `${n}차 정정`
}
const valueText = (value: unknown) => value == null ? '정보 없음' : typeof value === 'object' ? JSON.stringify(value) : String(value)

export default function NoticeFiles({ notice, preview }: { notice: NoticeApiDetail; preview: boolean }) {
  const [access, setAccess] = useState<ReturnType<typeof originalMetadata> | null>(null)
  const [versions, setVersions] = useState<NoticeVersion[] | null>(null)
  const [changes, setChanges] = useState<NoticeChange[] | null>(null)
  const [error, setError] = useState<Error | null>(null)
  const [loading, setLoading] = useState(!preview)
  const [attempt, retry] = useState(0)
  const [selectedVersion, setSelectedVersion] = useState('')
  const [historical, setHistorical] = useState<{ version: string; files: NoticeDocument[] } | null>(null)
  const [historyError, setHistoryError] = useState<Error | null>(null)
  const selectedVersionId = selectedVersion || notice.currentVersionId
  const isCurrent = selectedVersionId === notice.currentVersionId
  const [opened, setOpened] = useState<{ id: string; name: string; url: string | null; pending: boolean; image: boolean; pdf: Blob | null } | null>(null)
  const [fileError, setFileError] = useState<Error | null>(null)
  const [downloadFailure, setDownloadFailure] = useState<{ id: string; error: Error } | null>(null)
  const [downloadingId, setDownloadingId] = useState<string | null>(null)
  const downloadRequest = useRef<AbortController | null>(null)
  const [viewResults, setViewResults] = useState<Record<string, { status: string | null; ready: boolean }>>({})
  const current = useRef<AbortController | null>(null)
  const objectUrl = useRef<string | null>(null)
  const release = () => { if (objectUrl.current) URL.revokeObjectURL(objectUrl.current); objectUrl.current = null }
  useEffect(() => () => { current.current?.abort(); release() }, [])
  useEffect(() => {
    setDownloadFailure(null)
    setDownloadingId(null)
    return () => {
      downloadRequest.current?.abort()
      downloadRequest.current = null
    }
  }, [notice.noticeId, selectedVersionId])
  useEffect(() => {
    current.current?.abort(); release()
    setAccess(null); setVersions(null); setChanges(null); setHistorical(null); setSelectedVersion('')
    setViewResults({}); setOpened(null); setFileError(null)
  }, [notice.noticeId, notice.currentVersionId])
  useEffect(() => {
    if (preview) return
    const controller = new AbortController()
    setLoading(true); setError(null)
    Promise.allSettled([noticeExtrasApi.original(notice.noticeId, controller.signal), noticeExtrasApi.versions(notice.noticeId, controller.signal), noticeExtrasApi.changes(notice.noticeId, controller.signal)]).then(([original, history, corrected]) => {
      if (controller.signal.aborted) return
      if (original.status === 'fulfilled') setAccess(originalMetadata(original.value))
      if (history.status === 'fulfilled') setVersions(history.value)
      if (corrected.status === 'fulfilled') setChanges(corrected.value)
      const failures = [original, history, corrected].filter(result => result.status === 'rejected')
      if (failures.length) setError(failures[0].reason instanceof Error ? failures[0].reason : new Error('첨부 조회 오류'))
      setLoading(false)
    })
    return () => controller.abort()
  }, [notice.noticeId, notice.currentVersionId, preview, attempt])

  useEffect(() => {
    if (isCurrent || preview) return
    const controller = new AbortController()
    setHistorical(null); setHistoryError(null)
    noticeExtrasApi.documents(notice.noticeId, selectedVersionId, controller.signal).then(files => {
      if (!controller.signal.aborted) setHistorical({ version: selectedVersionId, files })
    }).catch(cause => {
      if (!controller.signal.aborted) setHistoryError(cause instanceof Error ? cause : new Error('이전 버전 첨부 확인 필요'))
    })
    return () => controller.abort()
  }, [notice.noticeId, selectedVersionId, isCurrent, preview, attempt])

  async function view(file: Pick<AttachmentListing, 'documentId' | 'originalName'>) {
    current.current?.abort(); release()
    const controller = new AbortController()
    current.current = controller
    setFileError(null); setOpened({ id: file.documentId, name: file.originalName, url: null, pending: true, image: false, pdf: null })
    for (let count = 0; count < 30; count++) {
      try {
        const blob = await noticeExtrasApi.content(notice.noticeId, file.documentId, controller.signal)
        if (controller.signal.aborted) return
        if (!['application/pdf', 'image/png', 'image/jpeg'].includes(blob.type.split(';')[0].toLowerCase())) {
          setViewResults(previous => ({ ...previous, [file.documentId]: { status: 'NOT_SUPPORTED', ready: false } }))
          throw new UserFacingError('화면에서 볼 수 없는 형식입니다. 원본을 다운로드해 확인해 주세요.')
        }
        const image = blob.type.startsWith('image/')
        const url = image ? URL.createObjectURL(blob) : null
        objectUrl.current = url
        setViewResults(previous => ({ ...previous, [file.documentId]: { status: null, ready: image } }))
        setOpened({ id: file.documentId, name: file.originalName, url, pending: false, image, pdf: image ? null : blob })
        return
      } catch (cause) {
        if (controller.signal.aborted) return
        const viewStatus = cause instanceof ApiError && cause.status === 409 ? String(cause.details.viewStatus) : null
        if (viewStatus) setViewResults(previous => ({ ...previous, [file.documentId]: { status: viewStatus, ready: false } }))
        const converting = viewStatus !== null && ['CONVERSION_PENDING', 'CONVERSION_PROCESSING'].includes(viewStatus)
        if (converting && count < 29) { try { await pause(controller.signal) } catch { return }; continue }
        setFileError(converting ? new UserFacingError('파일 변환이 계속 진행 중입니다. 잠시 후 다시 보거나 원본을 다운로드해 주세요.')
          : viewStatus === 'CONVERSION_FAILED' ? new UserFacingError('파일 변환에 실패했습니다. 원본을 다운로드해 확인해 주세요.')
          : viewStatus === 'NOT_SUPPORTED' ? new UserFacingError('화면 미리보기를 지원하지 않는 파일입니다. 원본을 다운로드해 확인해 주세요.') : cause as Error)
        setOpened(previous => previous ? { ...previous, pending: false } : previous)
        return
      }
    }
  }
  async function download(file: Pick<AttachmentListing, 'documentId'>) {
    if (downloadRequest.current) return
    const controller = new AbortController()
    downloadRequest.current = controller
    const { signal } = controller
    setDownloadingId(file.documentId)
    setDownloadFailure(null)
    try {
      const latest = await resolveNoticeDownload(noticeExtrasApi, notice.noticeId, notice.currentVersionId, file.documentId, signal, setAccess)
      signal.throwIfAborted()
      const link = document.createElement('a')
      link.href = latest.url
      link.download = latest.name
      link.referrerPolicy = 'no-referrer'
      link.click()
    } catch (cause) {
      if (signal.aborted) return
      setDownloadFailure({ id: file.documentId, error: cause instanceof Error ? cause : new Error() })
    } finally {
      if (downloadRequest.current === controller) {
        downloadRequest.current = null
        setDownloadingId(null)
      }
    }
  }
  const displayedFiles = isCurrent ? access?.attachments : historical?.version === selectedVersionId ? historical.files : null
  const currentFiles = access?.noticeVersionId === notice.currentVersionId ? access.attachments : []
  const attachments = !isCurrent && displayedFiles ? distinctHistoricalAttachments<AttachmentListing | NoticeDocument>(displayedFiles, currentFiles) : displayedFiles ?? []
  const duplicateCount = (displayedFiles?.length ?? 0) - attachments.length
  const closePreview = () => { current.current?.abort(); release(); setOpened(null); setFileError(null) }
  const selectedChange = changes?.find(change => change.toVersionId === selectedVersionId)
  /** 정정 이력 한 목록: 서버 차수 목록에 그 차수로 바뀐 내용을 붙임(차수 목록이 없으면 정정 내용만) */
  const history = versions?.length
    ? [...versions].sort((a, b) => b.revisionNo - a.revisionNo).map(version => ({ id: version.versionId, name: versionName(version.order, version.revisionNo), date: version.publishedAt ?? version.finalizedAt, current: version.versionId === notice.currentVersionId, change: changes?.find(change => change.toVersionId === version.versionId) ?? null }))
    : (changes ?? []).map(change => ({ id: change.toVersionId, name: versionName(change.toOrder), date: change.finalizedAt, current: change.toVersionId === notice.currentVersionId, change }))
  return <>
  {/* 11-11: 예시 공고와 같은 장 나눔(나라장터 검색 정보 / 원문·첨부) */}
  <div data-reading-scene="원문"><NoticeOriginalReference access={access} notice={notice} source={originalNoticeUrl(access?.sourceUrl ?? notice.originalUrl)} /></div>
  <section className="be2-panel" id="detail-files" data-reading-scene="첨부 파일">
    <h2 className="notice-scene-title">첨부 파일</h2>
    {/* 11-12: 나라장터 링크는 위 '나라장터에서 보기' 하나로(같은 곳으로 가는 링크가 둘이었음) */}
    <ApiProblem fallbackMessage="첨부 파일을 확인하지 못했습니다. 다시 시도하거나 공고 원문을 확인해 주세요." error={error} retry={() => retry(v => v + 1)} />
    {loading && <p role="status" className="be2-muted">불러오는 중…</p>}
    {(versions?.length ?? 0) > 1 && <div className="be2-inline notice-file-version"><span>공고 버전</span><Dropdown label="공고 버전" variant="mini" value={selectedVersionId} options={(versions ?? []).map(version => ({ value: version.versionId, label: `${versionName(version.order, version.revisionNo)}${version.versionId === notice.currentVersionId ? ' · 현재' : ''}` }))} onChange={value => { closePreview(); setSelectedVersion(value) }} /></div>}
    {!isCurrent && <ApiProblem fallbackMessage="첨부 파일을 확인하지 못했습니다. 다시 시도하거나 공고 원문을 확인해 주세요." error={historyError} retry={() => retry(value => value + 1)} />}
    {!isCurrent && !displayedFiles && !historyError && <p role="status" className="be2-muted">이전 버전 첨부를 불러오는 중</p>}
    {displayedFiles?.length === 0 && <p className="be2-muted mt-3">제공된 첨부가 없습니다.</p>}
    {duplicateCount > 0 && <div className="be2-inline mt-3"><p className="be2-muted">현재 버전과 내용이 같은 첨부 {duplicateCount}개를 생략했습니다.</p><Button size="sm" onClick={() => { closePreview(); setSelectedVersion(notice.currentVersionId) }}>현재 버전 첨부 보기</Button></div>}
    {/* 11-12: 파일마다 카드(예전 시연 모양) — 네모 안 파일 아이콘 · 이름 · 설명(공고문 여부 · 형식 · 크기 · 상태) · 단추. 넓으면 두 열 */}
    <ul className="notice-file-cards">{attachments.map(file => {
      const result = viewResults[file.documentId]
      const viewStatus = result ? result.status : 'viewStatus' in file ? file.viewStatus : null
      const failure = downloadFailure?.id === file.documentId ? downloadFailure : null
      const stored = isCurrent && file.available
      const canPreview = stored && viewStatus !== 'CONVERSION_FAILED' && viewStatus !== 'NOT_SUPPORTED'
      const fallbackUrl = stored ? null : originalNoticeUrl(file.sourceUrl)
      const viewLabel = stored && (result?.ready ? '미리보기 준비됨' : attachmentViewLabel(viewStatus))
      const desc = [file.role === 'STANDARD_NOTICE' && !file.originalName.replace(/\s/g, '').includes('공고문') ? '입찰 공고문' : null, fileFormat(file.mimeType, file.originalName), fileSize(file.byteSize), file.available ? viewLabel : UNAVAILABLE[file.unavailableReason ?? ''] || '파일 상태 확인 필요'].filter(Boolean).join(' · ')
      return <li key={file.documentId}>
        <header>
          <span className="notice-file-icon" aria-hidden><FileText size={18} /></span>
          <div>
            <h3 className="notice-file-name">{file.originalName}{!isCurrent && <span className="be2-tag">이전 버전</span>}</h3>
            {desc && <p className="notice-file-desc">{desc}</p>}
          </div>
        </header>
        {(stored || fallbackUrl) && <div className="notice-file-actions">
          {canPreview && <button type="button" onClick={() => void view(file)}>미리보기</button>}
          {stored && <button type="button" disabled={downloadingId !== null} onClick={() => void download(file)}>{downloadingId === file.documentId ? '다운로드 준비 중…' : '다운로드'}</button>}
          {fallbackUrl && <a href={fallbackUrl} target="_blank" rel="noopener noreferrer">나라장터에서 다운로드</a>}
        </div>}
        {failure && stored && <ApiProblem fallbackMessage="원본 파일을 내려받지 못했습니다." error={failure.error} />}
      </li>
    })}</ul>
    {downloadFailure && !attachments.some(file => file.documentId === downloadFailure.id) &&
      <ApiProblem fallbackMessage="원본 파일을 내려받지 못했습니다." error={downloadFailure.error} />}
  </section>
    {!preview && ((versions?.length ?? 0) > 1 || !!changes?.length || !!selectedChange?.sourceHistory?.length) && <section className="be2-panel" data-reading-scene="정정 이력"><h2 className="notice-scene-title">정정 이력</h2>
      {/* 11-12(A안): 차수마다 한 줄(최신이 위) — 왼쪽 날짜, 오른쪽 차수 이름과 그 차수에서 바뀐 항목. 따로 있던 '차수·버전 이력' 접기는 합침 */}
      <ul className="notice-change-list">{history.map(row => <li key={row.id} className="notice-change">
        <span className="notice-change-date">{formatNoticeDate(row.date)}</span>
        <div>
          <p className={row.change ? 'notice-change-head' : 'notice-change-head is-first'}>{row.name}{row.current && <span className="notice-change-current">현재</span>}</p>
          {row.change && (row.change.fields.length ? <dl>{row.change.fields.map(field => <div key={field.itemId}><dt>{field.label}</dt><dd><s>{valueText(field.before)}</s><span aria-hidden> → </span><span className="sr-only">에서 </span><b>{valueText(field.after)}</b></dd></div>)}</dl> : <p className="notice-change-none">표시 항목은 같고 원천 입력이 변경된 버전입니다.</p>)}
        </div>
      </li>)}</ul>
      {!!selectedChange?.sourceHistory?.length && <details className="mt-4"><summary className="fold-summary">나라장터 변경 기록<ChevronDown className="size-4" aria-hidden /></summary><dl>{selectedChange.sourceHistory.map((change, index) => <div key={index}><dt>{change.changedItemName}</dt><dd className="be2-memo be2-muted">이전: {valueText(change.before)}<br />변경: {valueText(change.after)}</dd></div>)}</dl></details>}
    </section>}
  {opened && createPortal(<Modal title={opened.name} onClose={closePreview}><div className="be2-panel"><ApiProblem fallbackMessage="첨부 파일을 확인하지 못했습니다. 다시 시도하거나 공고 원문을 확인해 주세요." error={fileError} />{opened.pending && <p role="status" className="be2-muted">파일을 준비하고 있습니다.</p>}{opened.url && opened.image && <img src={opened.url} alt={opened.name} className="max-w-full" />}{opened.pdf && <NoticePdfPreview key={opened.id} blob={opened.pdf} name={opened.name} onReady={() => setViewResults(previous => previous[opened.id]?.ready ? previous : { ...previous, [opened.id]: { status: null, ready: true } })} />}</div></Modal>, document.body)}</>
}
