import { useEffect, useRef, useState } from 'react'
import { Loader2, RefreshCw, Search } from 'lucide-react'
import { input } from '../../../shared/ui/controlStyles'
import { Button } from '../../../shared/ui/Button'
import { Field } from '../../../shared/ui/Field'
import { type BusinessLookup, type BusinessLookupResult, type BusinessStatus, type ExpectedPath } from '../api/companyLookup'

// 사업자 상태 이름(국세청 기준)
const STATUS_LABEL: Record<BusinessStatus, string> = { ACTIVE: '계속사업자', SUSPENDED: '휴업 중인 사업자', CLOSED: '폐업한 사업자', UNKNOWN: '국세청에 등록되지 않은 번호' }
// 예상 경로: 가입하면 어떻게 되는지 한 줄로. 관리자가 되는지는 가입 결과에서만 알 수 있다
const PATH_TEXT: Record<ExpectedPath, [string, string]> = {
  NEW_COMPANY: ['신규 회사', '사이42에 처음 등록하는 회사입니다. 관심 분야를 고르고 가입하면 회사 확인 결과를 바로 알려 드립니다.'],
  JOIN_APPROVAL: ['가입 승인', '이미 기업 관리자가 있는 회사입니다. 가입하면 관리자에게 가입 요청이 가고, 승인 전에는 전체 공고만 볼 수 있습니다. 관심 분야는 회사 설정을 따릅니다.'],
  ADMIN_VERIFICATION: ['관리자 확인', '이 회사에는 아직 관리자가 없습니다. 회사 메일이 확인되면 관리자가 됩니다. 예전에 모은 회사 정보가 있으면 이어서 씁니다.'],
}

/**
 * 사업자 확인(API 6.3): 기업 이메일 인증을 마친 다음 단계. 사업자등록번호와 회사명을 받아
 * 사업자 상태 · 가린 회사명 · 예상 경로(신규 회사 / 가입 승인 / 관리자 확인)만 보여 준다.
 * 휴 · 폐업이면 가입을 멈추고(계정은 만들지 않는다), 국세청 조회 오류(502)는 다시 확인할 수 있다
 */
