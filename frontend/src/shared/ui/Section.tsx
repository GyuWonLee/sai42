import { type ReactNode } from 'react'

export function InfoGroup({ title, desc, blocking, aside, children }: { title: string; desc?: string; blocking?: string; aside?: ReactNode; children: ReactNode }) {
  return (
    <section className="company-group">
      <header className="company-group-head">
        <h3>{title}</h3>
        {blocking && <span className="company-blocking">{blocking}</span>}
        {desc && <p>{desc}</p>}
        {aside}
      </header>
      <div className="min-w-0">{children}</div>
    </section>
  )
}

/** 옆 칸 묶음: 상자도 선도 없이 제목과 여백만. 한쪽에만 색 선을 긋는 장식은 쓰지 않는다 */
export function Panel({ title, desc, children, className = '' }: { title?: string; desc?: string; children: ReactNode; className?: string }) {
  return (
    <section className={className}>
      {title && (
        <header className="pb-3">
          <h2 className="text-[15px] font-bold">{title}</h2>
          {desc && <p className="mt-0.5 text-[13px] leading-relaxed text-faint">{desc}</p>}
        </header>
      )}
      {children}
    </section>
  )
}

/** 본문 섹션: 상자 없이 여백과 제목으로 나눈다 */
export function Section({ id, title, note, className = 'mt-20', children }: { id?: string; title: string; note?: ReactNode; className?: string; children: ReactNode }) {
  return (
    <section id={id} className={`content-section scroll-mt-10 ${className}`}>
      <h2 className="section-title flex flex-wrap items-baseline justify-between gap-x-4 gap-y-2 pb-5">
        {title}
        {note && <span className="text-[13px] font-normal tracking-normal text-faint">{note}</span>}
      </h2>
      {children}
    </section>
  )
}
