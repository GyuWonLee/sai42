import type { Notice } from '../../notices/data/notices'
import { matchesRequirement, noticeDocuments } from '../../preparation/lib/documentRequirements'

/**
 * 자료 종류(API 6.12 documentType 다섯 가지). 올릴 때 하나를 고르고, 올린 뒤에는 바꾸지 않는다.
 * API에는 올린 뒤 고치는 기능(이름 · 종류 · 유효기간 · 메모 · 공고 연결 · 원본 교체)과 내려받기가 없다.
 * 공고와의 연결은 자료가 아니라 준비 항목에서 한다(API PRE-003A 보관 자료 수동 연결)
 */
export type DocumentKind = 'PROJECT_EVIDENCE' | 'CERTIFICATE' | 'PORTFOLIO' | 'FINANCIAL' | 'OTHER'
export const DOCUMENT_KINDS: { id: DocumentKind; label: string }[] = [
  { id: 'PROJECT_EVIDENCE', label: '실적 증빙' }, { id: 'CERTIFICATE', label: '인증서' }, { id: 'PORTFOLIO', label: '포트폴리오' },
  { id: 'FINANCIAL', label: '재무' }, { id: 'OTHER', label: '기타' },
]
/**
 * 자동으로 읽는 자료(11-05 BE1 '기업 문서 지원 범위 · 상태 정리' 수정본).
 * 종류: 실적 증빙 · 인증서만(재무 · 포트폴리오 · 기타는 보관만).
 * 형식: 텍스트 PDF · DOCX · HWPX · HWP만 '읽는 중'으로 안내한다. PNG · JPEG는 운영 지원 확정 전이라 약속하지 않는다.
 * 스캔 PDF는 화면에서 구별할 수 없어 PDF로 다루고, 서버가 추출 실패 사유를 주면 그 값으로 바꾼다
 */
const AUTO_KINDS: DocumentKind[] = ['PROJECT_EVIDENCE', 'CERTIFICATE']
const AUTO_FORMATS = /\.(pdf|docx|hwpx|hwp)$/i
export const readsAutomatically = (file: { kind: DocumentKind; name: string }) => AUTO_KINDS.includes(file.kind) && AUTO_FORMATS.test(file.name)
/**
 * 값을 직접 넣는 곳(API 6.12-1 processing.directInputSection, 11-05 BE1).
 * 실적 증빙 → 실적(PERFORMANCE), 인증서 → 등록·인증(PROCUREMENT), 재무 → 재무(FINANCE).
 * 포트폴리오 · 기타는 서버가 null을 준다: 넣을 칸이 없어 보관만 한다
 */
export type DirectInputSection = 'PERFORMANCE' | 'PROCUREMENT' | 'FINANCE'
const SECTION_OF: Partial<Record<DocumentKind, DirectInputSection>> = { PROJECT_EVIDENCE: 'PERFORMANCE', CERTIFICATE: 'PROCUREMENT', FINANCIAL: 'FINANCE' }
const DIRECT_INPUT: Record<DirectInputSection, { to: string; label: string }> = {
  PERFORMANCE: { to: '/company?tab=records', label: '실적 입력' },
  PROCUREMENT: { to: '/company?tab=procurement', label: '인증 정보 입력' },
  FINANCE: { to: '/company?tab=finance', label: '재무 정보 입력' },
}
export const manualInputAt = (kind: DocumentKind) => { const section = SECTION_OF[kind]; return section ? DIRECT_INPUT[section] : undefined }
/** 자동으로 읽지 않는 자료의 안내 한 줄. 올리기 전 · 올린 뒤 · 자료 창에서 같은 말을 쓴다 */
export function manualNote(file: { kind: DocumentKind; name: string }) {
  if (readsAutomatically(file)) return undefined
  if (file.kind === 'FINANCIAL') return '재무 서류는 보관만 하고 숫자를 자동으로 읽지 않습니다. 매출 · 자본 같은 값은 재무 탭에 직접 넣어 주십시오.'
  if (AUTO_KINDS.includes(file.kind)) return '사진 파일(PNG · JPEG)은 아직 자동으로 읽지 않습니다. PDF로 올리거나 값을 직접 넣어 주십시오.'
  if (file.kind === 'OTHER') return '기타 자료는 보관만 합니다. 공고에 낼 서류라면 참여 준비에서 골라 쓸 수 있습니다.'
  return '포트폴리오는 보관만 하고 자동으로 읽지 않습니다.'
}
export const kindLabel = (kind: DocumentKind) => DOCUMENT_KINDS.find(k => k.id === kind)?.label ?? '기타'
/**
 * 자료 처리(API 6.12 · 6.13): 올리면 처리 중 → 끝나면 AI가 읽은 값(추출값) 확인, 실패하면 다시 시도.
 * 추출값은 하나씩 반영 · 수정 · 제외하고, 일부만 저장(PARTIAL)하거나 모두 정해 확인 완료(FINAL)한다.
 * processing이 없으면 처리가 끝난 예전 자료로 본다. 준비 메모(draftText)는 앱 안 메모라 처리하지 않는다
 */
