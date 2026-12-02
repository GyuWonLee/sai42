import { useEffect, useState } from 'react'
import { Button } from '../../../shared/ui/Button'
import { listMyConsents, type ConsentEvent } from '../../auth/api/policyApi'
import { ROW_BUTTON } from './AccountRows'

/*
 * 설정 > 내 계정 · 약관 동의 기록(API 6.23 GET /users/me/consents, 11-12). 이름 · 비밀번호 줄과 같은 모양:
 * 한 줄에 이름과 설명, 누르면 그 자리에서 펼친다. 서버가 주는 최근순 그대로
 */
const DECISION: Record<ConsentEvent['decision'], string> = { AGREED: '동의', WITHDRAWN: '철회', ACKNOWLEDGED: '확인' }
const date = (iso: string) => new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', year: 'numeric', month: 'long', day: 'numeric' }).format(new Date(iso))

export function ConsentHistory({ opened, onToggle }: { opened: boolean; onToggle: () => void }) {
  const [items, setItems] = useState<ConsentEvent[] | null>(null)
  const [failed, setFailed] = useState(false)
  useEffect(() => {
    if (!opened) return
    setFailed(false)
    listMyConsents().then(setItems).catch(() => setFailed(true))
  }, [opened])
  return (
    <li className="border-b border-line py-4">
      <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
        <div className="min-w-0 flex-1">
          <p className="text-[13px] text-faint">약관 동의 기록</p>
          <p className="mt-0.5 text-[14px] text-ink">어떤 약관에 언제 동의했는지 봅니다.</p>
        </div>
        <Button type="button" aria-expanded={opened} onClick={onToggle} variant="line" size="md" className={ROW_BUTTON}>{opened ? '접기' : '보기'}</Button>
      </div>
      {opened && (
        <div className="mt-3 rounded-lg border border-line bg-white px-3.5 py-1">
          {failed ? <p className="py-2.5 text-[14px] text-hot">기록을 불러오지 못했습니다.</p>
            : !items ? <p className="py-2.5 text-[14px] text-muted">불러오는 중입니다.</p>
            : !items.length ? <p className="py-2.5 text-[14px] text-muted">남은 동의 기록이 없습니다.</p>
            : <ul>{items.map((c, i) => (
              <li key={`${c.policyDocumentVersionId}-${c.occurredAt}-${i}`} className="flex flex-wrap items-baseline justify-between gap-x-4 gap-y-0.5 border-t border-line py-2.5 text-[14px] first:border-t-0">
                <span className="min-w-0">{c.title} <span className="text-[13px] text-faint">{c.version}</span></span>
                <span className="tabular-nums text-muted"><span className={c.decision === 'WITHDRAWN' ? 'font-semibold text-ink' : ''}>{DECISION[c.decision]}</span> · {date(c.occurredAt)}</span>
              </li>
            ))}</ul>}
        </div>
      )}
    </li>
  )
}
