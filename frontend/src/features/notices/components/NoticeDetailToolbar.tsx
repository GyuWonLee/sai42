import type { ReactNode } from 'react'

/** Keeps the announcement identity visible while its detail cards change. */
export default function NoticeDetailToolbar({ title, back, preview = false, showTitle = true, controls, verdict }: {
  title: string
  back: ReactNode
  preview?: boolean
  showTitle?: boolean
  controls?: ReactNode
  /** 공고명 옆 판정 · 분석하기(11-11) */
  verdict?: ReactNode
}) {
  return <nav className="notice-api-toolbar notice-detail-toolbar" aria-label="공고 위치">
    <div className="notice-context-back">{back}</div>
    {showTitle && <p className="notice-context-title" aria-current="page" title={title}>{title}</p>}
    {showTitle && verdict && <div className="notice-context-verdict">{verdict}</div>}
    {controls}
    {preview && !controls && <span className="notice-context-preview" role="note">예시 데이터</span>}
  </nav>
}