export type ProcessingState = 'processing' | 'failed' | 'done'
/**
 * 처리 상태(API 6.12-1 processing, 11-05 BE1). 화면은 status와 nextAction만 보고 무엇을 보여 줄지 정한다.
 * 서버 자료는 서버 값을 그대로 쓰고, 시연 자료는 화면 안 흉내(processing · extraction)를 같은 모양으로 바꿔 쓴다
 */
// 11-11 BE1(222): WAITING = GMS 예산 때문에 자동 추출을 잠시 기다림. 한도가 풀리면 서버가 이어서 처리, 그동안 nextAction은 DIRECT_INPUT
export type ProcessingStatus = 'PROCESSING' | 'WAITING' | 'CANDIDATES_READY' | 'CONFIRMED' | 'NO_CANDIDATES' | 'UNSUPPORTED' | 'FAILED'
export type Processing = {
  status: ProcessingStatus
  nextAction: 'NONE' | 'CONFIRM_VALUES' | 'DIRECT_INPUT' | 'REPROCESS'
  /** 대기 · 미지원 · 실패 사유 코드. 실패 사유는 여러 가지라 코드별 문구 대신 [다시 읽기]만 보여 준다.
   *  대기(WAITING): GMS_DAILY_LIMIT(오늘 한도, 내일 이어서) · GMS_TOTAL_LIMIT · GMS_PRICE_NOT_SET(운영 설정 대기, 언제 풀릴지 모름) */
  reason: string | null
  directInputSection: DirectInputSection | null
  candidateCount: number | null
}
export type ValueDecision = 'accept' | 'correct' | 'reject'
export type ExtractedValue = { id: string; label: string; value: string; evidence: string; decision?: ValueDecision; corrected?: string }
export type Extraction = { id: string; status: 'pending' | 'partial' | 'confirmed'; values: ExtractedValue[] }
// name은 올릴 때 보내는 표시 이름(displayName). 준비 메모(draftText)는 앱 안 메모라 공고 하나(noticeId)에 붙는다
// remote: 서버에 올린 자료(서버 계정). 내용은 받지 않고(file은 빈 Blob) 원본 보기를 누를 때 받는다
export type RemoteDocument = { documentId: string; viewStatus: string; viewWarning?: string | null; reviewPending?: boolean; appliedItems?: { itemId: string; field: string; label: string | null }[]; editedItemCount?: number; canManage: boolean; uploadedBy: string | null; processing?: Processing }
export type WorkspaceDocument = { id: string; name: string; file: Blob; kind: DocumentKind; updatedAt: string; reviewedAt?: string; /** 시연 자료의 자동 추출 대기 사유(서버 WAITING 흉내) */ waitReason?: string; draftText?: string; noticeId?: string; processing?: ProcessingState; attempts?: number; extraction?: Extraction; remote?: RemoteDocument }
/** 파일 이름으로 종류를 미리 고른다. 올리기 전에 회사가 바꿀 수 있다 */
export function inferKind(name: string): DocumentKind {
  if (/실적|수행|계약서/.test(name)) return 'PROJECT_EVIDENCE'
  if (/재무|신용|손익|대차/.test(name)) return 'FINANCIAL'
  // 사업자등록증 · 납세 · 4대보험 완납 · 재직 증명은 공고에 내는 제출 서류(기타). '등록증 · 증명서'라는 말 때문에 인증서로 고르지 않게 먼저 본다(11-09)
  if (/사업자등록증|납세|완납|재직/.test(name)) return 'OTHER'
  if (/등록증|인증|확인서|증명서|신고|isms/i.test(name)) return 'CERTIFICATE'
  if (/포트폴리오|소개서|제안|요약서/.test(name)) return 'PORTFOLIO'
  return 'OTHER'
}
/**
 * PDF · DOCX · HWPX · HWP · PNG · JPEG, 파일당 20MB. 서버가 내용으로 판별하고 HWP5는 SDK 워커로 읽는다.
 */
