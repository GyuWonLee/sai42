import { API_BASE, ApiError, api, getAccessToken, newIdempotencyKey, refreshAccessToken } from '../../../shared/api/httpClient'
import type { DocumentKind, Processing } from '../lib/documents'

/*
 * 기업 문서(API 6.12 · 6.12-1 · 6.12A, BE1 FE 연동 안내 2.9). 연결된 회원 · 관리자만.
 * 올리기(multipart, Idempotency-Key 필수) · 목록 · 원본 보기 · AI 처리 상태(processing) · 다시 처리(6.12C) · 값 후보 확인(6.13)이 된다. 삭제(6.12B)는 아직 없다(11-06).
 * 원본 보기는 Authorization이 필요해서 <img src> 대신 fetch로 받아 Blob URL로 띄운다(다 쓰면 revoke)
 */
export type ViewStatus = 'ORIGINAL' | 'CONVERSION_PENDING' | 'CONVERSION_PROCESSING' | 'CONVERSION_READY' | 'CONVERSION_FAILED' | 'NOT_SUPPORTED'
export type DocumentView = {
  documentId: string
  displayName: string
  originalName: string
  documentType: DocumentKind
  fileFormat: 'PDF' | 'DOCX' | 'HWPX' | 'HWP' | 'PNG' | 'JPEG' | null
  byteSize: number
  documentStatus: string
  confirmationStatus: 'PENDING' | 'PARTIALLY_CONFIRMED' | 'CONFIRMED' | null
  uploadedBy: { name: string } | null
  uploadedByMe: boolean
  canManage: boolean
  uploadedAt: string
  /** warning: 변환본(CONVERSION_*)일 때 '표 · 기호 · 쪽 나눔이 원문과 다를 수 있다'는 안내 문구, 그 밖에는 null */
  view: { status: ViewStatus; warning?: string | null }
  /** 관리자 변경 재확인(이의제기 인정 뒤)을 기다리는 문서 */
  adminChangeReviewPending?: boolean
  /** 이 문서에서 확인해 지금 회사 정보에 들어가 있는 항목(field: project · certifications)과 회원이 고친 항목 수(11-10) */
  appliedItems?: { itemId: string; field: string; label: string | null }[]
  editedItemCount?: number
  /** AI 처리 상태(6.12-1). processingJobId는 추출 확인(6.13)의 extractionId. 예전 서버는 주지 않는다 */
  processing?: Processing & { processingJobId: string | null; supportTableVersion: string }
}
const path = (companyId: string) => `/companies/${companyId}/documents`

export const listDocumentPage = (companyId: string, cursor?: string | null, signal?: AbortSignal) => {
  const query = new URLSearchParams({ size: '100' })
  if (cursor) query.set('cursor', cursor)
  return api<{ items: DocumentView[]; nextCursor: string | null; hasNext: boolean }>('GET', `${path(companyId)}?${query}`, { signal }).then(r => r.data)
}

/** 목록(한 번에 100건. 그보다 많으면 다음 쪽은 아직 부르지 않음) */
export const listDocuments = (companyId: string) => api<{ items: DocumentView[]; nextCursor: string | null; hasNext: boolean }>('GET', `${path(companyId)}?size=100`).then(({ data }) => data.items)

/** 올리기. 같은 시도(재시도 포함)는 같은 키로 보내야 새 문서가 두 번 생기지 않는다 */
export function uploadDocument(companyId: string, file: Blob, fileName: string, documentType: DocumentKind, displayName: string, idempotencyKey: string) {
  const form = new FormData()
  form.append('file', file, fileName)
  form.append('documentType', documentType)
  form.append('displayName', displayName)
  return api<DocumentView>('POST', path(companyId), { body: form, idempotencyKey }).then(({ data }) => data)
}

/** 값 후보의 칸 하나(6.12-1 extraction). value가 null이면 AI가 못 읽은 칸, reviewReasons가 있으면 확인할 때 주의할 칸 */
export type CandidateField = { value: string | number | null; fieldStatus: string | null; sourceText: string | null; reviewReasons: unknown; rejectedReason: string | null }
/** 후보 하나 = 실적 1건 또는 인증 1건. decidable이 false면 AI가 스스로 뺀 후보(확인할 수 없음), decision은 이미 정한 결과 */
export type Candidate = { candidateId: string; type: 'PROJECT' | 'CERTIFICATION'; aiStatus: string | null; decidable: boolean; decision: 'ACCEPT' | 'CORRECT' | 'REJECT' | null; profileItemId: string | null; fields: Record<string, CandidateField> }
export type DocumentExtraction = { extractionId: string; confirmationStatus: 'PENDING' | 'PARTIALLY_CONFIRMED' | 'CONFIRMED'; candidates: Candidate[] }
/** 상세에만 extraction이 있다(목록에는 없음). processing.status가 CANDIDATES_READY · CONFIRMED · NO_CANDIDATES일 때만 값이 있다 */
export type DocumentDetail = DocumentView & { extraction?: DocumentExtraction | null }
export const getDocument = (companyId: string, documentId: string) => api<DocumentDetail>('GET', `${path(companyId)}/${documentId}`).then(({ data }) => data)

