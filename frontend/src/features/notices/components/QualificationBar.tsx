import { type Qual, type QualState } from '../data/notices'
import { qualificationLabel } from '../lib/noticeFormat'

/** 필수자격은 채움·빈칸·점선·굵은 테두리로 구분한다. */
export const QUAL_CELL: Record<QualState, string> = {
  충족: 'bg-teal',
  '정보 부족': 'border border-amber bg-amber-soft',
  '확인 필요': 'border border-dashed border-amber bg-amber-soft',
  미충족: 'border-2 border-hot bg-hot-soft',
  '해당 없음': 'bg-line',
}

/**
 * 필수자격: 이름 · 같은 크기 네모(자격 하나에 한 칸) · 개수를 한 줄로.
 * 칸 크기가 고정이라 자격이 많은 공고는 줄이 길어지고, 개수 글자는 남은 칸이 무엇인지만 덧붙인다
 */
export function QualBar({ quals, className = '' }: { quals: Qual[]; className?: string }) {
  const met = quals.filter((q) => q.state === '충족').length
  const unmet = quals.filter((q) => q.state === '미충족').length
  const unknown = quals.length - met - unmet
  const tail = unmet > 0 ? ` · ${unmet}개 참여 제한` : unknown > 0 ? ` · ${unknown}개 확인 필요` : ''
  const tone = unmet > 0 ? 'text-hot' : unknown > 0 ? 'text-amber' : 'text-teal'
  return (
    <div className={`flex flex-wrap items-center gap-x-2.5 gap-y-1 ${className}`}>
      <span className="text-[13px] text-muted">참여 자격</span>
      <span role="img" aria-label={`참여 자격 ${quals.length}개 중 ${met}개 충족`} className="flex gap-[3px]">
        {quals.map((q) => (
          <span key={q.name} title={`${q.name} · ${qualificationLabel(q.state)}`} className={`size-3 ${QUAL_CELL[q.state]}`} />
        ))}
      </span>
      <span className={`text-[13px] font-semibold tabular-nums ${tone}`}>
        {met}/{quals.length}
        {tail}
      </span>
    </div>
  )
}
