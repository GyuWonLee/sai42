import { type ReactNode } from 'react'

export function Field({ label, hint, children }: { label: string; hint?: string; children: ReactNode }) {
  return (
    <label className="block">
      <span className="mb-2 block text-label font-semibold">{label}</span>
      {children}
      {hint && <span className="mt-1.5 block text-caption text-muted">{hint}</span>}
    </label>
  )
}

/** 직각 체크 칸 */
export function CheckBox({ on }: { on: boolean }) {
  return (
    <span className={`motion-check grid size-5 shrink-0 place-items-center rounded-[4px] border-2 ${on ? 'border-indigo bg-indigo text-white' : 'border-line-strong bg-white'}`}>
      {on && (
        <svg viewBox="0 0 12 12" className="size-3" aria-hidden>
          <path d="M2 6.2 4.8 9 10 3.2" fill="none" stroke="currentColor" strokeWidth="2.2" />
        </svg>
      )}
    </span>
  )
}
