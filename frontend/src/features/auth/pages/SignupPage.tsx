import { ArrowLeft, ArrowRight, Check, FileText } from 'lucide-react'
import { useEffect, useRef, useState, type FormEvent } from 'react'
import { Navigate } from 'react-router'
import { Link, useNavigate, SwitchContent } from '../../../shared/motion/NavigationMotion'
import { useSignedInTarget } from '../lib/signedInTarget'
import { AuthShell } from '../components/AuthShell'
import { btn, input } from '../../../shared/ui/controlStyles'
import { Button, buttonClass } from '../../../shared/ui/Button'
import { Field } from '../../../shared/ui/Field'
import { InterestChips } from '../../company/components/CompanyInterests'
import { DEMO_PASSWORD, SIGNUP_EXAMPLE } from '../../company/data/company'
import { hasTechField } from '../../company/data/businessFields'
import { demoTools, useStore } from '../../../app/store'
import CompanyIntake from '../../company/components/CompanyIntake'
import type { BusinessLookup, BusinessLookupResult } from '../../company/api/companyLookup'
import { isFreeMail, type AutoCheck, type Verification } from '../lib/verification'
import { clock, MAX_CODE_FAILS, passwordMissing, passwordProblem, signupPayload, type EmailChallenge, type EmailCodeError } from '../lib/signupFlow'
import { ApiError, newIdempotencyKey, setAccessToken } from '../../../shared/api/httpClient'
import { CODE_HINT_LABEL, confirmCode as confirmEmail, KNOWS_REMAINING_TRIES, loadSignupCatalog, loadSignupPolicies, lookupCompany, prefillEmailCode, register, sendEmailCode } from '../api/signupSource'
import SignupConsent, { PolicyLoadState, ServerSignupConsent } from '../components/SignupConsent'
import type { PolicyDocument } from '../api/policyApi'
import { hasRequiredConsents, signupConsentRecord, type SignupConsents } from '../lib/signupConsent'

/*
 * 회원가입(API v3 6.1~6.3): 약관 동의 → 기업 이메일 인증 → 사업자 확인(가린 회사명 · 상태 · 예상 경로)
 * → 관심 분야(신규 회사만, 하나 이상 필수) → 가입 → 결과 안내(기업 관리자 / 관리자 후보: 서류 안내 / 승인 대기).
 * 자동 확인 결과는 가입 응답에서만 나오므로 가입 전에는 미리 보여 주지 않는다
 */
type StepId = 'consent' | 'email' | 'business' | 'interest'
const STEP_LABEL: Record<StepId, string> = { consent: '약관 동의', email: '기업 이메일 인증', business: '사업자 확인', interest: '관심 분야' }
type Profile = NonNullable<Parameters<ReturnType<typeof useStore>['login']>[0]>
type Done = { verification: Verification; check: AutoCheck; company: string; masked: string | null }

// 이메일 인증 오류 문구(API 6.1 오류 코드). 코드 불일치는 남은 횟수와 함께 따로 보여 준다
const CODE_ERROR: Partial<Record<EmailCodeError, string>> = {
  EMAIL_VERIFICATION_EXPIRED: '인증 코드가 만료되었습니다. 코드를 다시 받아 입력해 주십시오.',
  EMAIL_VERIFICATION_LOCKED: `코드를 ${MAX_CODE_FAILS}회 틀려 이 인증 요청이 잠겼습니다. 새 인증 요청을 해 주십시오.`,
  RESEND_TOO_SOON: '코드는 60초에 한 번만 받을 수 있습니다. 잠시 뒤 다시 받아 주십시오.',
}

function StepHeading({ children }: { children: string }) {
  const heading = useRef<HTMLHeadingElement>(null)
  useEffect(() => { heading.current?.focus({ preventScroll: true }) }, [])
  return <h1 ref={heading} tabIndex={-1} className="page-title">{children}</h1>
}

