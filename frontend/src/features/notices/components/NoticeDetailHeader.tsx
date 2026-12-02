import type { ReactNode } from 'react'

/** lead: 공고명 바로 아래 한 줄 소개(11-12) */
export default function NoticeDetailHeader({ title, identity, facts, alert, status, lead }: { title: string; identity: ReactNode; facts: ReactNode; alert?: ReactNode; status?: ReactNode; lead?: ReactNode }) {
  return <section aria-label="공고 기본정보" className="notice-api-header">
    <header><div className="notice-api-heading-line"><div className="notice-api-identity">{identity}</div>{status}</div><h1 className="page-title">{title}</h1>{lead && <p className="notice-api-lead">{lead}</p>}</header>
    {alert}
    {facts}
  </section>
}

export const NOTICE_DETAIL_TABS = [
  // 11-12: 전체 요약을 첫 탭으로 따로(공고 요약 안에 넣지 않음)
  { value: 'summary', label: '전체 요약' },
  { value: 'overview', label: '공고 내용' },
  { value: 'restrictions', label: '판정 상세' },
  { value: 'files', label: '원문·첨부' },
  { value: 'memos', label: '팀 메모' },
] as const
export type NoticeDetailTab = typeof NOTICE_DETAIL_TABS[number]['value']