export const ACCEPTED_FILES = '.pdf,.docx,.hwpx,.png,.jpg,.jpeg,.hwp'
export const MAX_FILE_MB = 20
/** 파일 하나의 문제(없으면 null). 형식이 틀리면 415, 크기가 넘으면 413으로 서버가 거절하는 것을 미리 막는다 */
export function fileIssue(file: Pick<File, 'size' | 'name'>) {
  if (!/\.(pdf|docx|hwpx|hwp|png|jpe?g)$/i.test(file.name)) return `${file.name}: PDF·DOCX·HWPX·HWP·PNG·JPEG 파일만 올릴 수 있습니다.`
  if (file.size === 0) return `${file.name}: 비어 있는 파일입니다.`
  if (file.size > MAX_FILE_MB * 1024 * 1024) return `${file.name}: ${MAX_FILE_MB}MB를 넘는 파일입니다.`
  return null
}
export function validateFiles(files: Pick<File, 'size' | 'name'>[]) {
  if (!files.length) throw new Error('파일을 선택해 주십시오.')
  if (files.length > 20) throw new Error('한 번에 20개까지 고를 수 있습니다.')
  const issue = files.map(fileIssue).find(Boolean)
  if (issue) throw new Error(issue)
}
export function fileStatus(file: WorkspaceDocument) {
  if (file.draftText !== undefined) return '편집 중인 준비 메모'
  const server = file.remote?.processing?.status
  if (file.processing === 'processing' || server === 'PROCESSING') return '처리 중'
  if (file.processing === 'failed' || server === 'FAILED') return '처리 실패'
  if (file.waitReason || server === 'WAITING') return '자동 추출 대기'
  if (file.reviewedAt || server === 'CONFIRMED') return '직접 확인 완료'
  return file.extraction?.status === 'partial' ? '일부 확인' : '내용 확인 필요'
}

/** 자료의 처리 상태. 준비 메모와, 처리 상태를 아직 주지 않는 서버 자료는 null */
export const documentSecurityReason = (reason: string | null | undefined): 'MASKING_UNSUPPORTED' | 'TRANSMISSION_SECURITY_REJECTED' | null => {
  if (!reason) return null
  if (['MASKING_UNSUPPORTED', 'SECURITY_UNCLASSIFIED_INPUT', 'SECURITY_BUSINESS_VALUE_AMBIGUOUS', 'SECURITY_TABLE_METADATA'].includes(reason)) return 'MASKING_UNSUPPORTED'
  return reason === 'TRANSMISSION_SECURITY_REJECTED' || reason.startsWith('SECURITY_') ? 'TRANSMISSION_SECURITY_REJECTED' : null
}

