import { ApiError } from './httpClient'

/** Copy authored by the frontend, rather than an arbitrary server/error message. */
export class UserFacingError extends Error {}

const fieldGuidance: Record<string, string> = {
  title: '항목 이름은 1~200자로 입력해 주세요.',
  description: '설명은 2,000자 이내로 입력해 주세요.',
  body: '메모는 1~2,000자로 입력해 주세요.',
  dueAt: '항목 기한을 확인해 주세요.',
  keyword: '검색어는 100자 이내로 입력해 주세요.',
  deadlineFrom: '검색 시작일을 확인해 주세요.',
  deadlineTo: '검색 종료일을 확인해 주세요.',
  documentId: '연결할 자료를 다시 선택해 주세요.',
  assigneeUserId: '현재 기업에 연결된 담당자를 선택해 주세요.',
  version: '최신 내용을 불러온 뒤 다시 시도해 주세요.',
}

/** Opt-in presentation for notices/preparation. The original error stays intact for diagnostics. */
export function problemPresentation(error: Error, fallback: string) {
  let message = error instanceof UserFacingError ? error.message : fallback
  let details: string[] = []
  if (error instanceof ApiError) {
    if (error.code === 'NOTICE_VERSION_CHANGED') message = '공고가 변경되었습니다. 최신 공고를 다시 열어 주세요.'
    else if (error.code === 'AFFILIATION_VERIFICATION_REQUIRED' || error.code === 'COMPANY_ACCESS_DENIED') message = '회사 연결을 확인한 뒤 이용할 수 있습니다.'
    else if (error.status === 0) message = '연결이 원활하지 않습니다. 잠시 후 다시 시도해 주세요.'
    else if (error.status === 401) message = '로그인이 만료되었습니다. 다시 로그인해 주세요.'
    else if (error.status === 403) message = '이 작업을 수행할 권한이 없습니다. 회사 관리자에게 확인해 주세요.'
    else if (error.status === 404) message = '항목을 찾을 수 없습니다. 목록을 새로 확인해 주세요.'
    else if (error.status === 409) message = '현재 상태에서는 처리할 수 없습니다. 최신 내용을 확인해 주세요.'
    else if (error.status === 412) message = '다른 변경 사항이 있습니다. 최신 내용을 확인한 뒤 다시 시도해 주세요.'
    else if (error.status === 422) {
      message = '입력 내용을 확인해 주세요.'
      details = [...new Set(error.fieldErrors.map(field => fieldGuidance[field.field]).filter(Boolean))]
    } else if (error.status === 429) message = '요청이 많아 잠시 기다려야 합니다. 잠시 후 다시 시도해 주세요.'
  }
  return { message, details }
}
