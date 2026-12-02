import { ChevronLeft, ChevronRight } from 'lucide-react'
import { Fragment, useEffect, useId, useRef, useState } from 'react'
import { LayoutGroup, useReducedMotion } from 'motion/react'
import * as m from 'motion/react-m'

/** 밑줄로 고르는 글자 탭 */
/** plainCount: 숫자를 네모 없이 글자 옆에 그대로(11-09 자료함) */
export function Tabs<T extends string>({ items, value, onChange, plainCount = false }: { items: { value: T; label: string; count?: number; note?: string; dot?: string; strong?: boolean; groupStart?: boolean }[]; value: T; onChange: (v: T) => void; plainCount?: boolean }) {
  const group = useId()
  const strip = useRef<HTMLDivElement>(null)
  const reduced = useReducedMotion()
  const moved = useRef(false)
  useEffect(() => {
    const container = strip.current
    const selected = container?.querySelector<HTMLElement>('[aria-pressed="true"]')
    if (!container || !selected) return
    // 11-05: 글꼴 · 배치가 끝난 뒤에 재야 해서 잠깐 미룬다(처음 열 때 휴대폰에서 고른 탭이 탭 줄 밖에 남던 문제). 가려져 있으면 가운데로
    const frame = window.setTimeout(() => {
      const outer = container.getBoundingClientRect(), inner = selected.getBoundingClientRect()
      if (inner.left >= outer.left && inner.right <= outer.right) return
      const delta = inner.left + inner.width / 2 - (outer.left + outer.width / 2)
      // 처음 열 때는 바로(부드럽게 움직이면 첫 그리기 중에 끊겨 제자리에 남았다), 탭을 바꿀 때만 부드럽게
      container.scrollBy({ left: delta, behavior: reduced || !moved.current ? 'auto' : 'smooth' })
      moved.current = true
    }, 30)
    return () => clearTimeout(frame)
  }, [value, reduced])
  // 탭이 넘칠 때만 양 끝에 꺽쇠(11-02): 스크롤바는 숨겼으니 마우스로도 가려진 탭에 갈 수 있게 한다
  const [edge, setEdge] = useState({ left: false, right: false })
  useEffect(() => {
    const el = strip.current
    if (!el) return
    const update = () => setEdge({ left: el.scrollLeft > 1, right: el.scrollLeft + el.clientWidth < el.scrollWidth - 1 })
    update()
    const observer = new ResizeObserver(update)
    observer.observe(el)
    el.addEventListener('scroll', update, { passive: true })
    return () => { observer.disconnect(); el.removeEventListener('scroll', update) }
  }, [items.length])
  const nudge = (dir: 1 | -1) => strip.current?.scrollBy({ left: dir * strip.current.clientWidth * 0.6, behavior: reduced ? 'auto' : 'smooth' })
  return (
    <LayoutGroup id={group}><div className="flow-tabs-wrap">
    {edge.left && <button type="button" aria-label="앞 탭 보기" onClick={() => nudge(-1)} className="flow-tabs-arrow is-left"><ChevronLeft className="size-4" strokeWidth={2.25} /></button>}
    {edge.right && <button type="button" aria-label="뒤 탭 보기" onClick={() => nudge(1)} className="flow-tabs-arrow is-right"><ChevronRight className="size-4" strokeWidth={2.25} /></button>}
    <div ref={strip} className="flow-tabs flex gap-8 overflow-x-auto overflow-y-hidden border-b border-line">
      {items.map((it) => {
        const on = it.value === value
        return (
          // groupStart(11-09): 새 묶음의 첫 탭 앞에 가는 세로 구분선(회사 정보: 할 일 | 회사 자료 | 설정)
          <Fragment key={it.value}>{it.groupStart && <span aria-hidden className="flow-tab-sep" />}
          <button
            type="button"
            onClick={() => onChange(it.value)}
            aria-pressed={on}
            className={`relative -mb-px min-h-11 shrink-0 border-b-2 pb-2.5 pt-2 text-[15px] font-semibold transition-colors ${it.strong ? 'flow-tab-strong ' : ''}${on ? 'border-transparent text-indigo' : 'border-transparent text-faint hover:text-indigo'}`}
          >
            {on && <m.span layoutId="tab" className="tab-indicator" aria-hidden />}
            {it.label}
            {/* 숫자 · 상태 글자는 네모 상자(.flow-tab-count, 11-09 회사 정보 탭 모양을 모든 탭에) */}
            {it.count !== undefined && <span className={`ml-1.5 tabular-nums ${plainCount ? (on ? 'text-indigo' : '') : 'flow-tab-count'}`}>{it.count}</span>}
            {/* note: 숫자 대신 짧은 상태 글자(11-09 재무 탭 '입력 전' · '입력 중'). 숫자와 같은 자리 · 같은 상자 */}
            {it.note && <span className="flow-tab-count ml-1.5">{it.note}</span>}
            {/* dot(11-13): 확인할 일이 있다는 빨간 점(설정 > 팀원의 합류 요청). 글자는 읽기 프로그램용 */}
            {it.dot && <><span className="app-alert-dot is-tab" aria-hidden /><span className="sr-only">, {it.dot}</span></>}
          </button></Fragment>
        )
      })}
    </div></div></LayoutGroup>
  )
}
