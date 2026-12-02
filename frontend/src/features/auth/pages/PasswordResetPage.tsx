import { useEffect, useRef, useState, type FormEvent } from 'react'
import { Link, useNavigate } from '../../../shared/motion/NavigationMotion'
import { useLocation } from 'react-router'
import { AuthShell } from '../components/AuthShell'
import { btn, input } from '../../../shared/ui/controlStyles'
import { Button } from '../../../shared/ui/Button'
import { Field } from '../../../shared/ui/Field'
import { ApiError } from '../../../shared/api/httpClient'
import { completePasswordReset, requestPasswordReset, resendPasswordReset, type IssuedCode } from '../api/authApi'
import { clock, passwordMissing, passwordProblem, PASSWORD_MAX, PASSWORD_MIN } from '../lib/signupFlow'
import { CODE_HINT_LABEL } from '../api/signupSource'

/*
 * 로그인 전 비밀번호 재설정(API 6.19B, BE1 11-12). 이메일 → 6자리 코드 + 새 비밀번호 → 로그인 화면.
 * 서버는 가입 여부를 드러내지 않아 없는 이메일에도 같은 응답을 준다. 그래서 '가입된 이메일이면 보냈다'고만 말한다.
 * 바꾸면 모든 기기의 로그인이 끊긴다
 */
const CODE_ERROR: Record<string, string> = {
  EMAIL_VERIFICATION_CODE_INVALID: '코드가 맞지 않습니다. 메일의 6자리 숫자를 다시 확인해 주십시오.',
  EMAIL_VERIFICATION_EXPIRED: '인증 코드가 만료되었습니다. 코드를 다시 받아 입력해 주십시오.',
  EMAIL_VERIFICATION_LOCKED: '코드를 여러 번 틀려 이 인증 요청이 잠겼습니다. 코드를 새로 받아 주십시오.',
}
const minutes = (error: ApiError) => Math.max(1, Math.ceil((error.retryAfter ?? 600) / 60))

