import { useMemo } from 'react'
import { useSearchParams } from 'react-router'
import { Link } from '../../../shared/motion/NavigationMotion'
import { NoticeApiError, formatNoticeAmount, type NoticeAmount } from '../api/noticeApi'
import { isNoticeApiPreview, liveNotices, previewNoticeGateway } from '../api/noticeRuntime'

export function useNoticeGateway() {
  const [params] = useSearchParams()
  const preview = isNoticeApiPreview(params)
  const scenario = params.get('scenario') ?? ''
  const gateway = useMemo(() => preview ? previewNoticeGateway(scenario) : liveNotices, [preview, scenario])
  return { gateway, preview }
}

export function NoticePreviewLabel() {
  return <p className="notice-api-preview" role="note">API 응답 미리보기 · 예시 데이터</p>
}

export function NoticeAmountText({ amount }: { amount: NoticeAmount | null }) {
  const display = formatNoticeAmount(amount)
  return <span className={`notice-api-amount${amount === null ? ' is-missing' : ''}`} aria-label={amount === null ? '금액 확인 전' : undefined}><span>{display.value}{display.unit && <span className="notice-amount-unit">{/^[억만]/.test(display.unit) ? display.unit : ' ' + display.unit}</span>}</span>{display.note && <small>{display.note}</small>}</span>
}

export function NoticeQueryError({ error, retry }: { error: Error; retry: () => void }) {
  const loginRequired = error instanceof NoticeApiError && error.status === 401
  return <div className="notice-api-state" role="alert"><p>{error instanceof NoticeApiError ? error.message : '공고를 불러오지 못했습니다. 다시 시도해 주세요.'}</p><div>
    <button type="button" onClick={retry}>다시 시도</button>
    {loginRequired && <Link to="/login">로그인</Link>}
  </div></div>
}
