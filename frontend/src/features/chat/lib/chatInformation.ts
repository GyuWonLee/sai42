import { ApiError } from '../../../shared/api/httpClient'
import type { InformationDocumentStatus, InformationResponseResult } from '../api/chatApi'

export function informationResponseText(result: InformationResponseResult) {
  if (result.profileApplied === true) return '회사 정보에 반영했습니다. 분석 결과는 다시 확인해 주세요.'
  if (result.statementRecorded === true) return '선택한 정보의 보유·증빙 상태를 기록했습니다. 회사 정보의 기존 값은 유지됩니다.'
  if (result.nextAction === 'DOCUMENT_PROCESSING_AND_CONFIRMATION') return '자료를 연결했습니다. 추출값 확인과 회사 정보 반영은 별도로 진행됩니다.'
  if (result.status === 'DEFERRED') return '나중에 확인하도록 남겼습니다. 회사 정보는 변경하지 않았습니다.'
  if (result.replayed) return '이미 접수한 응답입니다. 현재 회사 정보와 자료 상태를 확인해 주세요.'
  if (result.status === 'ANSWERED') return '응답을 저장했습니다. 회사 정보 반영 여부는 회사 정보에서 확인해 주세요.'
  return '응답을 기록했습니다. 정보 부족 상태는 유지됩니다.'
}

export function informationError(error: unknown) {
  if (error instanceof ApiError) {
    if (error.status === 401) return '로그인 상태를 확인해 주세요.'
    if (error.status === 403) return '회사 연결을 확인한 회원만 정보를 보완할 수 있습니다.'
    if (error.status === 404) return '요청이나 자료에 접근할 수 없습니다. 대화와 자료 목록을 다시 확인해 주세요.'
    if (error.status === 409 || error.status === 412) return '다른 응답이나 최신 회사 정보와 충돌했습니다. 현재 상태를 다시 확인해 주세요.'
    if (error.status === 422) return '입력값과 확인 항목을 확인해 주세요.'
  }
  return '응답 저장 여부를 확인하지 못했습니다. 대화 상태를 다시 확인한 뒤 진행해 주세요.'
}

const labels: Record<string, string> = {
  UPLOADED: '업로드 완료', UPLOADING: '업로드 중', PROCESSING: '처리 중', QUEUED: '대기 중', PENDING: '대기 중',
  NOT_REQUESTED: '시작 전', SUCCEEDED: '완료', FAILED: '실패', CANCELLED: '취소됨',
  CONFIRMED: '확인 완료', PARTIALLY_CONFIRMED: '일부 확인', UNCONFIRMED: '확인 전',
  APPLIED: '반영 완료', PARTIALLY_APPLIED: '일부 반영', NOT_APPLIED: '반영 전',
  NOT_SEPARATELY_RECORDED: '별도 상태 제공 안 됨',
}
export const informationStatusLabel = (status: string) => labels[status] ?? '상태 확인 필요'
export function documentNeedsRefresh(status: InformationDocumentStatus) {
  return ['PENDING', 'PROCESSING', 'QUEUED'].includes(status.extractionStatus)
    || ['PENDING', 'PROCESSING', 'QUEUED'].includes(status.processingStatus)
    || status.profileApplicationStatus === 'PENDING'
}