export default function PasswordResetPage() {
  const navigate = useNavigate()
  const [email, setEmail] = useState(((useLocation().state ?? {}) as { email?: string }).email ?? '')
  // 지금 칸에 적힌 주소(11-13): 코드 요청이 오가는 사이 주소를 바꾸면 늦게 온 응답은 버린다
  const typed = useRef(email)
  typed.current = email.trim().toLowerCase()
  const [issued, setIssued] = useState<(IssuedCode & { email: string; locked?: boolean }) | null>(null)
  const [code, setCode] = useState('')
  const [pw, setPw] = useState('')
  const [again, setAgain] = useState('')
  const [left, setLeft] = useState({ pw: false, again: false })
  const [error, setError] = useState<string | null>(null)
  const [pending, setPending] = useState<'send' | 'save' | null>(null)
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => { if (!issued) return; const t = window.setInterval(() => setNow(Date.now()), 1000); return () => window.clearInterval(t) }, [issued])

  const expiresIn = issued ? Date.parse(issued.codeExpiresAt) - now : 0
  const resendIn = issued && !issued.locked ? Date.parse(issued.resendAvailableAt) - now : 0
  const problem = pw ? passwordProblem(pw) : null
  const pwError = !pw || !left.pw ? ''
    : problem === 'chars' ? '영문 · 숫자 · 특수문자만 쓸 수 있습니다.'
    : problem === 'length' ? `${PASSWORD_MIN}~${PASSWORD_MAX}자로 넣어 주십시오.`
    : problem === 'mix' ? `${passwordMissing(pw).join(', ')}${passwordMissing(pw).at(-1) === '영문' ? '을' : '를'} 1자 이상 넣어 주십시오.` : ''
  const againError = left.again && again && again !== pw ? '새 비밀번호와 다릅니다.' : ''
  const ready = !!issued && issued.email === typed.current && !issued.locked && code.length === 6 && !!pw && !problem && again === pw && pending === null

  async function send() {
    const address = email.trim().toLowerCase()
    if (!address.includes('@') || pending) return
    setPending('send'); setError(null)
    try {
      const fresh = !issued || issued.locked || issued.email !== address
      const { data } = fresh ? await requestPasswordReset(address) : await resendPasswordReset(issued.challengeId, address)
      if (typed.current !== address) return
      setIssued({ ...data, email: address }); setCode(''); setNow(Date.now())
    } catch (cause) {
      if (!(cause instanceof ApiError)) throw cause
      if (typed.current !== address) return
      setError(cause.code === 'TOO_MANY_REQUESTS' ? `코드 요청이 너무 많습니다. ${minutes(cause)}분 뒤에 다시 시도해 주십시오.` : cause.message)
    } finally { setPending(null) }
  }

  async function save(e: FormEvent) {
    e.preventDefault()
    if (!ready || !issued) { setLeft({ pw: true, again: true }); return }
    setPending('save'); setError(null)
    try {
      await completePasswordReset(issued.challengeId, issued.email, code, pw)
      navigate('/login', { replace: true, state: { email: issued.email, notice: 'password-reset' } })
    } catch (cause) {
      if (!(cause instanceof ApiError)) throw cause
      if (cause.code === 'EMAIL_VERIFICATION_LOCKED' || cause.code === 'EMAIL_VERIFICATION_EXPIRED') setIssued({ ...issued, locked: true })
      setError(cause.code === 'TOO_MANY_REQUESTS' ? `시도가 너무 많습니다. ${minutes(cause)}분 뒤에 다시 시도해 주십시오.` : CODE_ERROR[cause.code] ?? cause.message)
    } finally { setPending(null) }
  }

  return (
    <AuthShell className="login-shell" aside={<><p className="auth-eyebrow">사이42</p><p className="auth-headline">비밀번호를<br />새로 정합니다.</p></>}>
      <h1 className="page-title">비밀번호 재설정</h1>
      <form onSubmit={save} className="mt-8 space-y-5">
        <Field label="이메일" hint={issued && !issued.locked ? '인증 코드를 보냈습니다. 메일이 오지 않으면 가입한 이메일인지 확인해 주십시오.' : undefined}>
          <span className="flex flex-col gap-2 sm:flex-row">
            <input className={`${input} min-w-0 sm:flex-1`} type="email" value={email} onChange={(e) => { setEmail(e.target.value); setIssued(null); setError(null) }} autoComplete="username" placeholder="sample-d67e7512@example.invalid" />
            <Button type="button" onClick={() => void send()} disabled={!email.includes('@') || resendIn > 0 || pending === 'send'} variant="line" size="lg" className="shrink-0 tabular-nums">
              {!issued ? '인증 코드 받기' : issued.locked ? '새 인증 요청' : '다시 받기'}{resendIn > 0 ? ` ${clock(resendIn)}` : ''}
            </Button>
          </span>
        </Field>
        {issued && <>
          <Field label="인증 코드" hint={`메일로 보낸 6자리 숫자${issued.devCode ? ` · ${CODE_HINT_LABEL} ${issued.devCode}` : ''}`}>
            <span className="relative block">
              <input className={`${input} pr-16 tabular-nums`} inputMode="numeric" maxLength={6} value={code} disabled={issued.locked} onChange={(e) => { setCode(e.target.value.replace(/[^0-9]/g, '')); setError(null) }} autoComplete="one-time-code" autoFocus />
              {!issued.locked && <span aria-label={`코드 남은 시간 ${clock(expiresIn)}`} className={`absolute right-4 top-1/2 -translate-y-1/2 text-[14px] tabular-nums ${expiresIn > 0 ? 'text-muted' : 'text-hot'}`}>{clock(expiresIn)}</span>}
            </span>
          </Field>
          <Field label="새 비밀번호">
            <input className={input} type="password" value={pw} onChange={(e) => { setPw(e.target.value); setLeft({ ...left, pw: false }) }} onBlur={() => setLeft({ ...left, pw: true })} autoComplete="new-password" placeholder={`${PASSWORD_MIN}~${PASSWORD_MAX}자, 영문 · 숫자 · 특수문자 포함`} aria-invalid={!!pwError} />
            {pwError && <span role="alert" className="mt-1.5 block text-[13px] text-hot">{pwError}</span>}
          </Field>
          <Field label="새 비밀번호 확인">
            <input className={input} type="password" value={again} onChange={(e) => { setAgain(e.target.value); setLeft({ ...left, again: false }) }} onBlur={() => setLeft({ ...left, again: true })} autoComplete="new-password" aria-invalid={!!againError} />
            {againError && <span role="alert" className="mt-1.5 block text-[13px] text-hot">{againError}</span>}
          </Field>
        </>}
        {error && <p role="alert" className="text-[14px] leading-relaxed text-hot">{error}</p>}
        {issued && <Button type="submit" variant="fill" size="lg" className="w-full" disabled={!ready}>{pending === 'save' ? '바꾸는 중' : '비밀번호 바꾸기'}</Button>}
      </form>
      <p className="mt-5 text-right text-[14px] text-muted">
        <Link to="/login" className={btn.text}>로그인으로 돌아가기</Link>
      </p>
    </AuthShell>
  )
}
