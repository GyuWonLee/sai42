import { useState, type FormEvent } from 'react'
import { syncHiddenNotices } from '../../notices/api/hiddenNoticeApi'
import { Navigate, useLocation } from 'react-router'
import { useSignedInTarget } from '../lib/signedInTarget'
import { Link, useNavigate } from '../../../shared/motion/NavigationMotion'
import { AuthShell } from '../components/AuthShell'
import { btn, input } from '../../../shared/ui/controlStyles'
import { Button } from '../../../shared/ui/Button'
import { Field } from '../../../shared/ui/Field'
import { DEFAULT_USER, DEMO_PASSWORD } from '../../company/data/company'
import { ApiError } from '../../../shared/api/httpClient'
import { EXPLORE_ROLES, exploreAs, signIn, type LoginOutcome } from '../api/loginSource'
import { demoTools, useStore } from '../../../app/store'

type Profile = NonNullable<Parameters<ReturnType<typeof useStore>['login']>[0]>
// 승인 대기 · 연결 없음은 맞춤 공고 · 회사 정보를 볼 수 없어 가입 요청 화면으로 들어간다(API 4.1 규칙 5)
const landing = (account: Profile) => (account.verification === 'joining' || account.verification === 'detached' ? '/verify' : '/home')

export default function Login() {
  const { login, loadFields, loadHidden, setOperator, lastUser } = useStore()
  const navigate = useNavigate()
  // 가입 화면에서 넘어온 경우: 이미 가입된 이메일(409) · 가입은 됐지만 자동 로그인 실패(AUTO_LOGIN_FAILED)
  // 세션 만료(expired): 토큰을 다시 받지 못해 로그인 화면으로 돌아온 경우
  const from = (useLocation().state ?? {}) as { email?: string; notice?: 'auto-login-failed' | 'expired' | 'password-reset' }
  const [id, setId] = useState(from.email ?? '')
  const [pw, setPw] = useState('')
  // 빈칸 · 로그인 실패(401 LOGIN_FAILED) · 시도 횟수 초과(429 TOO_MANY_REQUESTS) · 그 밖의 서버 오류(message). 실패 원인(계정 없음 · 비밀번호 틀림 · 잠김)은 나누지 않는다
  const [error, setError] = useState<null | 'empty' | 'failed' | { retryMinutes: number } | { message: string }>(null)
  const [pending, setPending] = useState(false)
  const signedIn = useSignedInTarget()

  // 로그인(6.21): 데이터 통로(loginSource)가 서버 · 시연을 정한다. 화면은 결과만 받아 들어간다
  function enter(outcome: LoginOutcome) {
    // 운영자는 회사 화면이 아니라 운영자 화면으로 간다
    if (outcome.kind === 'operator') {
      setOperator(outcome.email)
      return navigate('/admin', { replace: true })
    }
    login(outcome.profile as Profile)
    if (outcome.interests) loadFields(outcome.interests.fields, outcome.interests.meta)
    void syncHiddenNotices(loadHidden)
    navigate(landing(outcome.profile as Profile))
  }

  async function submit(e: FormEvent) {
    e.preventDefault()
    if (pending) return
    if (!id || !pw) return setError('empty')
    const email = id.trim().toLowerCase()
    setPending(true)
    setError(null)
    try {
      enter(await signIn(email, pw, lastUser))
    } catch (error) {
      if (!(error instanceof ApiError)) throw error
      if (error.code === 'LOGIN_FAILED') return setError('failed')
      if (error.code === 'TOO_MANY_REQUESTS') return setError({ retryMinutes: Math.max(1, Math.ceil((error.retryAfter ?? 60) / 60)) })
      setError({ message: error.message })
    } finally {
      setPending(false)
    }
  }

  if (signedIn) return <Navigate to={signedIn} replace />
  return (
    <AuthShell
      className="login-shell"
      aside={
        <><p className="auth-eyebrow">공고와 우리 회사 사이</p><p className="auth-headline">수많은 공고 사이, <br /><span>우리 기업에 맞는 기회를 찾다.</span></p><p className="auth-description">우리 회사에 맞는 공고부터 참여 준비까지.<br />사이42에서 이어가세요.</p></>
      }
    >
      <div className="flex flex-wrap items-baseline gap-x-3 gap-y-1">
        <h1 className="page-title mr-auto">로그인</h1>
        {/* 시연용: 예시 계정 이메일과 비밀번호를 채운다 */}
        {demoTools && <button
          type="button"
          onClick={() => {
            setId(DEFAULT_USER.email)
            setPw(DEMO_PASSWORD)
            setError(null)
          }}
          className="text-[13px] font-semibold text-indigo hover:underline"
        >
          예시 값 채우기
        </button>}
      </div>
      <p className="auth-form-intro">우리 회사의 다음 기회를 만나보세요.</p>
      {from.notice === 'expired' && (
        <p role="status" className="mt-6 rounded-lg border border-line bg-white px-4 py-3 text-[14px]">
          <span className="font-semibold">로그인이 만료되었습니다</span>
          <span className="mt-1 block leading-relaxed text-muted">다시 로그인해 주십시오.</span>
        </p>
      )}
      {from.notice === 'password-reset' && (
        <p role="status" className="mt-6 rounded-lg border border-line bg-white px-4 py-3 text-[14px]">
          <span className="font-semibold">비밀번호를 바꿨습니다</span>
          <span className="mt-1 block leading-relaxed text-muted">새 비밀번호로 로그인해 주십시오.</span>
        </p>
      )}
      {from.notice === 'auto-login-failed' && (
        <p role="status" className="mt-6 rounded-lg border border-line bg-white px-4 py-3 text-[14px]">
          <span className="font-semibold">가입은 완료되었습니다</span>
          <span className="mt-1 block leading-relaxed text-muted">자동 로그인이 되지 않았습니다. 가입한 이메일과 비밀번호로 다시 로그인해 주십시오.</span>
        </p>
      )}
      <form onSubmit={submit} className="mt-8 space-y-5">
        <Field label="이메일">
          <input className={input} type="email" value={id} onChange={(e) => setId(e.target.value)} autoComplete="username" placeholder="sample-d67e7512@example.invalid" />
        </Field>
        {/* 링크는 칸 이름표(label) 밖에 둔다(11-13: 안에 있으면 칸 이름이 '비밀번호 비밀번호를 잊으셨나요?'로 읽혔다) */}
        <div>
          <Field label="비밀번호">
            <input className={input} type="password" value={pw} onChange={(e) => setPw(e.target.value)} autoComplete="current-password" />
          </Field>
          <Link to="/password-reset" state={{ email: id.trim().toLowerCase() || undefined }} className="mt-1.5 inline-block text-[13px] text-muted hover:text-ink hover:underline">비밀번호를 잊으셨나요?</Link>
        </div>
        {error && (
          <p role="alert" className="text-[14px] leading-relaxed text-hot">
            {error === 'empty' ? '이메일과 비밀번호를 입력해 주십시오.'
              : error === 'failed' ? '이메일 또는 비밀번호가 맞지 않습니다.'
              : 'message' in error ? error.message
              : `로그인 시도가 너무 많습니다. ${error.retryMinutes}분 뒤에 다시 시도해 주십시오.`}
          </p>
        )}
        <Button type="submit" variant="fill" size="lg" className="w-full" disabled={pending}>{pending ? '로그인하는 중' : '로그인'}</Button>
      </form>
      <p className="mt-5 text-right text-[14px] text-muted">
        아직 계정이 없으신가요?{' '}
        <Link to="/signup" className={btn.text}>
          회원가입
        </Link>
      </p>

      {/* 역할별로 둘러보기: 예시 회사(포티투마루)의 관리자 · 일반 팀원, 조회 전용인 관리자 후보 · 승인 대기 · 연결 없음, 사이42 운영자로 바로 들어간다 */}
      {/* 둘러볼 계정이 있을 때만(시연 데이터에만 있다, 11-06) */}
      {EXPLORE_ROLES.length > 0 && <details className="auth-demo mt-8 border-t border-line pt-6">
        <summary className="text-[14px] font-semibold text-muted">역할별로 둘러보기</summary>
        <div className="mt-3 grid gap-2 sm:grid-cols-3">
          {EXPLORE_ROLES.map((r) => (
            <button
              key={r.key}
              type="button"
              onClick={() => enter(exploreAs(r.key))}
              className="flex flex-col items-start rounded-lg border border-line bg-white px-3.5 py-3 text-left transition-colors hover:border-indigo/50 hover:bg-indigo-soft"
            >
              <span className={`rounded-md px-1.5 py-0.5 text-[11px] font-bold ${r.tone}`}>{r.badge}</span>
              <span className="mt-2 text-[15px] font-bold">{r.title}</span>
              <span className="mt-0.5 text-[12px] leading-snug text-muted">{r.desc}</span>
            </button>
          ))}
        </div>
      </details>}
    </AuthShell>
  )
}
