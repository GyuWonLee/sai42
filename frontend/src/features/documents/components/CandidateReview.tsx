import { Dropdown } from '../../../shared/ui/Dropdown'
import { useEffect, useState } from 'react'
import { watchReanalysis } from '../../company/api/reanalysisApi'
import { LoaderCircle } from 'lucide-react'
import { CERT_TYPES } from '../../company/data/company'
import { ApiError } from '../../../shared/api/httpClient'
import { candidateTitle, correctedValue, FIELDS, hasReasons, HOLDER_FIELD, raw, ready, sameCompany, shown, type Draft } from '../lib/candidates'
import { confirmExtraction, getDocument, type Candidate, type CandidateDecision, type DocumentExtraction } from '../api/documentApi'
import type { RemoteDocument } from '../lib/documents'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { useDocuments } from '../model/DocumentsProvider'
import { input } from '../../../shared/ui/controlStyles'
import { Button } from '../../../shared/ui/Button'

/*
 * 서버 자료의 값 후보 확인(API 6.12-1 extraction · 6.13, 11-05 BE1).
 * 후보 하나(실적 1건 · 인증 1건)가 카드 하나다. 카드마다 맞음 · 고쳐서 맞음 · 아님을 고르고, 정한 것만 저장(PARTIAL)하거나 모두 정한 뒤 확인 완료(FINAL)한다.
 * 인증은 종류(certType)를 회원이 고른다(AI가 정하지 않음). 사업명을 AI가 못 읽은 실적은 고쳐서 맞음으로 사업명을 넣어야 한다
 */

const DECISIONS: { value: CandidateDecision['decision']; label: string; done: string }[] = [
  { value: 'ACCEPT', label: '맞음', done: '맞다고 확인했습니다' },
  { value: 'CORRECT', label: '고쳐서 맞음', done: '고쳐서 확인했습니다' },
  { value: 'REJECT', label: '아님', done: '아니라고 정했습니다' },
]