export function processingOf(file: WorkspaceDocument): Processing | null {
  if (file.draftText !== undefined) return null
  if (file.remote) {
    const processing = file.remote.processing
    const reason = documentSecurityReason(processing?.reason)
    if (processing && reason && (processing.status === 'FAILED' || processing.status === 'UNSUPPORTED')) {
      return { ...processing, status: 'UNSUPPORTED', reason, nextAction: 'DIRECT_INPUT', directInputSection: SECTION_OF[file.kind] ?? null }
    }
    return processing ?? null
  }
  const section = SECTION_OF[file.kind] ?? null
  const make = (status: ProcessingStatus, nextAction: Processing['nextAction'], extra: Partial<Processing> = {}): Processing =>
    ({ status, nextAction, reason: null, directInputSection: nextAction === 'DIRECT_INPUT' ? section : null, candidateCount: null, ...extra })
  if (file.processing === 'processing') return make('PROCESSING', 'NONE')
  if (file.processing === 'failed') return make('FAILED', 'REPROCESS', { reason: 'PARSE_FAILED' })
  if (file.waitReason) return make('WAITING', 'DIRECT_INPUT', { reason: file.waitReason })
  // 자동으로 읽지 않는 종류 · 형식(서버도 처리를 마치면 UNSUPPORTED로 준다)
  if (!readsAutomatically(file)) return make('UNSUPPORTED', 'DIRECT_INPUT', { reason: AUTO_KINDS.includes(file.kind) ? 'OCR_UNAVAILABLE' : 'DOCUMENT_TYPE_UNSUPPORTED' })
  if (!file.extraction?.values.length) return make('NO_CANDIDATES', 'DIRECT_INPUT')
  // 시연 자료는 문서 하나에 후보(실적 1건 · 인증 1건) 하나
  if (file.reviewedAt || file.extraction.status === 'confirmed') return make('CONFIRMED', 'NONE', { candidateCount: 1 })
  return make('CANDIDATES_READY', 'CONFIRM_VALUES', { candidateCount: 1 })
}
/** 직접 입력으로 보낼 곳(nextAction이 DIRECT_INPUT이고 넣을 칸이 있을 때만) */
export const directInputAt = (processing: Processing | null) =>
  processing?.nextAction === 'DIRECT_INPUT' && processing.directInputSection ? DIRECT_INPUT[processing.directInputSection] : undefined
