import type { ReactNode } from 'react'
import { LockedBanner } from '../../auth/components/CompanyAccess'

/** 참여 준비 화면의 틀(11-11): 시연과 서버가 같은 머리 · 안내를 쓴다. 다른 건 안에 넣는 데이터뿐 */
export default function PreparationFrame({ children, dialog }: { children: ReactNode; dialog?: ReactNode }) {
  return <div className="workspace-page prepare-page prepare-calendar-page">
    <div id="preparation-list" className="prep-calendar-container">
      <div className="prep-page-heading"><h1 className="page-name">참여 준비</h1></div>
      <LockedBanner what="참여 준비와 공고 저장" />
      {children}
    </div>
    {dialog}
  </div>
}
