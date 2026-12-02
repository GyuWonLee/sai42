import type { ReactNode } from 'react'
import { Bookmark, Eye, EyeOff } from 'lucide-react'

/**
 * 공고 상세 맨 위 공고명 줄의 단추(11-11 B안): 공고 저장 · 추천에서 숨기기는 테두리 없는 아이콘, 참여 준비만 채운 글자 단추.
 * 모든 탭에서 보인다. 시연과 서버가 같이 쓰고, 상태와 누를 때 할 일만 바깥에서 넣는다
 */
export default function NoticeActionBar({ saved, hidden, prepareLabel, saveDisabled, hideDisabled, prepareDisabled, title, onSave, onHide, onPrepare, children }: {
  saved: boolean
  hidden: boolean
  prepareLabel: string
  saveDisabled?: boolean
  hideDisabled?: boolean
  prepareDisabled?: boolean
  /** 막혀 있을 때 마우스를 올리면 보일 까닭 */
  title?: string
  onSave: () => void
  onHide: () => void
  onPrepare: () => void
  /** 신청 단위 고르기 · 오류: 단추 아래 줄에 */
  children?: ReactNode
}) {
  const saveLabel = saved ? '저장 해제' : '공고 저장'
  const hideLabel = hidden ? '숨김 해제' : '추천에서 숨기기'
  return <div className="notice-top-actions">
    <button type="button" className="notice-top-icon" aria-pressed={saved} aria-label={saveLabel} title={title ?? saveLabel} disabled={saveDisabled} onClick={onSave}>
      <Bookmark size={19} fill={saved ? 'currentColor' : 'none'} aria-hidden />
    </button>
    <button type="button" className="notice-top-icon" aria-pressed={hidden} aria-label={hideLabel} title={title ?? hideLabel} disabled={hideDisabled} onClick={onHide}>
      {hidden ? <EyeOff size={19} aria-hidden /> : <Eye size={19} aria-hidden />}
    </button>
    {/* 휴대폰 너비에서는 '참여 '를 빼고 짧게 */}
    <button type="button" className="notice-top-primary" title={title} disabled={prepareDisabled} onClick={onPrepare}>
      <span className="notice-top-primary-lead">{prepareLabel.startsWith('참여 ') ? '참여 ' : ''}</span>{prepareLabel.replace(/^참여 /, '')}
    </button>
    {children && <div className="notice-top-actions-extra">{children}</div>}
  </div>
}
