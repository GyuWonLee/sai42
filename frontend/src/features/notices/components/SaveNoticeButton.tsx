import { Bookmark } from 'lucide-react'
import { useAccess } from '../../auth/components/CompanyAccess'

/** 책갈피(저장한 공고): 나중에 볼 공고. 참여 준비와는 별개이며, 저장하면 아이콘이 채워진다 */
export function SaveButton({ saved, onClick }: { saved: boolean; onClick: () => void }) {
  const { locked, note } = useAccess()
  return (
    <button type="button" onClick={onClick} aria-label={locked ? `공고 저장 · ${note}` : saved ? '저장 해제' : '공고 저장'} title={locked ? note : undefined} aria-pressed={saved} className={`grid size-10 shrink-0 place-items-center rounded-xl transition-colors ${locked ? 'is-locked text-line-strong' : saved ? 'text-indigo' : 'text-line-strong hover:text-ink'}`}>
      <Bookmark className={`save-icon size-5 ${saved ? 'is-saved' : ''}`} fill={saved ? 'currentColor' : 'none'} />
    </button>
  )
}
