import { useEffect, useState } from 'react'
import { preparationApi, type AssignedItem } from '../api/preparationApi'
import { useServerPreparation } from '../model/ServerPreparationProvider'
import ApiProblem from '../../../shared/ui/ApiProblem'

/*
 * 참여 준비 · 내가 맡은 항목(GET .../preparations/assigned-items).
 * 팀원이 체크리스트 항목의 담당자로 나를 정하면 여기에 모인다. 누르면 그 준비를 연다. 맡은 항목이 없으면 줄을 두지 않는다.
 * 불러오기에 실패하면 0건처럼 숨기지 않고 실패 안내와 다시 불러오기를 보인다(11-12)
 */
const STATE: Record<AssignedItem['item']['status'], string> = { UNCHECKED: '할 일', CHECKED: '완료', RECONFIRMATION_REQUIRED: '재확인 필요' }
// '해당 없음'은 상태(UNCHECKED)보다 먼저 본다(11-13: 해당 없음 항목이 '할 일'로 보였다)
const stateOf = (item: AssignedItem['item']) => item.notApplicable ? '해당 없음' : STATE[item.status]
const due = (iso: string) => new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', month: 'long', day: 'numeric' }).format(new Date(iso))

export default function AssignedItems({ onOpen }: { onOpen: (preparationId: string) => void }) {
  const { enabled, companyId, revision } = useServerPreparation()
  const [items, setItems] = useState<AssignedItem[]>([])
  const [error, setError] = useState<Error | null>(null)
  const [attempt, setAttempt] = useState(0)
  useEffect(() => {
    if (!enabled) return
    const controller = new AbortController()
    preparationApi.assigned(companyId, controller.signal)
      .then(list => { setItems(list); setError(null) })
      .catch(reason => { if (!controller.signal.aborted) setError(reason instanceof Error ? reason : new Error(String(reason))) })
    return () => controller.abort()
  }, [enabled, companyId, revision, attempt])
  if (error && !items.length) return (
    <section aria-label="내가 맡은 항목" className="prep-assigned mt-3 rounded-lg border border-line bg-white px-4 py-3">
      <h2 className="text-[14px] font-bold">내가 맡은 항목</h2>
      <ApiProblem error={error} fallbackMessage="내가 맡은 항목을 불러오지 못했습니다. 다시 시도해 주세요." retry={() => setAttempt(n => n + 1)} />
    </section>
  )
  if (!items.length) return null
  return (
    <section aria-label="내가 맡은 항목" className="prep-assigned mt-3 rounded-lg border border-line bg-white px-4 py-1">
      <h2 className="pt-3 text-[14px] font-bold">내가 맡은 항목 <span className="tabular-nums">{items.length}</span></h2>
      <ul className="mt-1">{items.map((a) => (
        <li key={a.item.itemId} className="border-t border-line first:border-t-0">
          <button type="button" onClick={() => onOpen(a.preparationId)} className="flex w-full flex-wrap items-baseline justify-between gap-x-4 gap-y-0.5 py-2.5 text-left text-[14px] hover:text-indigo">
            <span className="min-w-0"><span className="font-semibold">{a.item.title}</span><span className="text-muted"> · {a.noticeTitle ?? '공고명 확인 필요'}</span></span>
            <span className="shrink-0 tabular-nums text-muted"><span className={!a.item.notApplicable && a.item.status === 'RECONFIRMATION_REQUIRED' ? 'font-semibold text-ink' : ''}>{stateOf(a.item)}</span>{a.item.dueAt && ` · ${due(a.item.dueAt)}까지`}</span>
          </button>
        </li>
      ))}</ul>
    </section>
  )
}
