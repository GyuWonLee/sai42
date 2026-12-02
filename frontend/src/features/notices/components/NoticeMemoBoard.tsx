import { useId, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { Button } from '../../../shared/ui/Button'

export type MemoRow = { id: string; who: string; at: string; text: string; canChange: boolean; /** 작성 시각(ms). 정렬에 씀 */ time?: number }

/**
 * 팀 메모 화면(11-11): 시연 공고와 서버 공고가 같이 쓰는 하나의 틀.
 * 데이터와 저장 방법만 바깥에서 넣는다(시연 = 저장소, 서버 = 메모 API). 한 장면이라 넘김 카드가 나누지 않는다
 */
export default function NoticeMemoBoard({ rows, onAdd, onEdit, onRemove, disabled = false, busy = false, placeholder, status, notice }: {
  rows: MemoRow[]
  /** false를 돌려주면(저장 실패) 쓴 글을 지우지 않는다 */
  onAdd: (text: string) => void | boolean | Promise<boolean | void>
  onEdit: (id: string, text: string) => void | boolean | Promise<boolean | void>
  onRemove: (id: string) => void
  disabled?: boolean
  busy?: boolean
  placeholder?: string
  /** 불러오는 중 · 오류 같은 알림 */
  status?: ReactNode
  /** 목록이 비었을 때 대신 보일 말(불러오기 전이면 null) */
  notice?: ReactNode
}) {
  const fieldId = useId()
  const [memo, setMemo] = useState('')
  const [focused, setFocused] = useState(false)
  // 11-12: 서버는 최신순. 처음엔 5개만, 메모마다 세 줄까지만
  const [showAll, setShowAll] = useState(false)
  const [openMemos, setOpenMemos] = useState<Set<string>>(() => new Set())
  // 11-12: 정렬은 받은 순서를 믿지 않고 작성 시각(time)으로. 시각이 없으면 받은 순서
  const [order, setOrder] = useState<'new' | 'old'>('new')
  const sorted = rows.every(row => Number.isFinite(row.time)) ? [...rows].sort((a, b) => order === 'new' ? b.time! - a.time! : a.time! - b.time!) : order === 'old' ? [...rows].reverse() : rows
  const shown = showAll ? sorted : sorted.slice(0, 5)
  const open = focused || memo.length > 0
  const [editing, setEditing] = useState<{ id: string; text: string } | null>(null)
  // 11-12: 입력칸은 한 줄(44px)에서 시작해 쓴 만큼 늘어나고, 다섯 줄(132px)부터는 안에서 스크롤. 누르기만 해서는 커지지 않음
  const field = useRef<HTMLTextAreaElement>(null)
  useLayoutEffect(() => {
    const el = field.current
    if (!el) return
    el.style.height = '44px'
    el.style.height = Math.min(el.scrollHeight + 2, 132) + 'px'
  }, [memo])
  return <section className="notice-memos" data-reading-scene="팀 메모"><h2 className="notice-scene-title">팀 메모</h2>
    {status}
    {/* 11-12: 입력칸은 위에 한 줄로 작게. 쓰면 다섯 줄까지 늘어나고, 쓰기 시작하면 글자 수 · 등록 단추가 나타남 */}
    <form className={`notice-memo-new${open ? ' is-open' : ''}`} onSubmit={event => { event.preventDefault(); const text = memo.trim(); if (!text) return; void Promise.resolve(onAdd(text)).then(ok => { if (ok !== false) { setMemo(''); setFocused(false) } }) }}>
      <label htmlFor={fieldId} className="sr-only">새 메모</label>
      <textarea ref={field} id={fieldId} value={memo} maxLength={2000} rows={1} onFocus={() => setFocused(true)} onBlur={() => setFocused(false)} onChange={e => setMemo(e.target.value)} disabled={disabled || busy} placeholder={placeholder ?? '함께 확인할 내용을 남겨 주세요'} />
      {open && <div><small>{memo.length.toLocaleString()} / 2,000</small><Button type="submit" variant="fill" onMouseDown={event => event.preventDefault()} disabled={disabled || busy || !memo.trim()}>메모 등록</Button></div>}
    </form>
    {/* 11-12: 목록 바로 위 줄 — 왼쪽 메모 수, 오른쪽 정렬 */}
    {rows.length > 0 && <div className="notice-memo-toolbar">
      <span>메모 {rows.length}개</span>
      {rows.length > 1 && <div className="notice-memo-sort" role="group" aria-label="메모 정렬">
        <button type="button" aria-pressed={order === 'new'} onClick={() => setOrder('new')}>최신순</button>
        <button type="button" aria-pressed={order === 'old'} onClick={() => setOrder('old')}>오래된 순</button>
      </div>}
    </div>}
    {!rows.length && (notice === undefined ? <p className="workflow-empty">등록된 메모가 없습니다.</p> : notice)}
    <ul>{shown.map(m => <li key={m.id}>{/* 11-12: 이름 첫 글자 동그라미 — 누가 썼는지 먼저 보이게 */}<span className="notice-memo-avatar" aria-hidden>{m.who.trim().charAt(0)}</span><header><strong>{m.who}</strong><span>{m.at}</span>
      {m.canChange && editing?.id !== m.id && <span className="notice-memo-actions">
        <button type="button" disabled={busy} onClick={() => setEditing({ id: m.id, text: m.text })}>수정</button>
        {/* 11-10: 묻지 않고 바로 삭제 */}
        <button type="button" disabled={busy} onClick={() => onRemove(m.id)}>삭제</button>
      </span>}</header>
      {editing?.id === m.id ? <form className="notice-memo-edit" onSubmit={event => { event.preventDefault(); const text = editing.text.trim(); if (!text) return; void Promise.resolve(onEdit(m.id, text)).then(ok => { if (ok !== false) setEditing(null) }) }}>
        <textarea aria-label="메모 수정" value={editing.text} maxLength={2000} rows={3} onChange={event => setEditing({ id: m.id, text: event.target.value })} autoFocus />
        <div><button type="button" onClick={() => setEditing(null)}>취소</button><Button type="submit" variant="fill" disabled={busy || !editing.text.trim()}>저장</Button></div>
      </form> : <MemoText text={m.text} open={openMemos.has(m.id)} onOpen={() => setOpenMemos(prev => new Set(prev).add(m.id))} />}
    </li>)}</ul>
    {!showAll && rows.length > 5 && <button type="button" className="notice-memo-more" onClick={() => setShowAll(true)}>이전 메모 {rows.length - 5}개 더 보기</button>}
  </section>
}

/** 메모 본문: 세 줄을 넘으면 자르고 '더 보기'. 실제로 넘칠 때만 단추를 보인다 */
function MemoText({ text, open, onOpen }: { text: string; open: boolean; onOpen: () => void }) {
  const ref = useRef<HTMLParagraphElement>(null)
  const [overflow, setOverflow] = useState(false)
  useLayoutEffect(() => {
    const el = ref.current
    if (!el || open) return
    const check = () => setOverflow(el.scrollHeight > el.clientHeight + 1)
    check()
    const observer = new ResizeObserver(check)
    observer.observe(el)
    return () => observer.disconnect()
  }, [text, open])
  return <>
    <p ref={ref} className={open ? undefined : 'is-clamped'}>{text}</p>
    {!open && overflow && <button type="button" className="notice-memo-expand" onClick={onOpen}>더 보기</button>}
  </>
}
