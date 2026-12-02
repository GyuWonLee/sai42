import { createContext, useContext, useEffect, useRef, useState, type Context as ReactContext, type ReactNode } from 'react'
import { watchReanalysis } from '../../company/api/reanalysisApi'
import { devScene, useStore } from '../../../app/store'
import { deleteDocument, mockExtraction, readDocuments, sampleDocuments, saveDocuments, type WorkspaceDocument } from '../lib/documents'
import { deleteServerDocument, isConverting, listDocuments, reprocessDocument, uploadDocument, type DocumentView } from '../api/documentApi'
import { ApiError } from '../../../shared/api/httpClient'

type Library = { files: WorkspaceDocument[]; loaded: boolean; saving: boolean; error: string; save: (files: WorkspaceDocument[]) => Promise<boolean>; remove: (id: string) => Promise<boolean>; retry: (id: string) => Promise<void>; refresh: () => Promise<void> }
// Keep consumers connected while Vite refreshes the provider and document utilities.
const Context: ReactContext<Library | null> = import.meta.hot?.data.documentsContext ?? createContext<Library | null>(null)
if (import.meta.hot) import.meta.hot.data.documentsContext = Context
// 시연용 처리(API 6.12): 올린 자료는 2초쯤 처리 중이다가 추출값이 생긴다. 화면을 연 뒤 처음 처리하는 자료 하나는 한 번 실패해서 '다시 시도'를 볼 수 있다
const PROCESSING_MS = 2000
let mockFailureShown = false

/**
 * 서버 계정(11-06): 자료 목록 · 올리기는 서버(API 6.12). 준비 메모와 화면에서 고른 값(확인 · 공고 연결)은 지금처럼 이 브라우저(IndexedDB)에 둔다.
 * 이 브라우저에서 올린 자료는 처음 만든 id를 그대로 쓰도록 서버 문서 ID(remote.documentId)를 기억해 둔다(준비 항목 연결이 끊기지 않게).
 * AI 처리 상태는 서버 값(processing)을 그대로 쓰고, 처리 중인 자료가 있는 동안 목록을 몇 초마다 다시 불러온다(11-05 BE1).
 * 추출 확인 · 삭제는 아직 연결하지 않아 서버 자료는 지울 수 없다
 */
const toLocal = (view: DocumentView, saved?: WorkspaceDocument): WorkspaceDocument => ({
  ...(saved ?? {}),
  id: saved?.id ?? view.documentId,
  name: view.displayName,
  file: saved?.file ?? new Blob(),
  kind: view.documentType,
  updatedAt: view.uploadedAt,
  processing: undefined,
  remote: { documentId: view.documentId, viewStatus: view.view.status, viewWarning: view.view.warning ?? null, reviewPending: !!view.adminChangeReviewPending, appliedItems: view.appliedItems ?? [], editedItemCount: view.editedItemCount ?? 0, canManage: view.canManage, uploadedBy: view.uploadedBy?.name ?? null, processing: view.processing },
})
// 서버가 처리 중인 자료를 다시 불러오는 간격(BE1: 보통 문서 하나가 10초 안팎)
const POLL_MS = 3000

