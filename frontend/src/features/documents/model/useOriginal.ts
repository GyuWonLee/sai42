import { useState } from 'react'
import { useStore } from '../../../app/store'
import { ApiError } from '../../../shared/api/httpClient'
import { showToast } from '../../../shared/ui/Toast'
import { canViewOriginal, fetchDocumentContent, VIEW_NOTE, type ViewStatus } from '../api/documentApi'
import type { WorkspaceDocument } from '../lib/documents'
import { useDocuments } from './DocumentsProvider'

/**
 * 원본 보기(11-09: 자료함 목록 · 회사 정보 '확인 전' 카드 · 참여 준비 서류에서 파일 이름을 누르거나 '원본 보기'). 서버 자료는 내용을 받아(API 6.12A) 새 탭에 띄우고, 이 브라우저에만 있는 자료는 파일 그대로 연다.
 * 예시 자료(내용 없는 작은 파일)는 열 것이 없어 보지 않는다. 팝업 차단을 피하려고 누른 순간 빈 탭을 먼저 연다
 */
export function useOriginal() {
  const { user } = useStore()
  const { refresh } = useDocuments()
  const [opening, setOpening] = useState<string | null>(null)
  const viewable = (file: WorkspaceDocument) => file.remote ? canViewOriginal(file.remote.viewStatus) : file.draftText === undefined && file.file.size > 1024
  const open = async (file: WorkspaceDocument) => {
    if (!file.remote) { const url = URL.createObjectURL(file.file); window.open(url, '_blank'); window.setTimeout(() => URL.revokeObjectURL(url), 60_000); return }
    if (!user?.companyId) return
    const tab = window.open('', '_blank')
    setOpening(file.id)
    try {
      const url = URL.createObjectURL(await fetchDocumentContent(user.companyId, file.remote.documentId))
      if (tab) tab.location.href = url; else window.open(url, '_blank')
      window.setTimeout(() => URL.revokeObjectURL(url), 60_000)
    } catch (error) {
      tab?.close()
      // 409 DOCUMENT_VIEW_NOT_AVAILABLE: 그사이 상태가 바뀜(details.viewStatus). 목록을 다시 불러와 지금 상태 문장을 보여 준다
      const status = error instanceof ApiError ? (error.details as { viewStatus?: string } | undefined)?.viewStatus : undefined
      if (status) { void refresh(); showToast(VIEW_NOTE[status as ViewStatus] || '지금은 원본을 볼 수 없습니다.'); return }
      showToast(error instanceof ApiError ? error.message : '원본을 열지 못했습니다.')
    } finally { setOpening(null) }
  }
  return { viewable, open, opening }
}