export default function CandidateReview({ remote }: { remote: RemoteDocument }) {
  const { user } = useStore()
  const { status } = useAccess()
  const { refresh } = useDocuments()
  const companyId = user?.companyId ?? ''
  const [extraction, setExtraction] = useState<DocumentExtraction | null>(null)
  const [loading, setLoading] = useState(true)
  const [drafts, setDrafts] = useState<Record<string, Draft>>({})
  const [sending, setSending] = useState(false)
  const [message, setMessage] = useState('')
  const [problems, setProblems] = useState<string[]>([])
  const canDecide = status === 'verified'

  async function load() {
    setLoading(true)
    try { setExtraction((await getDocument(companyId, remote.documentId)).extraction ?? null); setDrafts({}) }
    catch (cause) { setProblems([cause instanceof ApiError ? cause.message : '후보를 불러오지 못했습니다.']) }
    finally { setLoading(false) }
  }
  // 처리 상태가 바뀌면(다시 처리 · 확인 뒤) 후보를 다시 받는다
  useEffect(() => { void load() }, [remote.documentId, remote.processing?.status])

  if (loading && !extraction) return <p role="status" className="flex items-center gap-2 text-[14px] text-muted"><LoaderCircle className="size-4 animate-spin" aria-hidden />찾은 후보를 불러오는 중입니다.</p>
  if (!extraction) return <p className="text-[15px]">{problems[0] ?? '확인할 후보가 없습니다.'}</p>

  const pending = extraction.candidates.filter(c => c.decidable && !c.decision)
  const decided = pending.filter(c => ready(c, drafts[c.candidateId]))
  const set = (id: string, patch: Partial<Draft>) => setDrafts(all => ({ ...all, [id]: { ...(all[id] ?? { corrected: {} }), ...patch } }))

  async function send(mode: 'PARTIAL' | 'FINAL') {
    const sent: CandidateDecision[] = decided.map(c => {
      const draft = drafts[c.candidateId]!
      return { candidateId: c.candidateId, decision: draft.decision!, ...(draft.decision === 'CORRECT' ? { correctedValue: correctedValue(c, draft) } : {}), ...(c.type === 'CERTIFICATION' && draft.decision !== 'REJECT' ? { certType: draft.certType } : {}) }
    })
    setSending(true); setMessage(''); setProblems([])
    try {
      const { data, warnings } = await confirmExtraction(companyId, remote.documentId, extraction!.extractionId, mode, sent)
      watchReanalysis(companyId, data.dispatchRequestId)
      setMessage(warnings.some(w => w.code === 'REANALYSIS_PENDING') ? '회사 정보에 반영했습니다. 관련 공고를 다시 분석하고 있습니다.' : '확인한 내용을 저장했습니다.')
      await Promise.all([load(), refresh()])
    } catch (cause) {
      if (cause instanceof ApiError && cause.status === 409) {
        // 다른 사람이 먼저 정했거나 자료를 다시 읽는 중: 지금 상태로 다시 불러온다
        setProblems(['다른 사람이 먼저 정했거나 자료를 다시 읽는 중입니다. 지금 상태로 다시 불러왔습니다.'])
        await Promise.all([load(), refresh()])
      } else if (cause instanceof ApiError && cause.status === 422 && cause.fieldErrors.length) {
        // fieldErrors[].field는 decisions[0].certType처럼 몇 번째 결정의 어느 칸인지 알려 준다
        setProblems(cause.fieldErrors.map(error => {
          const [, index, field] = error.field.match(/decisions\[(\d+)\]\.?(\w+)?/) ?? []
          const candidate = extraction!.candidates.find(c => c.candidateId === sent[Number(index)]?.candidateId)
          const label = field === 'certType' ? '인증 종류' : candidate && FIELDS[candidate.type].find(([name]) => name === field)?.[1]
          return `${candidate ? candidateTitle(candidate) : '후보'}${label ? ` · ${label}` : ''}: ${error.reason}`
        }))
      } else setProblems([cause instanceof ApiError ? cause.message : '확인한 내용을 저장하지 못했습니다.'])
    } finally { setSending(false) }
  }

  return <section aria-label="찾은 후보 확인" className="space-y-3">
    <p className="text-[15px] font-semibold">{pending.length ? '맞는 후보만 회사 정보에 넣고 관련 공고를 다시 분석합니다' : '찾은 후보를 모두 확인했습니다'}</p>
    {!canDecide && pending.length > 0 && <p className="text-[14px] text-muted">회사 확인을 마치면 후보를 확인할 수 있습니다.</p>}
    <ul className="space-y-3">{extraction.candidates.map(candidate => <CandidateCard key={candidate.candidateId} candidate={candidate} draft={drafts[candidate.candidateId]} company={user?.company ?? ''} editable={canDecide && !sending} onChange={patch => set(candidate.candidateId, patch)} />)}</ul>
    {(problems.length > 0) && <div role="alert" className="space-y-1 text-[14px] text-hot">{problems.map(p => <p key={p}>{p}</p>)}</div>}
    {message && <p role="status" className="text-[14px] font-semibold text-teal">{message}</p>}
    {canDecide && pending.length > 0 && <footer className="flex flex-wrap items-center justify-end gap-2 border-t border-line pt-3">
      <span className="mr-auto text-[13px] text-muted">{pending.length}건 중 {decided.length}건 정함</span>
      <Button type="button" variant="line" size="md" disabled={sending || !decided.length || decided.length === pending.length} onClick={() => void send('PARTIAL')}>정한 것만 저장</Button>
      <Button type="button" variant="fill" size="md" disabled={sending || decided.length < pending.length} onClick={() => void send('FINAL')}>{sending ? '저장 중' : '모두 확인 완료'}</Button>
    </footer>}
  </section>
}