/** 자동으로 채우지 못한 까닭 한 줄(미지원 · 후보 없음). 종류 때문이면 올리기 전 안내와 같은 말을 쓴다 */
export function processingNote(file: WorkspaceDocument, processing: Processing) {
  const securityReason = documentSecurityReason(processing.reason)
  if (securityReason === 'MASKING_UNSUPPORTED') return '이 자료의 이름·기업명·주소를 안전하게 가릴 수 없어 자동으로 처리하지 않았습니다. 필요한 값은 직접 입력해 주세요.'
  if (securityReason === 'TRANSMISSION_SECURITY_REJECTED') return '안전한 자동 처리를 확인할 수 없어 중단했습니다. 같은 자료는 다시 읽을 수 없습니다. 필요한 값은 직접 입력해 주세요.'
  if (processing.status === 'WAITING') return processing.reason === 'GMS_DAILY_LIMIT'
    ? '오늘 자동으로 읽을 수 있는 양을 다 써서 내일 이어서 읽습니다. 기다리지 않으려면 필요한 값을 직접 넣어 주십시오.'
    : '자동으로 읽기를 잠시 기다리는 중입니다. 언제 다시 읽을지 아직 알 수 없어, 필요한 값은 직접 넣어 주십시오.'
  // 11-11 BE1(222) 추가 미지원 사유: 모두 직접 입력 안내
  if (processing.reason === 'GMS_CALL_ESTIMATE_OVER_LIMIT') return '문서가 너무 커서 자동으로 읽지 않습니다. 필요한 값은 직접 넣어 주십시오.'
  if (processing.reason === 'GMS_DOCUMENT_BUDGET_REACHED') return '이 문서는 자동으로 읽을 수 있는 양을 넘었습니다. 필요한 값은 직접 넣어 주십시오.'
  // BE1 6.12-1: 여러 번 읽어 봤지만 끝내 값을 받지 못해 더 시도하지 않음
  if (processing.reason === 'MODEL_CALL_LIMIT_REACHED') return '자동으로 값을 가져오지 못했습니다. 필요한 값은 직접 넣어 주십시오.'
  if (processing.reason === 'GMS_ESTIMATE_UNAVAILABLE') return '이 문서는 자동으로 읽을 수 있는지 미리 확인하지 못해 읽지 않았습니다. 필요한 값은 직접 넣어 주십시오.'
  if (processing.status === 'NO_CANDIDATES') return '자료를 읽었지만 넣을 값을 찾지 못했습니다. 필요한 값은 직접 넣어 주십시오.'
  if (processing.reason === 'FILE_FORMAT_UNSUPPORTED') return '이 파일 형식은 자동으로 읽지 않습니다. 필요한 값은 직접 넣어 주십시오.'
  if (processing.reason === 'NO_READABLE_TEXT') return '글자를 찾지 못한 파일(스캔본 등)이라 자동으로 읽지 못했습니다. 필요한 값은 직접 넣어 주십시오.'
  if (processing.reason === 'PARSE_FAILED') return '파일 내용을 읽지 못했습니다. 필요한 값은 직접 넣어 주십시오.'
  return manualNote({ kind: file.kind, name: processing.reason === 'OCR_UNAVAILABLE' ? '사진.png' : file.name }) ?? '이 자료는 자동으로 읽지 않습니다.'
}

/**
 * AI가 읽은 값(시연용). 실제로는 FastAPI가 원문 위치와 함께 후보를 돌려준다(API 9.3).
 * 재무 서류는 값을 읽지 않는다(11-05: 재무제표 읽기는 MVP 이후)
 */
export function mockExtraction(file: Pick<WorkspaceDocument, 'kind'>): Extraction {
  const id = crypto.randomUUID()
  const values = (rows: [string, string, string][]) => rows.map(([label, value, evidence], i) => ({ id: `v${i + 1}`, label, value, evidence }))
  const byKind: Partial<Record<DocumentKind, [string, string, string][]>> = {
    CERTIFICATE: [['업체명', '(주)포티투마루', '1쪽 · 상호'], ['등록 분야', '소프트웨어 개발 · 컴퓨터 관련 서비스', '1쪽 · 등록 업종'], ['유효기간', '2027-03-31', '1쪽 · 유효기간']],
    PROJECT_EVIDENCE: [['사업명', '지능형 상담 시스템 구축', '1쪽 · 용역명'], ['발주처', '국민건강보험공단', '1쪽 · 발주기관'], ['계약금액', '410,000,000원', '1쪽 · 계약금액'], ['수행 기간', '2025-01-02 ~ 2025-09-30', '1쪽 · 용역기간']],
  }
  return { id, status: 'pending', values: values(byKind[file.kind] ?? []) }
}

/**
 * 예시 회사 자료함(11-05, 시연용): 비어 있으면 빈 화면 대신 종류마다 한두 개.
 * 실적 증빙 하나는 확인 전(나라장터 실적과 같은 사업 → 실적 탭에서 '같은 사업' 안내), 하나는 공공 자료에 없는 민간 실적을 반영한 상태.
 * 인증서 하나는 확인 전(자료함 창에서 확인), 재무제표 · 포트폴리오 · 기타는 보관만(자동으로 읽지 않음, 11-05 BE1)
 */
