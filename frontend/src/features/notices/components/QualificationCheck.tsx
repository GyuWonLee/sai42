import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { requestAnalysis, useAnalysisJob } from '../model/noticeAnalysis'
import { showVerifyPrompt } from '../../auth/lib/verificationPrompt'

/**
 * 판정 진행: '자격 확인'을 누르면 도는 표시 대신 지금 하는 일을 차례로 보여 준다.
 * API 8.4처럼 분석 요청(202 접수) → 확인 중(상태 조회) → 결과(8.5 요약). 접수 0.9초 · 확인 중 1.7초, 움직임 줄이기 설정이면 바로 결과.
 * 관리자 후보 · 승인 대기는 요청할 수 없다(403): blocked와 이유(note)를 돌려준다.
 * 한 번 판정한 공고는 저장해 두고, 어느 화면에서든 다시 누르지 않아도 결과를 바로 보여 준다
 */
export function useJudge(id: string, qualCount: number) {
  const store = useStore()
  const { status, locked, note } = useAccess()
  // 예전에 저장한 상태에는 판정 기록이 없을 수 있다
  const judged = store.judged ?? [], markJudged = store.markJudged
  const job = useAnalysisJob(id)
  const step = job === 'QUEUED' ? 0 : job === 'PROCESSING' ? 1 : judged.includes(id) ? 2 : -1 // -1 아직, 0 접수, 1 확인 중, 2 끝
  // 관리자 후보가 누르면 회사 확인을 권하는 창. 승인 대기는 단추를 막는다(blocked)
  const start = () => {
    if (status === 'candidate') return showVerifyPrompt('참여 자격 분석')
    if (locked || step >= 0) return
    requestAnalysis(id, () => markJudged([id]))
  }
  const label = step === 0 ? '분석 요청 접수' : step === 1 ? `참가자격 ${qualCount}개 확인 중` : ''
  return { phase: step < 0 ? 'idle' : step < 2 ? 'checking' : 'done', step, label, start, blocked: status === 'joining', note } as const
}

/** 판정 진행 표시: 작은 점 두 개가 차례로 채워지고 옆에 지금 하는 일 */
export function JudgeSteps({ step, label }: { step: number; label: string }) {
  return (
    <span className="inline-flex items-center gap-2 text-[13px] text-muted" role="status">
      <span aria-hidden className="flex gap-1">
        {[0, 1].map((i) => (
          <span key={i} className={`size-1.5 rounded-full transition-colors duration-200 ${i <= step ? 'bg-indigo' : 'bg-line-strong'}`} />
        ))}
      </span>
      <span key={label} className="animate-fade">
        {label}
      </span>
    </span>
  )
}