function CandidateCard({ candidate, draft, company, editable, onChange }: { candidate: Candidate; draft?: Draft; company: string; editable: boolean; onChange: (patch: Partial<Draft>) => void }) {
  const holder = raw(candidate.fields[HOLDER_FIELD[candidate.type]]?.value)
  const noTitle = candidate.type === 'PROJECT' && !raw(candidate.fields.projectName?.value)
  const open = candidate.decidable && !candidate.decision
  const correcting = open && draft?.decision === 'CORRECT'
  const rows = FIELDS[candidate.type].filter(([name]) => correcting || name in candidate.fields)
  return <li className={`rounded-[8px] border border-line px-4 py-3 ${candidate.decidable ? '' : 'text-faint'}`}>
    <p className="text-[15px] font-semibold">{candidateTitle(candidate)}</p>
    {!candidate.decidable && <p className="mt-1 text-[13px]">AI가 확인 대상에서 뺀 후보입니다.</p>}
    {candidate.decision && <p className="mt-1 text-[13px] font-semibold text-muted">{DECISIONS.find(d => d.value === candidate.decision)?.done}</p>}
    {/* 문서에 적힌 회사 이름이 우리 회사와 다르면 먼저 알린다(BE1 안내) */}
    {open && holder && company && !sameCompany(holder, company) && <p className="mt-1 text-[13px] font-semibold text-amber">문서의 회사 이름({holder})이 우리 회사 이름과 다릅니다. 우리 회사 자료인지 확인해 주십시오.</p>}
    <dl className="mt-2 divide-y divide-line">{rows.map(([name, label]) => {
      const field = candidate.fields[name]
      return <div key={name} className="grid gap-x-4 py-2 sm:grid-cols-[120px_minmax(0,1fr)]">
        <dt className="text-[13px] text-muted">{label}{hasReasons(field?.reviewReasons) && <span className="ml-1 font-semibold text-amber">확인 필요</span>}</dt>
        <dd className="min-w-0">
          {correcting && name === 'noExpiry'
            ? <label className="inline-flex items-center gap-2 text-[15px]"><input type="checkbox" className="size-4 accent-ink" checked={(draft?.corrected[name] ?? raw(field?.value)) === 'true'} onChange={event => onChange({ corrected: { ...draft?.corrected, [name]: event.target.checked ? 'true' : '' } })} />유효기간 끝이 없음</label>
            : correcting
            ? <input className={`${input} h-10 text-[15px]`} aria-label={`${label} 고친 값`} value={draft?.corrected[name] ?? raw(field?.value)} onChange={event => onChange({ corrected: { ...draft?.corrected, [name]: event.target.value } })} />
            : <span className={`text-[15px] ${field?.value === null || field?.value === undefined ? 'text-faint' : ''}`}>{shown(name, field?.value) || '못 읽음'}</span>}
          {field?.sourceText && <span className="mt-0.5 block break-words text-[13px] text-faint">원문 “{field.sourceText}”</span>}
        </dd>
      </div>
    })}</dl>
    {open && editable && <div className="mt-3 space-y-2">
      <div className="extract-choice" role="group" aria-label={`${candidateTitle(candidate)} 확인`}>
        {DECISIONS.map(d => <button key={d.value} type="button" aria-pressed={draft?.decision === d.value} disabled={d.value === 'ACCEPT' && noTitle} onClick={() => onChange({ decision: d.value })}>{d.label}</button>)}
      </div>
      {noTitle && <p className="text-[13px] text-muted">사업명을 읽지 못했습니다. 고쳐서 맞음을 골라 사업명을 넣어 주십시오.</p>}
      {/* 인증 종류는 AI가 정하지 않아 회원이 고른다(6.11 인증 종류) */}
      {candidate.type === 'CERTIFICATION' && draft?.decision && draft.decision !== 'REJECT' && <div className="flex flex-wrap items-center gap-2 text-[14px]">인증 종류
        <Dropdown label="인증 종류" placeholder="골라 주십시오" value={draft.certType ?? ''} options={CERT_TYPES.map(type => ({ value: type.code, label: type.name }))} onChange={value => onChange({ certType: value || undefined })} />
      </div>}
    </div>}
  </li>
}