// lookup: 사업자 확인(가입 화면이 데이터 통로 signupSource로 넘긴다. 시연이면 그 통로가 흉내 결과를 준다)
export default function CompanyIntake({ businessNumber, company, result, onChange, onResult, lookup: lookupOn }: {
  businessNumber: string; company: string
  result?: BusinessLookup
  onChange: (patch: { bizNo?: string; company?: string }) => void
  onResult: (result?: BusinessLookup) => void
  lookup: (businessNumber: string, company: string) => Promise<BusinessLookupResult>
}) {
  const [phase, setPhase] = useState<'idle' | 'loading' | 'done' | 'failed' | 'error'>(result ? 'done' : 'idle')
  const [rejected, setRejected] = useState<Extract<BusinessLookupResult, { kind: 'error' }> | null>(null)
  const revision = useRef(0)
  useEffect(() => () => { revision.current++ }, [])
  const ready = businessNumber.replace(/\D/g, '').length === 10 && company.trim() !== ''

  async function lookup() {
    if (phase === 'loading' || !ready) return
    const current = ++revision.current
    setPhase('loading')
    onResult(undefined)
    const found = await lookupOn(businessNumber, company)
    if (revision.current !== current) return
    if (found.kind === 'failed') return setPhase('failed')
    if (found.kind === 'error') { setRejected(found); return setPhase('error') }
    setPhase('done')
    onResult(found.data)
  }
  // 번호나 회사명을 바꾸면 이전 확인 결과는 버린다
  const reset = (patch: { bizNo?: string; company?: string }) => {
    revision.current++
    setPhase('idle')
    onResult(undefined)
    onChange(patch)
  }

  const active = result?.businessStatus === 'ACTIVE'
  return (
    <div className="mt-7 space-y-5">
      <Field label="사업자등록번호">
        <input className={`${input} tabular-nums`} inputMode="numeric" autoFocus placeholder="000-00-00000" value={businessNumber} onChange={event => {
          const digits = event.target.value.replace(/\D/g, '').slice(0, 10)
          reset({ bizNo: digits.replace(/^(\d{3})(\d{2})(\d+)/, '$1-$2-$3') })
        }} />
      </Field>
      <Field label="회사명" hint="사업자등록증에 적힌 이름">
        <input className={input} value={company} onChange={event => reset({ company: event.target.value })} autoComplete="organization" aria-invalid={(phase === 'error' && rejected?.field === 'company') || undefined} />
        {/* 서버가 상호와 다르다고 거절하면(422 COMPANY_NAME_MISMATCH) 회사명 칸 바로 아래에 */}
        {phase === 'error' && rejected?.field === 'company' && <span role="alert" className="mt-1.5 block text-[13px] text-hot">{rejected.message}</span>}
      </Field>
      <Button type="button" variant="line" size="md" className="w-full" disabled={phase === 'loading' || !ready} onClick={() => void lookup()}>
        {phase === 'loading' ? <Loader2 className="size-4 animate-spin" /> : <Search className="size-4" />}
        {phase === 'loading' ? '국세청 사업자 상태를 확인하고 있습니다' : '사업자 확인'}
      </Button>

      <div role="status" aria-live="polite">
        {phase === 'error' && rejected && rejected.field !== 'company' && <p role="alert" className="text-[14px] text-hot">{rejected.message}</p>}
        {phase === 'failed' && (
          <div className="rounded-lg bg-amber-soft px-4 py-3 text-[14px] text-amber">
            <p className="font-semibold">국세청 사업자 상태를 확인하지 못했습니다</p>
            <p className="mt-1 leading-relaxed text-ink/75">국세청 조회가 잠시 원활하지 않습니다. 입력한 내용은 그대로 두었으니 다시 확인해 주십시오.</p>
            <button type="button" onClick={() => void lookup()} className="mt-2 inline-flex items-center gap-1.5 font-semibold underline-offset-4 hover:underline">
              <RefreshCw className="size-3.5" /> 다시 확인
            </button>
          </div>
        )}
        {phase === 'done' && result && !active && (
          <div className="rounded-lg bg-mist px-4 py-3 text-[14px] text-hot">
            <p className="font-semibold">{STATUS_LABEL[result.businessStatus]}라 가입할 수 없습니다</p>
            <p className="mt-1 leading-relaxed text-ink/75">계속사업 중인 사업자만 가입할 수 있어 계정을 만들지 않았습니다. 국세청 홈택스에서 사업자 상태를 확인하거나, 번호를 잘못 입력했다면 고쳐서 다시 확인해 주십시오.</p>
          </div>
        )}
        {phase === 'done' && result && active && (
          <dl className="grid grid-cols-[auto_1fr] gap-x-5 gap-y-3 rounded-lg bg-mist px-4 py-4 text-[14px]">
            <dt className="text-muted">사업자 상태</dt>
            <dd className="font-semibold">{STATUS_LABEL.ACTIVE}</dd>
            <dt className="text-muted">회사</dt>
            <dd className="font-semibold">{result.existingCompany ? <>{result.maskedCompanyName} <span className="font-normal text-muted">· {result.expectedPath === 'ADMIN_VERIFICATION' ? '관리자 없음' : '사이42에 가입한 회사'}</span></> : <>{company.trim()} <span className="font-normal text-muted">· 새로 등록</span></>}</dd>
            <dt className="text-muted">예상 경로</dt>
            <dd>
              <span className="font-semibold">{PATH_TEXT[result.expectedPath][0]}</span>
              <p className="mt-1 leading-relaxed text-muted">{PATH_TEXT[result.expectedPath][1]}</p>
            </dd>
          </dl>
        )}
        {phase === 'idle' && <p className="text-[13px] leading-relaxed text-muted">국세청 사업자 상태와 사이42 가입 여부만 확인합니다. 회사 정보는 가입 뒤 공개 자료로 채웁니다.</p>}
      </div>
    </div>
  )
}