/** 후보 하나의 결정. CORRECT는 고친 칸만, 인증은 ACCEPT · CORRECT에 인증 종류(certType, 6.11 인증 종류) 필수 */
export type CandidateDecision = { candidateId: string; decision: 'ACCEPT' | 'CORRECT' | 'REJECT'; correctedValue?: Record<string, string | number | boolean | null>; certType?: string }
export type ConfirmationResult = { extractionId: string; confirmationStatus: DocumentExtraction['confirmationStatus']; createdProfileItemIds: string[]; dispatchRequestId: string | null }
/**
 * 값 후보 확인(6.13). 일부만 보내면 PARTIAL, [모두 확인 완료]는 FINAL(남은 후보가 있으면 422). 연결 회원이면 누구나.
 * 누를 때마다 새 Idempotency-Key. 회사 정보에 반영되면 warnings에 REANALYSIS_PENDING이 온다
 */
export const confirmExtraction = (companyId: string, documentId: string, extractionId: string, confirmationMode: 'PARTIAL' | 'FINAL', decisions: CandidateDecision[]) =>
  api<ConfirmationResult>('PUT', `${path(companyId)}/${documentId}/extractions/${extractionId}/confirmation`, { body: { confirmationMode, decisions }, idempotencyKey: newIdempotencyKey() })

/** 다시 처리(6.12C, 본문 없음). 올린 본인 · 관리자(canManage)만, 실패한 문서만. 응답 202는 상세와 같은 문서 정보(processing.status PROCESSING) */
export const reprocessDocument = (companyId: string, documentId: string) => api<DocumentView>('POST', `${path(companyId)}/${documentId}/reprocess`).then(({ data }) => data)

/**
 * 원본 내용. PDF · 이미지는 원본 그대로(X-Document-Preview: original), HWPX · DOCX는 변환이 끝나면(CONVERSION_READY) PDF로 바꾼 것(converted, BE1 182).
 * 보기 불가면 409 DOCUMENT_VIEW_NOT_AVAILABLE(JSON, error.details.viewStatus에 지금 상태). 토큰이 만료됐으면 한 번 다시 받는다
 */
export async function fetchDocumentContent(companyId: string, documentId: string): Promise<Blob> {
  const get = () => fetch(`${API_BASE}${path(companyId)}/${documentId}/content`, { credentials: 'include', headers: { ...(getAccessToken() ? { Authorization: `Bearer ${getAccessToken()}` } : {}) } })
  let response = await get().catch(() => { throw new ApiError(0, 'NETWORK_ERROR', '서버에 연결하지 못했습니다. 잠시 후 다시 시도해 주십시오.') })
  if (response.status === 401 && await refreshAccessToken().catch(() => null)) response = await get()
  if (response.ok) return response.blob()
  const json = await response.json().catch(() => null)
  throw new ApiError(response.status, json?.error?.code ?? 'UNKNOWN', json?.error?.message ?? '원본을 불러오지 못했습니다.', { details: json?.error?.details })
}

/** 원본 보기 단추를 살리는 상태: 원본(PDF · 이미지)과 PDF 변환이 끝난 HWPX · DOCX(182) */
export const canViewOriginal = (status: string) => status === 'ORIGINAL' || status === 'CONVERSION_READY'
/** 변환 대기 · 진행 중: 목록을 몇 초마다 다시 불러와 끝나면 단추를 살린다 */
export const isConverting = (status: string) => status === 'CONVERSION_PENDING' || status === 'CONVERSION_PROCESSING'
/** 보기 상태 → 화면 문장(보기 단추를 못 쓸 때) */
export const VIEW_NOTE: Record<ViewStatus, string> = {
  ORIGINAL: '',
  CONVERSION_PENDING: 'PDF로 바꾸는 중입니다. 끝나면 원본을 볼 수 있습니다.',
  CONVERSION_PROCESSING: 'PDF로 바꾸는 중입니다. 끝나면 원본을 볼 수 있습니다.',
  CONVERSION_READY: '',
  CONVERSION_FAILED: 'PDF로 바꾸지 못해 화면에서 볼 수 없습니다.',
  NOT_SUPPORTED: '이 형식은 화면에서 볼 수 없습니다.',
}

/**
 * 문서 삭제(6.12B, BE1). 연결 회원이면 누구나. 지우기 전에 삭제 영향을 먼저 받아 확인창에 보여 준다.
 * removedProfileItems: 이 문서에서 확인해 넣은 값이라 함께 빠지는 회사 정보(label은 실적 제목 · 인증 이름, 없으면 null)
 * keptEditedItemCount: 이 문서에서 왔지만 회원이 고쳐서 남는 항목 수. processingCancelled: AI가 읽는 중이라 삭제하면 처리가 멈추는지
 */
export type DeletionImpact = { documentId: string; removedProfileItems: { itemId: string; field: string; label: string | null }[]; keptEditedItemCount: number; processingCancelled: boolean }
export const getDeletionImpact = (companyId: string, documentId: string) =>
  api<DeletionImpact>('GET', `${path(companyId)}/${documentId}/deletion-impact`).then(({ data }) => data)
/** 삭제. 503 ANALYSIS_INVALIDATION_FAILED면 아무것도 지우지 않은 것(잠시 뒤 다시). 재분석하면 warnings에 REANALYSIS_PENDING */
export const deleteServerDocument = (companyId: string, documentId: string) =>
  api<{ deleted: boolean; invalidatedAnalysisCount: number | null; dispatchRequestId: string | null; removedProfileItemIds: string[] }>('DELETE', `${path(companyId)}/${documentId}`)