export function DocumentsProvider({ children }: { children: ReactNode }) {
  const { user } = useStore()
  const scope = `${user?.bizNo}:${user?.id}:${devScene ?? 'workspace'}`
  // 서버 자료함은 회사에 연결된 회원 · 관리자만 볼 수 있다(승인 대기 · 관리자 후보 · 연결 없음은 403). 그 밖에는 서버를 부르지 않는다
  const companyId = user?.server && (user.verification ?? 'verified') === 'verified' ? user.companyId ?? null : null
  const [files, setFiles] = useState<WorkspaceDocument[]>([]), [loaded, setLoaded] = useState(false), [saving, setSaving] = useState(false), [error, setError] = useState('')
  const busy = useRef(false)
  const latest = useRef(files)
  latest.current = files
  const timers = useRef(new Map<string, number>())
  // 예시 회사(11-05)는 자료함이 비어 있으면 열 때마다 예시 자료를 넣는다(시연 화면이 0건으로 보이지 않게). '처음 가입'처럼 예시가 아닌 회사는 비워 둔다
  const example = user?.example !== false
  useEffect(() => { let active = true
    const load = companyId
      // 서버 자료 + 이 브라우저의 준비 메모 · 고른 값(같은 문서면 합친다)
      ? Promise.all([listDocuments(companyId), readDocuments(scope)]).then(([remote, local]) => [
        ...remote.map(view => toLocal(view, local.find(file => file.remote?.documentId === view.documentId))),
        ...local.filter(file => file.draftText !== undefined),
      ])
      : readDocuments(scope).then(async items => {
        if (!items.length && example) { const samples = sampleDocuments(); await saveDocuments(scope, samples); items = samples }
        return items
      })
    load.then(items => { if (active) { setFiles(items); setLoaded(true) } })
      .catch(cause => { if (active) { setError(cause instanceof Error ? cause.message : '자료를 불러오지 못했습니다.'); setLoaded(true) } })
    return () => { active = false }
  }, [scope, example, companyId])
  // 처리 결과는 사용자의 저장과 따로 쓴다(저장 중이어도 기다리지 않게). 지금 자료를 다시 읽어 그 위에 결과만 얹는다
  async function write(id: string, patch: (file: WorkspaceDocument) => WorkspaceDocument) {
    const current = latest.current.find(file => file.id === id)
    if (!current) return
    const next = patch(current)
    try { await saveDocuments(scope, [next]); setFiles(previous => previous.map(file => file.id === id ? next : file)) }
    catch (cause) { setError(cause instanceof Error ? cause.message : '자료 처리 결과를 저장하지 못했습니다.') }
  }
  // 처리 중인 자료마다 타이머 하나. 새로 고쳐서 처리 중으로 남은 자료도 다시 이어 간다
  useEffect(() => {
    files.filter(file => file.processing === 'processing' && !timers.current.has(file.id)).forEach(file => {
      timers.current.set(file.id, window.setTimeout(() => {
        timers.current.delete(file.id)
        const fail = !mockFailureShown && (file.attempts ?? 1) === 1
        if (fail) mockFailureShown = true
        void write(file.id, current => current.processing !== 'processing' ? current : fail ? { ...current, processing: 'failed' } : { ...current, processing: 'done', extraction: mockExtraction(current) })
      }, PROCESSING_MS))
    })
  })
  useEffect(() => {
    const pending = timers.current
    return () => { pending.forEach(timer => window.clearTimeout(timer)); pending.clear() }
  }, [scope])
  // 서버 자료의 처리 · 확인 상태를 다시 불러온다(처리 중 · 확인 뒤 · 다른 사람이 먼저 처리했을 때). 실패하면 다음 번에 다시
  async function refresh() {
    if (!companyId) return
    const views = await listDocuments(companyId).catch(() => null)
    if (views) setFiles(previous => previous.map(file => { const view = file.remote && views.find(v => v.documentId === file.remote!.documentId); return view ? toLocal(view, file) : file }))
  }
  // 처리 중이거나 PDF로 바꾸는 중(182)인 서버 자료가 있는 동안 몇 초마다
  const serverProcessing = files.some(file => file.remote?.processing?.status === 'PROCESSING' || isConverting(file.remote?.viewStatus ?? ''))
  useEffect(() => {
    if (!companyId || !serverProcessing) return
    const timer = window.setTimeout(() => void refresh(), POLL_MS)
    return () => window.clearTimeout(timer)
  })
  // 서버 계정이 새로 고른 파일(아직 서버에 없음)은 올리고, 서버 응답으로 바꿔 기억한다. 키는 화면이 만든 id(같은 파일을 다시 보내도 한 번만 생긴다)
  async function upload(item: WorkspaceDocument): Promise<WorkspaceDocument> {
    const name = item.file instanceof File ? item.file.name : item.name
    const view = await uploadDocument(companyId!, item.file, name, item.kind, item.name, item.id)
    return toLocal(view, { ...item, file: new Blob() })
  }
  async function save(items: WorkspaceDocument[]) {
    if (busy.current) return false
    busy.current = true
    setSaving(true); setError('')
    try {
      const fresh = (item: WorkspaceDocument) => !!companyId && item.draftText === undefined && !item.remote && !latest.current.some(file => file.id === item.id)
      const stored = await Promise.all(items.map(item => (fresh(item) ? upload(item) : item)))
      await saveDocuments(scope, stored)
      setFiles(previous => [...previous.filter(file => !stored.some(item => item.id === file.id)), ...stored])
      return true
    }
    catch (cause) { setError(cause instanceof ApiError || cause instanceof Error ? cause.message : '자료를 저장하지 못했습니다.'); return false }
    finally { busy.current = false; setSaving(false) }
  }
  // 삭제는 되돌릴 수 없다. 실패하면(판정 무효 처리 실패 · API 503) 자료를 그대로 두고 이유를 보여 준다
  async function remove(id: string) {
    if (busy.current) return false
    const remote = latest.current.find(file => file.id === id)?.remote
    busy.current = true
    setSaving(true); setError('')
    try {
      // 서버 자료(6.12B, 11-06): 서버에서 지운다. 함께 빠진 회사 정보가 있으면 재분석 요청이 잘 갔는지 뒤에서 본다
      if (remote && companyId) {
        const { data } = await deleteServerDocument(companyId, remote.documentId)
        watchReanalysis(companyId, data.dispatchRequestId)
      } else await deleteDocument(scope, id)
      setFiles(previous => previous.filter(file => file.id !== id)); return true
    }
    catch (cause) {
      // 503 ANALYSIS_INVALIDATION_FAILED: 판정 무효 처리가 안 돼 아무것도 지우지 않았다
      if (cause instanceof ApiError && cause.code === 'ANALYSIS_INVALIDATION_FAILED') setError('이 자료로 판정한 결과를 정리하지 못해 자료를 지우지 않았습니다. 잠시 뒤 다시 시도해 주십시오.')
      else setError(cause instanceof Error ? cause.message : '자료를 삭제하지 못했습니다. 자료는 그대로 남아 있습니다.')
      return false
    }
    finally { busy.current = false; setSaving(false) }
  }
  // 다시 처리: 새 처리 시도라 추출값도 새로 받는다. 서버 자료는 다시 처리 API(6.12C)
  async function retry(id: string) {
    const current = latest.current.find(file => file.id === id)
    if (!current) return
    if (!current.remote) { await write(id, file => ({ ...file, processing: 'processing', attempts: (file.attempts ?? 1) + 1, extraction: undefined })); return }
    setError('')
    try {
      const view = await reprocessDocument(companyId!, current.remote.documentId)
      setFiles(previous => previous.map(file => file.id === id ? toLocal(view, file) : file))
    } catch (cause) {
      if (cause instanceof ApiError && cause.code === 'DOCUMENT_SECURITY_REPROCESS_BLOCKED') {
        await refresh()
        setError(cause.message)
        return
      }
      // 409: 이미 처리 중이거나 끝난 문서. 목록을 다시 불러와 지금 상태를 보여 준다
      if (cause instanceof ApiError && cause.status === 409) { await refresh(); return }
      // 11-06 BE1: 다시 처리는 연결 회원 누구나(403 ROLE_NOT_ALLOWED 없음)
      setError(cause instanceof Error ? cause.message : '다시 읽지 못했습니다.')
    }
  }
  return <Context.Provider value={{ files, loaded, saving, error, save, remove, retry, refresh }}>{children}</Context.Provider>
}
export function useDocuments() { const value = useContext(Context); if (!value) throw new Error('DocumentsProvider가 필요합니다.'); return value }