/** 가입 결과 안내: 응답의 연결 결과에 따라 다음 할 일 하나를 크게 */
function SignupResult({ done }: { done: Done }) {
  const { verification, check, company, masked } = done
  return (
    <div>
      <StepHeading>{verification === 'verified' ? `${company}의 기업 관리자가 되었습니다` : verification === 'candidate' ? '가입했습니다 · 관리자 후보입니다' : '가입했습니다 · 가입 승인 대기입니다'}</StepHeading>
      {verification === 'verified' && check.passed && (
        <>
          {/* 11-08: 자동 확인 통과 설명 문단은 뺐다(사용자 요청). 제목과 단추만 */}
          <Link to="/home?welcome=1" className={buttonClass('fill', 'lg', 'mt-8 w-full')}>맞춤 공고 보기 <ArrowRight className="size-4" /></Link>
        </>
      )}
      {verification === 'candidate' && !check.passed && (
        <>
          <p className="mt-4 rounded-lg border border-line bg-white px-4 py-3 text-[14px]">
            <span className="font-semibold">회사 자동 확인이 되지 않았습니다</span>
            <span className="mt-1 block text-muted">{check.reason}</span>
          </p>
          <p className="mt-5 text-[15px] leading-relaxed text-muted">아래 서류 두 가지를 내면 운영자가 회사 소속을 확인합니다. 확인되면 기업 관리자가 되고, 그 전에는 공개 자료로 만든 추천과 공고 조회만 할 수 있습니다.</p>
          <ul className="mt-4 space-y-2 text-[15px]">
            <li className="flex items-start gap-2"><FileText className="mt-0.5 size-4 shrink-0 text-muted" /><span className="font-semibold">사업자등록증</span></li>
            <li className="flex items-start gap-2"><FileText className="mt-0.5 size-4 shrink-0 text-muted" /><span><span className="font-semibold">재직 증빙 1가지</span><span className="block text-[13px] text-muted">재직증명서 · 4대보험 가입확인서 · 건강보험 자격득실확인서 중 하나</span></span></li>
          </ul>
          <div className="mt-8 flex flex-col gap-2 sm:flex-row">
            <Link to="/verify" className={buttonClass('fill', 'lg', 'flex-1')}>확인 서류 내기 <ArrowRight className="size-4" /></Link>
            <Link to="/home" className={buttonClass('line', 'lg')}>먼저 공고 둘러보기</Link>
          </div>
        </>
      )}
      {verification === 'joining' && (
        <>
          <p className="mt-3 text-[15px] leading-relaxed text-muted">{masked ?? company}의 기업 관리자에게 가입 요청을 보냈습니다. 관리자가 승인하면 회사 정보 · 추천 · 참여 준비를 함께 씁니다. 승인 전에는 전체 공고만 볼 수 있습니다.</p>
          <p className="mt-4 text-[14px] text-muted">
            이메일 도메인 확인 <span className="font-semibold text-ink">{check.passed ? '통과' : '통과하지 못함'}</span> · 관리자 승인 화면에 함께 표시됩니다.
          </p>
          <div className="mt-8 flex flex-col gap-2 sm:flex-row">
            <Link to="/verify" className={buttonClass('fill', 'lg', 'flex-1')}>가입 요청 보기 <ArrowRight className="size-4" /></Link>
            <Link to="/notices" className={buttonClass('line', 'lg')}>전체 공고 보기</Link>
          </div>
        </>
      )}
    </div>
  )
}