export function sampleDocuments(): WorkspaceDocument[] {
  const pdf = new Blob(['사이42 예시 자료'], { type: 'application/pdf' })
  const values = (rows: [string, string, string][], decision?: ValueDecision) => rows.map(([label, value, evidence], i) => ({ id: `v${i + 1}`, label, value, evidence, ...(decision ? { decision } : {}) }))
  const at = (day: string) => `2026-10-${day}T10:00:00+09:00`
  return [
    { id: 'sample-evidence-nhis', name: '실적증명서_국민건강보험공단_지능형상담_2025.pdf', file: pdf, kind: 'PROJECT_EVIDENCE', updatedAt: at('20'), processing: 'done', attempts: 1, extraction: { id: 'sample-ex-nhis', status: 'pending', values: values([['사업명', '지능형 상담 시스템 구축', '1쪽 · 용역명'], ['발주처', '국민건강보험공단', '1쪽 · 발주기관'], ['계약금액', '410,000,000원', '1쪽 · 계약금액'], ['수행 기간', '2025-02-03 ~ 2025-09-30', '1쪽 · 용역기간']]) } },
    { id: 'sample-evidence-bank', name: '실적증명서_한빛금융_사내문서검색_2024.pdf', file: pdf, kind: 'PROJECT_EVIDENCE', updatedAt: at('08'), reviewedAt: at('08'), processing: 'done', attempts: 1, extraction: { id: 'sample-ex-bank', status: 'confirmed', values: values([['사업명', '사내 문서 검색 고도화', '1쪽 · 사업명'], ['발주처', '(주)한빛금융', '1쪽 · 발주처'], ['계약금액', '180,000,000원', '1쪽 · 계약금액'], ['수행 기간', '2024-04-01 ~ 2024-10-31', '1쪽 · 수행기간']], 'accept') } },
    { id: 'sample-cert-isms', name: 'ISMS-P_인증서_2024.pdf', file: pdf, kind: 'CERTIFICATE', updatedAt: at('17'), processing: 'done', attempts: 1, extraction: { id: 'sample-ex-isms', status: 'pending', values: values([['인증명', 'ISMS-P(정보보호 및 개인정보보호 관리체계)', '1쪽 · 인증명'], ['인증 범위', 'AI 문서 검색 서비스 운영', '1쪽 · 인증범위'], ['유효기간', '2027-05-14', '1쪽 · 유효기간']]) } },
    { id: 'sample-cert-g2b', name: '조달청_경쟁입찰참가자격등록증.pdf', file: pdf, kind: 'CERTIFICATE', updatedAt: at('02'), reviewedAt: at('02'), processing: 'done', attempts: 1, extraction: { id: 'sample-ex-g2b', status: 'confirmed', values: values([['업체명', '(주)포티투마루', '1쪽 · 상호'], ['등록 분야', '소프트웨어 개발 · 컴퓨터 관련 서비스', '1쪽 · 등록 업종'], ['유효기간', '2027-03-31', '1쪽 · 유효기간']], 'accept') } },
    // 11-11: 자동 추출 대기(WAITING · 오늘 한도) 예시. 기다리는 동안 직접 입력으로 안내
    { id: 'sample-evidence-waiting', name: '실적증명서_한국도로공사_민원챗봇_2025.pdf', file: pdf, kind: 'PROJECT_EVIDENCE', updatedAt: at('22'), waitReason: 'GMS_DAILY_LIMIT' },
    { id: 'sample-finance-2025', name: '2025_재무제표.pdf', file: pdf, kind: 'FINANCIAL', updatedAt: at('15') },
    { id: 'sample-portfolio', name: '회사소개서_2026.pdf', file: pdf, kind: 'PORTFOLIO', updatedAt: at('05') },
    { id: 'sample-other-bizreg', name: '사업자등록증_사본.pdf', file: pdf, kind: 'OTHER', updatedAt: at('01') },
  ]
}

