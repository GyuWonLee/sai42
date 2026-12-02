import { ArrowRight, Check } from 'lucide-react'
import type { Notice } from '../data/notices'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { useNavigate } from '../../../shared/motion/NavigationMotion'
import NoticeReviewPopover from './NoticeReviewPopover'
import { Button } from '../../../shared/ui/Button'
import { showVerifyPrompt } from '../../auth/lib/verificationPrompt'

/** Preparation stays available on hover, focus or click without a permanent banner. */
export default function NoticePreparationAction({ notice }: { notice: Notice }) {
  const { preparing, submitted, togglePrepare } = useStore()
  const { locked, note } = useAccess()
  const navigate = useNavigate()
  const start = () => {
    if (locked) return showVerifyPrompt('참여 준비')
    if (notice.cancelled) return
    if (!preparing.includes(notice.id) && !submitted.includes(notice.id)) togglePrepare(notice.id)
    navigate('/prepare?notice=' + notice.id)
  }
  return <NoticeReviewPopover label="참여 준비" className="notice-preparation-trigger" trigger={<><Check size={20} aria-hidden />자격 충족<ArrowRight size={16} aria-hidden /></>}>
    <div className="notice-preparation-content">
      <p>{notice.stage === '사전규격' ? '본공고 전 준비' : '제출 서류 준비'}</p>
      <Button variant="fill" onClick={start} disabled={!!notice.cancelled} title={locked ? note : undefined}>
        {submitted.includes(notice.id) ? '접수 기록 보기' : preparing.includes(notice.id) ? '참여 준비 이어가기' : '참여 준비 시작'}<ArrowRight size={16} aria-hidden />
      </Button>
    </div>
  </NoticeReviewPopover>
}