export default function Signup() {
  const { login, loadFields } = useStore()
  const navigate = useNavigate()
  const [step, setStep] = useState<StepId>('consent')
  const [direction, setDirection] = useState(1)
  const [f, setF] = useState({ company: '', bizNo: '', name: '', pw: '', pw2: '', email: '' })
  const [consents, setConsents] = useState<SignupConsents>({ service: false, privacy: false, updates: false })
  // 서버 약관(6.23, 11-10): 지금 적용 중인 버전 목록과 동의한 버전 ID. 화면의 초안 약관은 시연에서만 쓴다.
  // 목록을 못 받았거나 빈 목록이면 초안을 보이지 않고 다시 불러오게 한다(11-11 BE1: 동의 필수 스위치를 켜면 ID 없는 가입은 422라 초안으로는 가입을 끝낼 수 없다)
  const [policies, setPolicies] = useState<PolicyDocument[] | null>(null)
  const [policiesFailed, setPoliciesFailed] = useState(false)
  const [agreedIds, setAgreedIds] = useState<string[]>([])
  const loadPolicies = () => {
    setPoliciesFailed(false)
    const fail = () => { setPolicies(null); setPoliciesFailed(true) }
    // 빈 목록: 서버 약관이 없는 데이터(시연) → 화면의 초안 약관으로 받는다(서버의 빈 목록은 통로가 실패로 던진다)
    return loadSignupPolicies().then(list => { if (list.length) setPolicies(list); else setDraftConsent(true) }).catch(fail)
  }
  const [draftConsent, setDraftConsent] = useState(false)
  useEffect(() => { void loadPolicies() }, [])
  const serverPolicies = policies
  const policiesPending = !draftConsent && policies === null
  // 이메일 인증: 코드 받기 → 6자리 확인. 이메일을 바꾸면 처음부터 다시
  const [challenge, setChallenge] = useState<EmailChallenge | null>(null)
  const [typed, setTyped] = useState('')
  const [codeError, setCodeError] = useState<EmailCodeError | null>(null)
  const [now, setNow] = useState(() => Date.now())
  const [business, setBusiness] = useState<BusinessLookup>()
  const [fields, setPicked] = useState<string[]>([])
  const [done, setDone] = useState<Done | null>(null)
  // 관심 분야 칩은 서버 코드표(GET /interest-fields)로 그린다. 받으면 한 번 다시 그린다(못 받으면 앱에 든 코드표 v1)
  const [, setCatalogReady] = useState(false)
  useEffect(() => { void loadSignupCatalog().then(() => setCatalogReady(true)) }, [])
  // 보내는 중인 요청 · 서버가 거절한 이유(단계 아래 한 줄) · 가입 멱등 키(같은 입력의 재시도는 같은 키)
  const [pending, setPending] = useState<'code' | 'confirm' | 'signup' | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const signupKey = useRef<{ body: string; key: string } | null>(null)
  const signedIn = useSignedInTarget()
  const set =(k: keyof typeof f) => (e: { target: { value: string } }) => setF(previous => ({ ...previous, [k]: e.target.value }))

  const verified = !!challenge?.proofExpiresAt
  // 인증 증명은 10분 뒤 만료된다(11-09). 만료되면 인증을 풀어 코드를 다시 받을 수 있게 하고, 칸 아래에 만료 안내를 띄운다
  const proofExpiresAt = challenge?.proofExpiresAt
  useEffect(() => {
    if (!proofExpiresAt) return
    const expire = () => { setChallenge(null); setTyped(''); setCodeError('EMAIL_VERIFICATION_EXPIRED') }
    const wait = proofExpiresAt - Date.now()
    if (wait <= 0) { expire(); return }
    const timer = window.setTimeout(expire, wait)
    return () => window.clearTimeout(timer)
  }, [proofExpiresAt])
  // 코드 만료 · 재발송 대기를 1초마다 다시 그린다(인증을 마치면 멈춘다)
  useEffect(() => {
    if (!challenge || verified) return
    const timer = window.setInterval(() => setNow(Date.now()), 1000)
    return () => window.clearInterval(timer)
  }, [challenge, verified])
  const left = challenge ? challenge.expiresAt - now : 0
  const resendIn = challenge ? challenge.resendAt - now : 0

  // 신규 회사만 관심 분야를 받는다. 이미 가입한 회사면 회사의 관심 분야를 따르므로 단계를 건너뛴다
  const steps: StepId[] = business?.existingCompany ? ['consent', 'email', 'business'] : ['consent', 'email', 'business', 'interest']
  const index = steps.indexOf(step)
  const last = index === steps.length - 1
  const pwProblem = passwordProblem(f.pw)
  // 비밀번호 확인(11-08): 서버에는 보내지 않고 화면에서만 같은지 본다
  const pwMismatch = f.pw2 !== '' && f.pw2 !== f.pw
  const accountReady = f.name.trim() !== '' && verified && !pwProblem && f.pw2 === f.pw
  const ok = { consent: policiesPending ? false : serverPolicies ? serverPolicies.every(p => !p.required || agreedIds.includes(p.policyDocumentVersionId)) : hasRequiredConsents(consents), email: accountReady, business: business?.businessStatus === 'ACTIVE', interest: hasTechField(fields) }[step]

  const go = (to: StepId, dir: number) => { setDirection(dir); setStep(to); window.scrollTo({ top: 0 }) }

  // 이메일 인증 단계의 서버 오류: 코드 관련은 칸 아래 문구로, 그 밖(429 · 503 · 연결 실패)은 서버 문장 그대로
  function emailFailed(error: unknown) {
    if (!(error instanceof ApiError)) throw error
    setNow(Date.now())
    if (error.code === 'EMAIL_VERIFICATION_CODE_INVALID') setChallenge(c => c && { ...c, fails: c.fails + 1 })
    if (error.code === 'EMAIL_VERIFICATION_LOCKED') setChallenge(c => c && { ...c, locked: true })
    if (['EMAIL_ALREADY_EXISTS', 'EMAIL_VERIFICATION_CODE_INVALID', 'EMAIL_VERIFICATION_EXPIRED', 'EMAIL_VERIFICATION_LOCKED', 'RESEND_TOO_SOON'].includes(error.code)) return setCodeError(error.code as EmailCodeError)
    setNotice(error.retryAfter ? `${error.message} ${clock(error.retryAfter * 1000)} 뒤에 다시 시도해 주십시오.` : error.message)
  }

  // 처음 · 잠긴 뒤에는 새 인증 요청, 그 밖에는 재발송(이전 코드는 무효, 틀린 횟수는 그대로)
  async function sendCode() {
    setNotice(null)
    setPending('code')
    try {
      setChallenge(await sendEmailCode(f.email, challenge))
      setTyped('')
      setCodeError(null)
      setNow(Date.now())
    } catch (error) { emailFailed(error) } finally { setPending(null) }
  }
  async function confirmCode() {
    if (!challenge) return
    setNotice(null)
    setPending('confirm')
    try {
      setChallenge(await confirmEmail(challenge, typed))
      setCodeError(null)
    } catch (error) { emailFailed(error) } finally { setPending(null) }
  }

  // 사업자 확인: 이메일 인증 증명을 함께 보낸다. 증명이 만료됐다고 하면 인증을 풀어 이메일 단계에서 다시 받게 한다
  async function lookup(businessNumber: string, company: string): Promise<BusinessLookupResult> {
    const found = await lookupCompany(challenge, businessNumber, company)
    // 인증 만료 · 인증 필요(증명 무효)는 둘 다 인증을 풀어 코드를 다시 받게 한다(11-13: REQUIRED면 이메일 칸이 잠긴 채 멈췄다)
    if (found.kind === 'error' && (found.code === 'EMAIL_VERIFICATION_EXPIRED' || found.code === 'EMAIL_VERIFICATION_REQUIRED')) { setChallenge(null); setTyped(''); setCodeError('EMAIL_VERIFICATION_EXPIRED') }
    return found
  }

  function next(e: FormEvent) {
    e.preventDefault()
    if (!ok || pending) return
    setNotice(null)
    if (!last) return go(steps[index + 1], 1)
    void finish()
  }

  // 가입(6.2): 응답의 연결 결과로 확인됨 · 관리자 후보 · 승인 대기가 정해지고, 받은 토큰으로 바로 로그인한다
  async function finish() {
    // 서버 약관으로 받았으면 이 앱의 동의 기록(service · privacy · updates)도 그 종류로 채운다
    const agreedType = (type: PolicyDocument['policyType']) => !!serverPolicies?.some(p => p.policyType === type && agreedIds.includes(p.policyDocumentVersionId))
    const consent = signupConsentRecord(serverPolicies ? { service: agreedType('TERMS'), privacy: agreedType('PRIVACY'), updates: agreedType('EMAIL_NOTIFICATION') } : consents)
    if (!consent) return go('consent', -1)
    if (!challenge || !business) return go(!challenge ? 'email' : 'business', -1)
    const lookup = business
    const payload = { ...signupPayload({ email: f.email, password: f.pw, name: f.name, challenge, businessNumber: f.bizNo, companyName: f.company, fields, lookup }), ...(serverPolicies ? { agreedPolicyDocumentVersionIds: agreedIds.filter(id => serverPolicies.some(p => p.policyDocumentVersionId === id)) } : {}) }
    const body = JSON.stringify(payload)
    if (signupKey.current?.body !== body) signupKey.current = { body, key: newIdempotencyKey() }
    const profileOf = (r: { userId: string; companyId: string | null; company: string; verification: Verification; check: AutoCheck; server: boolean }) =>
      ({ name: payload.name, id: r.userId, email: payload.email, company: r.company, bizNo: f.bizNo, consent, example: false, verification: r.verification, role: r.verification === 'joining' ? '멤버' : '관리자', ...(r.server ? { server: true, companyId: r.companyId } : {}), ...(r.check.passed ? {} : { autoCheck: r.check.reason }) }) satisfies Profile
    setPending('signup')
    try {
      const result = await register(payload, challenge, lookup, signupKey.current.key, profileOf)
      signupKey.current = null
      // 계정은 만들어졌지만 자동 로그인만 실패(AUTO_LOGIN_FAILED): 로그인 화면에서 다시 로그인하게 안내한다
      if (result.autoLoginFailed) return navigate('/login', { replace: true, state: { email: payload.email, notice: 'auto-login-failed' } })
      if (result.accessToken) setAccessToken(result.accessToken)
      login(profileOf(result))
      // 새 회사는 가입 때 고른 관심 분야가 곧 회사 관심 분야(관리자 후보도 받아 와서 보이게, 잠금 없이)
      if (!lookup.existingCompany) loadFields(fields, null)
      setDone({ verification: result.verification, check: result.check, company: result.company, masked: lookup.maskedCompanyName })
      window.scrollTo({ top: 0 })
    } catch (error) {
      if (!(error instanceof ApiError)) throw error
      // 고칠 곳이 있는 단계로 돌려보내고 서버 문장을 그 단계 아래에 보인다
      if (error.code === 'EMAIL_ALREADY_EXISTS' || error.code === 'EMAIL_VERIFICATION_REQUIRED' || error.code === 'EMAIL_VERIFICATION_EXPIRED') {
        setChallenge(null)
        setCodeError(error.code === 'EMAIL_ALREADY_EXISTS' ? 'EMAIL_ALREADY_EXISTS' : 'EMAIL_VERIFICATION_EXPIRED')
        return go('email', -1)
      }
      if (error.code === 'PASSWORD_POLICY_VIOLATION') { setNotice(error.message); return go('email', -1) }
      if (error.code === 'BUSINESS_NOT_ACTIVE' || error.code === 'COMPANY_NAME_MISMATCH') { setBusiness(undefined); setNotice(error.message); return go('business', -1) }
      // 약관(11-10): 그사이 새 버전이 나왔거나 필수 약관이 빠졌으면 약관 단계로 돌아가 다시 동의받는다
      if (error.code === 'POLICY_VERSION_OUTDATED') { setAgreedIds([]); void loadPolicies(); setNotice(error.message); return go('consent', -1) }
      if (error.code === 'POLICY_CONSENT_REQUIRED') { void loadPolicies(); setNotice(error.message); return go('consent', -1) }
      if (error.code === 'INTEREST_INDUSTRIES_REQUIRED') { setNotice(error.message); return go('interest', -1) }
      if (error.code === 'IDEMPOTENCY_KEY_REUSED') { signupKey.current = null; return setNotice('입력이 바뀌어 다시 보내야 합니다. 가입하기를 한 번 더 눌러 주십시오.') }
      if (error.code === 'VALIDATION_ERROR' && error.fieldErrors.length) return setNotice(error.fieldErrors.map(e => e.reason).join(' '))
      // 503(11-06 BE1): 30일 지난 기업 자료를 정리하는 중 등. 아무것도 만들지 않았으니 잠시 뒤 다시
      if (error.status === 503) return setNotice('잠시 뒤 가입하기를 다시 눌러 주십시오. 서버가 이 회사 정보를 정리하고 있습니다.')
      setNotice(error.retryable ? `${error.message} 가입하기를 다시 눌러 주십시오.` : error.message)
    } finally { setPending(null) }
  }

  // 시연용: 지금 단계의 칸을 예시 값으로 채운다. 이메일 단계는 코드도 받아 둔다('확인'만 누르면 된다)
  function autofill() {
    // 약관: 필수 두 가지만 동의(선택인 서비스 소식은 비워 둔다)
    if (step === 'consent') return serverPolicies ? setAgreedIds(serverPolicies.filter(p => p.required).map(p => p.policyDocumentVersionId)) : setConsents({ service: true, privacy: true, updates: false })
    if (step === 'email') {
      setF(previous => ({ ...previous, name: SIGNUP_EXAMPLE.name, pw: DEMO_PASSWORD, email: SIGNUP_EXAMPLE.email }))
      // 코드까지 받아 둘 수 있으면(시연) 받아서 채운다. 서버는 칸만 채운다('인증 코드 받기'로 받는다)
      const ready = prefillEmailCode(SIGNUP_EXAMPLE.email)
      if (!ready) return
      setNow(Date.now())
      setChallenge(ready)
      setTyped(ready.code)
      setCodeError(null)
      return
    }
    setBusiness(undefined)
    setF(previous => ({ ...previous, company: SIGNUP_EXAMPLE.company, bizNo: SIGNUP_EXAMPLE.bizNo }))
  }

  const toggle = (v: string) => setPicked((p) => (p.includes(v) ? p.filter((x) => x !== v) : [...p, v]))
  const labels = steps.map(s => STEP_LABEL[s])
  const at = done ? labels.length : index

  if (signedIn) return <Navigate to={signedIn} replace />
  return (
    <AuthShell
      className="signup-shell"
      aside={
        <>
          <p className="auth-eyebrow">사이42</p>
          <p className="auth-headline">기업 이메일 인증부터<br />맞춤 공고까지.</p>
          <ol className="auth-steps mt-10 space-y-4">
            {labels.map((s, i) => (
              <li key={s} aria-current={i === at ? 'step' : undefined} className={`flex items-center gap-3 text-[15px] ${i === at ? 'font-semibold text-ink' : 'text-muted'}`}>
                <span className={`grid size-8 place-items-center rounded-full text-sm tabular-nums ${i === at ? 'bg-indigo text-white' : 'bg-white text-indigo'}`}>{i < at ? <Check className="size-4" strokeWidth={2.5} /> : i + 1}</span>
                {s}
              </li>
            ))}
          </ol>
          {done && <p className="auth-completion" role="status"><Check size={18} />가입 완료</p>}
        </>
      }
    >
      <p className="flex items-baseline justify-between gap-3 text-[14px] font-semibold tabular-nums text-indigo">
        <span>{done ? '가입 완료' : `${index + 1} / ${steps.length} · ${STEP_LABEL[step]}`}</span>
        {demoTools && !done && (step === 'consent' || step === 'email' || step === 'business') && (
          <button type="button" onClick={autofill} className="text-[13px] hover:underline">
            예시 값 채우기
          </button>
        )}
      </p>
      <div aria-hidden className="signup-progress mb-7 mt-4 flex gap-1.5">{steps.map((name, i) => <span key={name} className={`h-1 flex-1 rounded-full transition-colors duration-300 ${done || i <= index ? 'bg-indigo' : 'bg-line'}`} />)}</div>

      {done ? <SignupResult done={done} /> : (
        <form onSubmit={next}><SwitchContent value={step} direction={direction}>
          {step === 'consent' && (policiesPending ? <PolicyLoadState failed={policiesFailed} onRetry={() => void loadPolicies()} /> : serverPolicies ? <ServerSignupConsent policies={serverPolicies} agreed={agreedIds} onChange={setAgreedIds} /> : <SignupConsent value={consents} onChange={setConsents} />)}

          {step === 'email' && (
            <>
              <StepHeading>기업 이메일로 계정을 만듭니다</StepHeading>
              <div className="mt-8 space-y-5">
                <Field label="이름">
                  <input className={input} value={f.name} onChange={set('name')} required autoComplete="name" />
                </Field>
                <Field label="기업 이메일">
                  <span className="flex flex-col gap-2 sm:flex-row">
                    <input className={`${input} min-w-0 sm:flex-1`} type="email" value={f.email} readOnly={verified} onChange={(e) => { set('email')(e); setChallenge(null); setTyped(''); setCodeError(null) }} required autoComplete="email" placeholder="sample-d67e7512@example.invalid" />
                    {!verified && (
                      <Button type="button" onClick={() => void sendCode()} disabled={!f.email.includes('@') || (!!challenge && !challenge.locked && resendIn > 0) || pending === 'code'} variant="line" size="lg" className="shrink-0 tabular-nums">
                        {!challenge ? '인증 코드 받기' : challenge.locked ? '새 인증 요청' : '다시 받기'}{challenge && resendIn > 0 ? ` ${clock(resendIn)}` : ''}
                      </Button>
                    )}
                  </span>
                  {isFreeMail(f.email) && !verified && <span className="mt-2 block text-[13px] leading-relaxed text-muted">개인 메일로도 가입할 수 있지만, 회사 자동 확인을 할 수 없어 가입 뒤 확인 서류를 내야 합니다.</span>}
                </Field>
                {codeError === 'EMAIL_ALREADY_EXISTS' && (
                  <p role="alert" className="text-[14px] leading-relaxed">
                    <span className="font-semibold text-hot">이미 가입된 이메일입니다.</span>{' '}
                    <span className="text-muted">같은 이메일로는 다시 가입할 수 없습니다.</span>{' '}
                    <Link to="/login" state={{ email: f.email.trim().toLowerCase() }} className="font-semibold underline underline-offset-2">로그인하기</Link>
                  </p>
                )}
                {challenge && !verified && (
                  <Field label="인증 코드" hint={`메일로 보낸 6자리 숫자${challenge.code ? ` · ${CODE_HINT_LABEL} ${challenge.code}` : ''}`}>
                    <span className="flex gap-2">
                      <span className="relative min-w-0 flex-1">
                        <input className={`${input} pr-16 tabular-nums`} inputMode="numeric" maxLength={6} value={typed} disabled={challenge.locked} onChange={(e) => { setTyped(e.target.value.replace(/[^0-9]/g, '')); if (codeError === 'EMAIL_VERIFICATION_CODE_INVALID') setCodeError(null) }} onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); if (typed.length === 6 && !pending) void confirmCode() } }} autoComplete="one-time-code" autoFocus />
                        {!challenge.locked && <span aria-label={`코드 남은 시간 ${clock(left)}`} className={`absolute right-4 top-1/2 -translate-y-1/2 text-[14px] tabular-nums ${left > 0 ? 'text-muted' : 'text-hot'}`}>{clock(left)}</span>}
                      </span>
                      <Button type="button" onClick={() => void confirmCode()} disabled={typed.length !== 6 || challenge.locked || pending === 'confirm'} variant="fill" size="lg" className="shrink-0">확인</Button>
                    </span>
                    {codeError === 'EMAIL_VERIFICATION_CODE_INVALID' && <span role="alert" className="mt-2 block text-[13px] text-hot">코드가 맞지 않습니다. 메일의 6자리 숫자를 다시 확인해 주십시오.{KNOWS_REMAINING_TRIES && ` (남은 시도 ${MAX_CODE_FAILS - challenge.fails}회)`}</span>}
                    {codeError && CODE_ERROR[codeError] && <span role="alert" className="mt-2 block text-[13px] text-hot">{CODE_ERROR[codeError]}</span>}
                    {!codeError && left <= 0 && !challenge.locked && <span role="alert" className="mt-2 block text-[13px] text-hot">{CODE_ERROR.EMAIL_VERIFICATION_EXPIRED}</span>}
                  </Field>
                )}
                {verified && <p role="status" className="flex items-center gap-1.5 text-[14px] font-semibold text-teal"><Check className="size-4" strokeWidth={2.5} /> 이메일 인증을 마쳤습니다</p>}
                {/* 인증 코드를 받기 전(또는 인증 증명이 10분 지나 처음부터 다시 할 때)의 오류 */}
                {!challenge && codeError && CODE_ERROR[codeError] && <p role="alert" className="text-[13px] text-hot">{codeError === 'EMAIL_VERIFICATION_EXPIRED' ? '인증한 지 10분이 지나 이메일 인증이 만료되었습니다. 코드를 다시 받아 인증해 주십시오.' : CODE_ERROR[codeError]}</p>}
                {/* 비밀번호 규칙(BE 10-29): 8~16자, 영문 · 숫자 · 특수문자 각 1자 이상. 한글 · 공백은 바로, 16자 초과도 바로 알린다.
                    8자 미만은 다 칠 때까지 기다리고, 8자를 넘으면 빠진 종류를 알린다 */}
                <Field label="비밀번호">
                  <input className={input} type="password" value={f.pw} onChange={set('pw')} required minLength={8} aria-invalid={(f.pw !== '' && pwProblem === 'chars') || f.pw.length > 16 || pwProblem === 'mix' || undefined} aria-describedby="pw-rule" autoComplete="new-password" />
                  {f.pw !== '' && pwProblem === 'chars'
                    ? <span id="pw-rule" role="alert" className="mt-1.5 block text-[13px] text-hot">영문 대소문자, 숫자, 특수문자만 쓸 수 있습니다. 한글과 공백은 쓸 수 없습니다.</span>
                    : f.pw.length > 16
                      ? <span id="pw-rule" role="alert" className="mt-1.5 block text-[13px] text-hot">16자까지 쓸 수 있습니다. 지금 {f.pw.length}자입니다.</span>
                      : pwProblem === 'mix'
                        ? <span id="pw-rule" role="alert" className="mt-1.5 block text-[13px] text-hot">{passwordMissing(f.pw).join(', ')}{passwordMissing(f.pw).at(-1) === '영문' ? '을' : '를'} 1자 이상 넣어 주십시오.</span>
                        : <span id="pw-rule" className="mt-1.5 block text-[13px] leading-relaxed text-muted">8~16자, 영문 · 숫자 · 특수문자를 각각 1자 이상 넣어 주십시오.<br />사용 가능한 특수문자 32자: ! " # $ % &amp; ' ( ) * + , - . / : ; &lt; = &gt; ? @ [ ₩ ] ^ _ ` {'{'} | {'}'} ~</span>}
                </Field>
                <Field label="비밀번호 확인">
                  <input className={input} type="password" value={f.pw2} onChange={set('pw2')} required aria-invalid={pwMismatch || undefined} aria-describedby="pw2-rule" autoComplete="new-password" />
                  {pwMismatch && <span id="pw2-rule" role="alert" className="mt-1.5 block text-[13px] text-hot">비밀번호가 서로 다릅니다.</span>}
                </Field>
              </div>
              {!verified && <p className="mt-2 text-[13px] text-muted">기업 이메일 인증을 마치면 다음 단계로 넘어갈 수 있습니다.</p>}
            </>
          )}

          {step === 'business' && (
            <>
              <StepHeading>어느 회사로 가입하시나요?</StepHeading>
              <CompanyIntake businessNumber={f.bizNo} company={f.company} result={business} onChange={patch => setF(previous => ({ ...previous, ...patch }))} onResult={setBusiness} lookup={lookup} />
            </>
          )}

          {step === 'interest' && (
            <>
              <StepHeading>어떤 분야의 공고를 찾으시나요?</StepHeading>
              <p className="mt-2 text-[15px] leading-relaxed text-muted">고른 분야로 공고를 모아 맞춤 공고를 만듭니다. 새로 등록하는 회사는 기술 분야(AI · 데이터 · SW · 인프라)를 한 가지 이상 골라야 합니다. 가입 뒤 회사 정보에서 바꿀 수 있습니다.</p>
              <div className="mt-8">
                <InterestChips picked={fields} onToggle={toggle} compact />
              </div>
              <p className={`mt-4 text-[13px] tabular-nums ${hasTechField(fields) ? 'text-muted' : 'text-amber'}`}>{hasTechField(fields) ? `${fields.length}개 골랐습니다` : fields.length ? '산업 분야만 골랐습니다. 기술 분야를 하나 이상 고르면 가입할 수 있습니다' : '기술 분야를 하나 이상 고르면 가입할 수 있습니다'}</p>
            </>
          )}

          </SwitchContent>
          {/* 서버가 거절한 이유(가입 · 인증 요청 제한 · 연결 실패 등). 고칠 단계로 돌아온 뒤 그 단계 아래에 한 줄 */}
          {notice && <p role="alert" className="mt-6 text-[14px] leading-relaxed text-hot">{notice}</p>}
          <div className="signup-actions mt-10 flex items-center gap-3">
            {index > 0 && (
              <Button type="button" onClick={() => go(steps[index - 1], -1)} variant="line" size="lg" aria-label="이전 단계">
                <ArrowLeft className="size-4" />
              </Button>
            )}
            <Button type="submit" variant="fill" size="lg" className="flex-1" disabled={!ok || pending === 'signup'}>
              {step === 'consent' ? '동의하고 계속하기' : step === 'email' ? '사업자 확인하기' : !last ? '관심 분야 고르기' : pending === 'signup' ? '가입하는 중' : '가입하기'}
            </Button>
          </div>
        </form>
      )}
      {!done && (
        <p className="signup-login mt-6 text-[14px] text-muted">
          이미 계정이 있으신가요?{' '}
          <Link to="/login" className={btn.text}>
            로그인
          </Link>
        </p>
      )}
    </AuthShell>
  )
}
