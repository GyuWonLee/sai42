import { ArrowRight, Check, Files } from 'lucide-react'
import type { Notice } from '../../notices/data/notices'
import { noticeDocuments } from '../../preparation/lib/documentRequirements'
import { documentReadiness } from '../lib/documentReadiness'
import type { WorkspaceDocument } from '../lib/documents'

/** 이 공고에 필요한 서류. 공통 서류는 자료함에서 찾고, 이 공고용 서류는 준비 항목에 연결한 자료로 센다 */
export default function DocumentChecklist({ notice, files, links, selected, onPick }: { notice: Notice; files: WorkspaceDocument[]; links: Record<string, Record<string, string[]>>; selected: string; onPick: (requirementId: string) => void }) {
  return <section className="workspace-panel mt-7 p-5 sm:p-6" aria-label="공고별 서류 안내">
    <div className="mb-5 flex items-center gap-2"><Files className="size-5 text-indigo" /><h2 className="text-lg font-bold">{notice.stage === '사전규격' ? '미리 준비할 자료' : '이 공고에 필요한 서류'}</h2></div>
    <ul className="flow-grid-2 grid gap-x-6">{noticeDocuments(notice).map(requirement => {
      const status = documentReadiness(requirement, notice.id, files, links)
      return <li key={requirement.id}><button type="button" aria-pressed={selected === requirement.id} onClick={() => onPick(requirement.id)} className={`document-requirement flex w-full items-center gap-3 rounded-xl px-3 py-3.5 text-left transition-colors ${selected === requirement.id ? 'bg-indigo-soft' : 'hover:bg-mist'}`}>
        <span className={`grid size-7 shrink-0 place-items-center rounded-full ${status === '직접 확인 완료' ? 'bg-mint-soft text-teal' : requirement.optional && status === '등록된 자료 없음' ? 'bg-mist text-muted' : 'bg-amber-soft text-amber'}`}>{status === '직접 확인 완료' ? <Check className="size-4" /> : <span className="size-1.5 rounded-full bg-current" />}</span>
        <span className="min-w-0 flex-1"><span className="block text-sm font-semibold">{requirement.label}</span><span className="mt-1 block text-[13px] text-muted">{requirement.common ? '회사 공통 자료' : '이 공고용'} · {requirement.optional ? '선택' : '필수'} · {status}</span></span><ArrowRight className="size-4 shrink-0 text-muted" />
      </button></li>
    })}</ul>
    <p className="mt-4 border-t border-line pt-4 text-[13px] leading-relaxed text-muted">{notice.stage === '사전규격' ? '의견 제출을 위한 선택 자료입니다. 본공고가 나오면 제출 서류를 다시 확인합니다.' : '공통 자료는 다른 공고에서도 함께 씁니다. 이 공고용 자료는 여기서 올리면 준비 목록의 그 서류에 연결됩니다.'}</p>
  </section>
}