/**
 * 지우기 전에 보여 줄 영향(API deletion-impact): 확인을 마친 자료는 판정 근거가 되므로, 이 자료로 판정한 공고의 결과가 무효가 된다.
 * 확인 전 자료(첨부만 한 것)는 판정에 쓰지 않았으니 결과가 바뀌지 않는다. 준비 항목에 연결한 수도 함께 센다
 */
export function deletionImpact(file: WorkspaceDocument, notices: Notice[], links: Record<string, Record<string, string[]>> = {}) {
  const judged = file.reviewedAt ? notices.filter(n => noticeDocuments(n).some(r => r.common && matchesRequirement(file, r))) : []
  const linkedItems = Object.values(links).reduce((sum, items) => sum + Object.values(items).filter(ids => ids.includes(file.id)).length, 0)
  return { judged, linkedItems }
}

function transaction<T>(scope: string, mode: IDBTransactionMode, run: (store: IDBObjectStore, done: (value: T) => void) => void): Promise<T> {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(`sai42.procurement.documents.${encodeURIComponent(scope)}`, 1)
    let settled = false
    const fail = () => { settled = true; reject(new Error('자료 저장소를 열거나 저장하지 못했습니다. 브라우저 저장 공간을 확인해야 합니다.')) }
    request.onupgradeneeded = () => request.result.createObjectStore('documents', { keyPath: 'id' })
    request.onerror = fail
    request.onblocked = fail
    request.onsuccess = () => {
      const database = request.result
      if (settled) { database.close(); return }
      database.onversionchange = () => database.close()
      const tx = database.transaction('documents', mode)
      let result: T
      tx.oncomplete = () => { database.close(); resolve(result) }
      tx.onerror = tx.onabort = () => { database.close(); fail() }
      try { run(tx.objectStore('documents'), value => { result = value }) } catch (error) { tx.abort(); reject(error) }
    }
  })
}
// 예전 화면에서 저장한 자료(분류 12가지 · 사용 범위 · 유효기간 · 메모)는 API 모양으로 바꿔 읽는다
const LEGACY_KINDS: Record<string, DocumentKind> = { registration: 'CERTIFICATE', sme: 'CERTIFICATE', isms: 'CERTIFICATE', production: 'CERTIFICATE', performance: 'PROJECT_EVIDENCE', financial: 'FINANCIAL', proposal: 'PORTFOLIO' }
type LegacyDocument = WorkspaceDocument & { common?: boolean; noticeIds?: string[]; expiresOn?: string; note?: string; qualificationNames?: string[] }
function normalize({ common: _common, noticeIds, expiresOn: _expiresOn, note: _note, qualificationNames: _names, ...file }: LegacyDocument): WorkspaceDocument {
  const kind = DOCUMENT_KINDS.some(k => k.id === file.kind) ? file.kind : LEGACY_KINDS[file.kind] ?? 'OTHER'
  return { ...file, kind, ...(file.draftText !== undefined && !file.noticeId && noticeIds?.[0] ? { noticeId: noticeIds[0] } : {}) }
}
export const readDocuments = (scope: string) => transaction<WorkspaceDocument[]>(scope, 'readonly', (store, done) => {
  const request = store.getAll(); request.onsuccess = () => done((request.result as LegacyDocument[]).map(normalize))
})
export const saveDocuments = (scope: string, files: WorkspaceDocument[]) => transaction<void>(scope, 'readwrite', (store, done) => { files.forEach(file => store.put(file)); done() })
export const deleteDocument = (scope: string, id: string) => transaction<void>(scope, 'readwrite', (store, done) => { store.delete(id); done() })
/** 준비 메모 내려받기(.md). 앱 안 메모라 지금 편집 중인 내용까지 받는다. 올린 자료는 API에 내려받기가 없어 받지 않는다 */
export function downloadMemo(file: Pick<WorkspaceDocument, 'name' | 'draftText'>) {
  const content = new Blob([file.draftText ?? ''], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(content), link = document.createElement('a')
  link.href = url; link.download = file.name; link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1500)
}
