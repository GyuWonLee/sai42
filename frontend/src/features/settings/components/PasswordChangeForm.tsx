import { useState } from 'react'
import { ApiError } from '../../../shared/api/httpClient'
import { Button } from '../../../shared/ui/Button'
import { showToast } from '../../../shared/ui/Toast'
import { passwordMissing, passwordProblem, PASSWORD_MAX, PASSWORD_MIN } from '../../auth/lib/signupFlow'

/*
 * 비밀번호 바꾸기 칸(API 6.19A PUT /users/me/password). 회원 설정 > 계정과 운영자 화면이 같이 쓴다.
 * 서버는 역할을 가리지 않는다(운영자도 같은 주소)
 */
const field = 'h-10 w-full max-w-xs rounded-md border border-line bg-white px-3 text-[14px] outline-none focus:border-ink'
const cancelClass = 'h-10 px-3 text-[14px] font-semibold text-faint hover:text-ink'

/** 429 Retry-After(초)를 분으로. 없으면 15분(서버 기준 창) */
export const retryMinutes = (error: ApiError) => Math.max(1, Math.ceil((error.retryAfter ?? 900) / 60))

export function PasswordChangeForm({ save, onDone, onCancel }: { save: (current: string, next: string) => Promise<unknown>; onDone: () => void; onCancel: () => void }) {
  const [sending, setSending] = useState(false)
  const [current, setCurrent] = useState('')
  const [next, setNext] = useState('')
  const [again, setAgain] = useState('')
  const [currentWrong, setCurrentWrong] = useState(false)
  const [left, setLeft] = useState<{ next?: boolean; again?: boolean }>({})
  const problem = next ? passwordProblem(next) : null
  const nextError = !next || !left.next ? ''
    : problem === 'chars' ? '영문 · 숫자 · 특수문자만 쓸 수 있습니다.'
    : problem === 'length' ? `${PASSWORD_MIN}~${PASSWORD_MAX}자로 넣어 주십시오.`
    : problem === 'mix' ? `${passwordMissing(next).join(', ')}${passwordMissing(next).at(-1) === '영문' ? '을' : '를'} 1자 이상 넣어 주십시오.`
    : next === current ? '지금 비밀번호와 다른 비밀번호를 넣어 주십시오.' : ''
  const againError = left.again && again && again !== next ? '새 비밀번호와 다릅니다.' : ''
  const ready = !!current && !!next && !problem && next !== current && again === next && !sending
  const submit = async () => {
    if (!ready) { setLeft({ next: true, again: true }); return }
    setSending(true)
    try {
      await save(current, next)
      onDone()
      showToast('비밀번호를 바꿨습니다. 다른 기기에서는 다시 로그인해야 합니다.')
    } catch (error) {
      if (!(error instanceof ApiError)) return showToast('비밀번호를 바꾸지 못했습니다.')
      if (error.code === 'PASSWORD_MISMATCH') return setCurrentWrong(true)
      if (error.code === 'TOO_MANY_REQUESTS') return showToast(`현재 비밀번호를 여러 번 틀렸습니다. ${retryMinutes(error)}분 뒤에 다시 시도해 주십시오.`)
      if (error.code === 'VALIDATION_ERROR' && error.fieldErrors.some((e) => e.field === 'newPassword')) return showToast('지금 비밀번호와 다른 비밀번호를 넣어 주십시오.')
      showToast(error.message)
    } finally { setSending(false) }
  }
  const enter = (e: React.KeyboardEvent) => { if (e.key === 'Enter') { e.preventDefault(); void submit() } }

  return <>
    <label className="grid gap-1 text-[13px] text-muted">현재 비밀번호
      <input autoFocus type="password" value={current} onChange={(e) => { setCurrent(e.target.value); setCurrentWrong(false) }} onKeyDown={enter} autoComplete="current-password" aria-invalid={currentWrong} className={field} />
      {currentWrong && <span className="text-hot">비밀번호가 맞지 않습니다.</span>}
    </label>
    <label className="grid gap-1 text-[13px] text-muted">새 비밀번호
      <input type="password" value={next} onChange={(e) => { setNext(e.target.value); setLeft({ ...left, next: false }) }} onBlur={() => setLeft({ ...left, next: true })} onKeyDown={enter} autoComplete="new-password" placeholder={`${PASSWORD_MIN}~${PASSWORD_MAX}자, 영문 · 숫자 · 특수문자 포함`} aria-invalid={!!nextError} className={field} />
      {nextError && <span className="text-hot">{nextError}</span>}
    </label>
    <label className="grid gap-1 text-[13px] text-muted">새 비밀번호 확인
      <input type="password" value={again} onChange={(e) => { setAgain(e.target.value); setLeft({ ...left, again: false }) }} onBlur={() => setLeft({ ...left, again: true })} onKeyDown={enter} autoComplete="new-password" aria-invalid={!!againError} className={field} />
      {againError && <span className="text-hot">{againError}</span>}
    </label>
    <div className="flex gap-2">
      <Button type="button" onClick={() => void submit()} disabled={!ready} variant="fill" size="md">저장</Button>
      <button type="button" onClick={onCancel} className={cancelClass}>취소</button>
    </div>
  </>
}
