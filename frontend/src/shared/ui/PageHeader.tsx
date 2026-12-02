import type { ReactNode } from 'react'

// title 없음(11-03): 위 메뉴에 이미 화면 이름이 굵게 보이는 화면(회사 정보 · 자료함)은 같은 이름을 다시 쓰지 않고 설명 줄만 둔다
// 글 없이 단추만(11-05 자료함): 빈 글 칸을 두지 않고 단추를 오른쪽 끝에 둔다(휴대폰에서 빈 줄 · 간격이 생기지 않게)
// name(11-09): 메뉴 화면의 이름은 큰 제목 대신 작은 회색 한 줄(.page-name). title은 공고 · 조건처럼 그 화면만의 제목에 쓴다
export default function PageHeader({ title, name, description, eyebrow, action }: { title?: string; name?: string; description?: ReactNode; eyebrow?: ReactNode; action?: ReactNode }) {
  const text = !!(title || name || description || eyebrow)
  return <header className={`page-heading flex flex-wrap gap-5 ${text ? 'justify-between' : 'justify-end'} items-center`}>
    {text && <div className="min-w-0 flex-1 basis-64">
      {eyebrow && <p className="mb-2 text-sm font-medium text-muted">{eyebrow}</p>}
      {title && <h1 className="page-title">{title}</h1>}
      {name && !title && <h1 className="page-name">{name}</h1>}
      {description && <div className={`${title ? 'mt-2' : ''} text-[15px] leading-relaxed text-muted`}>{description}</div>}
    </div>}
    {action}
  </header>
}
