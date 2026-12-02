import { type Notice } from '../data/notices'
import { STATUS } from '../lib/noticeFormat'

/** 색에 의존하지 않고 글자로 판정을 구분한다(아이콘은 붙이지 않는다, 10-29). */
export function StatusBadge({ status, count, className = '' }: { status: Notice['status']; count?: { met: number; total: number }; className?: string }) {
  return <span title={STATUS[status].desc} className={`inline-flex max-w-full shrink-0 flex-col items-start gap-1 text-[13px] leading-snug ${className}`}><span className={`inline-flex min-h-6 items-center gap-1 whitespace-nowrap rounded-md px-2 py-0.5 font-semibold ${STATUS[status].badge}`}>{STATUS[status].label}{count && count.total > 0 && <span className="ml-1 tabular-nums">{count.met}/{count.total}</span>}</span>{STATUS[status].note && <span className="font-medium text-amber">{STATUS[status].note}</span>}</span>
}

/** 새로 올라온 공고 표시(로그인 전 첫 화면에서만) */
export function NewMark() {
  return <span className="text-[12px] font-extrabold tracking-[0.04em] text-indigo">NEW</span>
}

/** 아직 한 번도 열어 보지 않은 공고: 남색 점 + '안 읽음'. 메일함의 안 읽은 메일처럼 */
export function UnseenMark() {
  return (
    <span className="inline-flex items-center gap-1.5 text-[12px] font-bold text-indigo">
      <span aria-hidden className="size-2 rounded-full bg-indigo" />안 읽음
    </span>
  )
}

/** 판정을 나타내는 작은 점 */
export function Dot({ notice }: { notice: Notice }) {
  return <span aria-hidden className={`inline-block size-2 shrink-0 rounded-full ${STATUS[notice.status].dot}`} />
}
