import { ApiError } from '../../../shared/api/httpClient'
import { UserFacingError } from '../../../shared/api/problemPresentation'
import { originalNoticeUrl } from '../api/noticeApi'
import type { NoticeAttachment, OriginalAccess } from '../api/noticeExtrasApi'

export type AttachmentListing = Omit<NoticeAttachment, 'downloadUrl' | 'originalDownloadUrl' | 'expiresAt'>

/** sameContentAs on an old version points to an attachment in the CURRENT version. */
export function distinctHistoricalAttachments<T extends Pick<NoticeAttachment, 'documentId' | 'sameContentAs'>>(files: T[], current: Pick<NoticeAttachment, 'documentId' | 'available'>[]) {
  const availableIds = new Set(current.filter(file => file.available).map(file => file.documentId))
  return files.filter(file => !file.sameContentAs || !availableIds.has(file.sameContentAs))
}

export function attachmentViewLabel(status: string | null | undefined) {
  const labels: Record<string, string> = {
    ORIGINAL: '원본 보기 가능',
    CONVERSION_PENDING: '변환 후 보기',
    CONVERSION_PROCESSING: '변환 중',
    CONVERSION_READY: '미리보기 준비됨',
    CONVERSION_FAILED: '미리보기 변환 실패',
    NOT_SUPPORTED: '미리보기 미지원',
  }
  return status && Object.hasOwn(labels, status) ? labels[status] : null
}

/** Keep temporary download credentials out of UI state. */
export function originalMetadata(access: OriginalAccess) {
  const attachments = access.attachments.map(({ downloadUrl: _url, originalDownloadUrl: _originalUrl, expiresAt: _expires, ...file }) => file)
  return { ...access, attachments }
}

/** An old version must never download the current version's file instead. */
export async function resolveNoticeDownload(
  client: { original: (noticeId: string, signal?: AbortSignal) => Promise<OriginalAccess> },
  noticeId: string, versionId: string, documentId: string, signal?: AbortSignal,
  updateListing?: (listing: ReturnType<typeof originalMetadata>) => void,
) {
  const access = await client.original(noticeId, signal)
  signal?.throwIfAborted()
  if (access.noticeVersionId !== versionId) throw new ApiError(412, 'NOTICE_VERSION_CHANGED', '공고가 변경되었습니다. 최신 공고를 다시 열어 주세요.')
  updateListing?.(originalMetadata(access))
  const file = access.attachments.find(file => file.documentId === documentId)
  if (!file) throw new UserFacingError('이 첨부는 현재 공고에서 더 이상 제공되지 않습니다.')
  const url = originalNoticeUrl(file.downloadUrl)
  if (!file.available || !url) throw new UserFacingError('원본 파일을 내려받을 수 없습니다.')
  return { url, name: file.originalName }
}
