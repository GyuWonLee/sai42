import { Check, LockKeyhole } from 'lucide-react'
import { useAccess } from '../../auth/components/CompanyAccess'
import { useDocuments } from '../../documents/model/DocumentsProvider'
import { useOriginal } from '../../documents/model/useOriginal'
import '../styles/preparation-document-checklist.css'

export type PrepDocumentRow = {
  id: string
  label: string
  optional: boolean
  checked: boolean
  /** 자료함에서 확인을 마친 자료. fileId가 있으면 파일 이름을 눌러 원본을 연다(11-09) */
  found?: { text: string; title: string; fileId?: string }
  need?: { text: string; tone?: 'warn' | 'hot' }
}

/** 일정 패널과 준비 상세가 같은 서류·체크 상태를 사용한다. */
export default function PrepDocumentChecklist({ rows, onToggle, compact = false, headingLevel = 3 }: {
  rows: PrepDocumentRow[]
  onToggle: (id: string) => void
  compact?: boolean
  headingLevel?: 2 | 3
}) {
  const Heading = headingLevel === 2 ? 'h2' : 'h3'
  const { locked } = useAccess()
  const { files } = useDocuments()
  const original = useOriginal()
  const required = rows.filter(row => !row.optional)
  const have = required.filter(row => row.checked).length
  // 패널과 넓게 보기의 순서를 맞춘다. 체크해도 자리가 바뀌지 않는다.
  const displayed = [...rows.filter(row => !row.found), ...rows.filter(row => row.found)]

  return <section className={`prep-section prep-checklist${compact ? ' is-compact' : ''}`} aria-label="필요 서류">
    <header><Heading>필요 서류</Heading><span className="prep-section-hint" role="status">{required.length ? `필수 ${have}/${required.length} 준비됨` : rows.length ? `선택 서류 ${rows.length}개` : '확인 필요'}</span></header>
    {rows.length > 0 ? <ul>{displayed.map(row => (
      <li key={row.id}>
        <label className={`prep-doc-row prep-check${row.checked ? ' is-ready' : ''}`}>
          <input type="checkbox" className="prep-doc-input" checked={row.checked} disabled={!!row.found || locked}
            aria-label={`${row.label}${row.found ? ' (자동 확인 · 고정)' : ''}`} onChange={() => onToggle(row.id)} />
          <span className="prep-doc-state" aria-hidden>{row.checked && <Check className="size-3.5" strokeWidth={3} />}</span>
          <span className="prep-doc-name">
            {row.label}{row.optional && <span className="prep-tag ml-2">선택</span>}
            {row.found && <span className="prep-doc-lock" role="img" aria-label={`자동 확인 · 고정 · ${row.found.title}`} title={`${row.found.text} · ${row.found.title}`}>
              <LockKeyhole size={13} aria-hidden />
            </span>}
            {/* 11-09: 이 서류로 쓰는 자료 이름. 누르면 원본(새 탭). 말풍선에만 있던 이름을 눈에 보이게 */}
            {(() => {
              const file = row.found?.fileId ? files.find(f => f.id === row.found?.fileId) : undefined
              return file && original.viewable(file) && <button type="button" className="prep-doc-file" disabled={original.opening === file.id} onClick={() => void original.open(file)}>{file.name}</button>
            })()}
          </span>
          {!row.checked && row.need && <span className="prep-check-from" data-tone={row.need.tone}>
            {row.need.text}
          </span>}
        </label>
      </li>
    ))}</ul> : <p className="prep-empty">필요 서류 확인 필요</p>}
  </section>
}
