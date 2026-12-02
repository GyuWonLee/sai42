import { useEffect, useMemo, useState } from 'react'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { ApiError, setAccessToken } from '../../../shared/api/httpClient'
import { Link, useNavigate } from '../../../shared/motion/NavigationMotion'
import { showToast } from '../../../shared/ui/Toast'
import { isCompanyAdmin } from '../lib/team'
import { teamGatewayFor } from '../lib/teamGateway'
import { Button, buttonClass } from '../../../shared/ui/Button'
import { AccountRows, retryMinutes, ROW_BUTTON, type AccountPanel } from './AccountRows'
import { ConsentHistory } from './ConsentHistory'

/*
 * 설정 > 내 계정(11-12 사용자 결정): 나 한 사람의 일인 이름 · 비밀번호 변경(API 6.19A)과 회원 탈퇴(6.19).
 * 팀 일인 관리자 넘기기는 팀원 탭에 남긴다. 마지막 관리자는 넘긴 뒤에 탈퇴할 수 있어 팀원 탭으로 보낸다
 */
const danger = 'inline-flex min-h-10 shrink-0 items-center justify-center rounded-lg border border-line-strong bg-white px-3.5 text-[14px] font-semibold text-hot transition-colors hover:border-hot disabled:cursor-not-allowed disabled:opacity-40'

export default function MyAccount() {
  const { user, logout } = useStore()
  const { status } = useAccess()
  const navigate = useNavigate()
  const gateway = useMemo(() => teamGatewayFor(user, user?.companyId), [user])
  const [opened, setOpened] = useState<AccountPanel | 'consents' | 'withdraw' | null>(null)
  // 다른 팀원이 있는 관리자는 탈퇴할 수 없다(API 6.19 LAST_ADMIN_WITHDRAWAL_BLOCKED). 혼자인 관리자는 탈퇴할 수 있다
  const admin = isCompanyAdmin(user) && status === 'verified'
  const [others, setOthers] = useState(0)
  useEffect(() => {
    if (!admin) return
    gateway.members().then((list) => setOthers(list.filter((m) => m.email !== user?.email).length)).catch(() => setOthers(0))
  }, [admin, gateway, user?.email])
  const lastAdmin = admin && others > 0
  const [password, setPassword] = useState('')
  const [passwordWrong, setPasswordWrong] = useState(false)
  const [sending, setSending] = useState(false)
  const withdraw = async () => {
    if (!password || sending) return
    setSending(true)
    try {
      await gateway.withdraw(password)
    } catch (error) {
      if (error instanceof ApiError && error.code === 'PASSWORD_MISMATCH') { setPasswordWrong(true); return }
      // 6.19A: 비밀번호 확인은 15분에 5번까지(비밀번호 변경과 같은 횟수)
      if (error instanceof ApiError && error.code === 'TOO_MANY_REQUESTS') { showToast(`비밀번호를 여러 번 틀렸습니다. ${retryMinutes(error)}분 뒤에 다시 시도해 주십시오.`); return }
      showToast(error instanceof ApiError ? error.message : '탈퇴하지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')
      return
    } finally { setSending(false) }
    setAccessToken(null)
    logout()
    navigate('/login', { replace: true, viewTransition: false })
    showToast('탈퇴했습니다. 같은 이메일로 다시 가입할 수 있습니다.')
  }

  return (
    <div className="workspace-panel mt-7 p-5 sm:p-7">
      {/* 탭 이름과 같은 '내 계정' 제목은 두지 않는다(11-12). 줄마다 이름표는 작게, 값 · 설명은 진하게 */}
      <section aria-label="내 계정">
        <ul>
          <li className="border-b border-line pb-4">
            <p className="text-[13px] text-faint">이메일</p>
            <p className="mt-0.5 break-all text-[15px] font-semibold">{user?.email}</p>
          </li>
          <AccountRows gateway={gateway} server={gateway.server} opened={opened} onOpen={setOpened} />
          <ConsentHistory opened={opened === 'consents'} onToggle={() => setOpened(opened === 'consents' ? null : 'consents')} />
          <li className="border-b border-line py-4">
            <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
              <div className="min-w-0 flex-1">
                <p className="text-[13px] text-faint">회원 탈퇴</p>
                <p className="mt-0.5 text-[14px] text-ink">{lastAdmin ? '관리자를 넘긴 뒤에 탈퇴할 수 있습니다.' : '탈퇴하면 이 계정으로 다시 로그인할 수 없습니다.'}</p>
              </div>
              {lastAdmin ? (
                <Link to="/settings?tab=team" className={buttonClass('line', 'md', ROW_BUTTON)}>관리자 넘기기</Link>
              ) : (
                <Button type="button" aria-expanded={opened === 'withdraw'} onClick={() => setOpened(opened === 'withdraw' ? null : 'withdraw')} variant="line" size="md" className={ROW_BUTTON}>
                  회원 탈퇴
                </Button>
              )}
            </div>
            {!lastAdmin && opened === 'withdraw' && (
              <div role="group" aria-label="회원 탈퇴 확인" className="mt-3 rounded-lg border border-line bg-white px-3.5 py-3">
                <p className="text-[14px] font-semibold">정말 탈퇴하시겠습니까?</p>
                <ul className="mt-2 space-y-1 text-[13px] leading-relaxed text-muted">
                  {status === 'candidate' && <li>진행 중인 소속 확인을 철회하고, 낸 서류를 파기합니다</li>}
                  {status === 'joining' && <li>기다리는 합류 요청을 취소합니다</li>}
                  {status === 'verified' && <li>{user?.company} 연결이 끊기고, 내가 저장한 공고와 AI 대화가 지워집니다. 회사 정보 · 참여 준비처럼 팀이 함께 쓰는 자료는 남습니다</li>}
                  {/* 마지막 회원 탈퇴(11-06 BE1): 회사 자료는 30일 보관. 30일 안에 같은 회사로 가입해 관리자가 되면 그대로 보인다 */}
                  {status === 'verified' && admin && others === 0 && <li>회사에 남는 팀원이 없어 회사 정보 · 자료는 30일 동안 보관합니다. 30일 안에 같은 회사로 다시 가입해 관리자가 되면 그대로 이어서 쓸 수 있고, 지나면 지워집니다</li>}
                  <li>같은 이메일로 다시 가입할 수 있지만, 지난 기록은 옮겨지지 않습니다</li>
                </ul>
                <input type="password" value={password} onChange={(e) => { setPassword(e.target.value); setPasswordWrong(false) }} onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); void withdraw() } }} autoComplete="current-password" placeholder="비밀번호" aria-label="비밀번호 확인" aria-invalid={passwordWrong} className="mt-3 h-10 w-full max-w-xs rounded-md border border-line bg-white px-3 text-[14px] outline-none focus:border-ink" />
                {passwordWrong && <p className="mt-1.5 text-[13px] text-hot">비밀번호가 맞지 않습니다.</p>}
                <div className="mt-3 flex gap-2">
                  <button type="button" onClick={() => void withdraw()} disabled={!password || sending} className={danger}>탈퇴하기</button>
                  <button type="button" onClick={() => setOpened(null)} className="h-10 px-3 text-[14px] font-semibold text-faint hover:text-ink">취소</button>
                </div>
              </div>
            )}
          </li>
        </ul>
      </section>
    </div>
  )
}
