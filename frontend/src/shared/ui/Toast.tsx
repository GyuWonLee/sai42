import { useEffect, useRef, useState } from 'react'

/*
 * 되돌리기 알림: 묻지 않고 바로 처리한 뒤, 아래에 '○○했습니다 · 되돌리기'를 5초 동안 보여 준다.
 * 목록에서 무언가가 사라지는 동작(준비 그만두기 · 제출 완료 · 스크랩 빼기)에 쓴다. 마우스를 올리면 시간이 멈춘다
 */
type Toast = { id: number; text: string; undo?: () => void; ms: number }
// 11-05: 받는 쪽을 window에 둔다. 모듈 안 변수로 두면 개발 중 코드가 바뀌어 다시 불러올 때(HMR) 보내는 쪽 · 받는 쪽이 어긋나 알림이 안 뜨던 문제
const hub = globalThis as unknown as { __sai42Toast?: ((t: Toast) => void) | null }
let seq = 0

// ms: 보여 주는 시간(기본 5초). 숨긴 공고 다시 보이기는 3초(11-05 사용자 요청)
export function showToast(text: string, undo?: () => void, ms = 5000) {
  hub.__sai42Toast?.({ id: ++seq, text, undo, ms })
}

export function Toaster() {
  const [toast, setToast] = useState<Toast | null>(null)
  const [hold, setHold] = useState(false)
  const timer = useRef(0)
  useEffect(() => {
    hub.__sai42Toast = setToast
    return () => {
      if (hub.__sai42Toast === setToast) hub.__sai42Toast = null
    }
  }, [])
  // 새 알림이 오거나 마우스가 떠나면 5초를 다시 센다
  useEffect(() => {
    if (!toast || hold) return
    timer.current = window.setTimeout(() => setToast(null), toast.ms)
    return () => clearTimeout(timer.current)
  }, [toast, hold])
  if (!toast) return null
  return (
    // 겹치는 순서(global.css의 --z-*): 메뉴 30 · 묻기 막대 40 · 화면 안 작은 창 44 · 대화 패널 45 · 왼쪽 막대 50 · 알림 55 · 대화 전체 화면 75 · 창 90 · 창 위 팝업 95.
    // 알림은 막대 · 패널 위, 창 아래. 묻기 막대 바로 위에 뜬다
    <div role="status" className="pointer-events-none fixed inset-x-0 bottom-36 z-[var(--z-toast)] flex justify-center px-4 sm:bottom-24 sm:left-16">
      <div
        key={toast.id}
        onMouseEnter={() => setHold(true)}
        onMouseLeave={() => setHold(false)}
        className={`pointer-events-auto flex animate-rise items-center gap-5 rounded-xl border border-line bg-white py-2 pl-4 text-[15px] ${toast.undo ? 'pr-2' : 'min-h-11 pr-4'} shadow-[0_8px_32px_-16px_rgba(58,58,58,0.32)]`}
      >
        <span>{toast.text}</span>
        {toast.undo && (
          <button
            type="button"
            onClick={() => {
              toast.undo?.()
              setToast(null)
            }}
            className="h-9 rounded-lg px-3 font-semibold text-indigo transition-colors hover:bg-indigo-soft"
          >
            되돌리기
          </button>
        )}
      </div>
    </div>
  )
}
