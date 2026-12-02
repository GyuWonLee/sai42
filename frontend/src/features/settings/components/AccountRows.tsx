import { useState } from 'react'
import { useStore } from '../../../app/store'
import { useReloadServerUser } from '../../../app/layout/AppLayout'
import { ApiError } from '../../../shared/api/httpClient'
import { Button } from '../../../shared/ui/Button'
import { showToast } from '../../../shared/ui/Toast'
import { PasswordChangeForm } from './PasswordChangeForm'
import type { TeamGateway } from '../lib/teamGateway'

/*
 * 설정 > 계정의 이름 · 비밀번호 변경(API 6.19A, 11-11 BE1). 회원 탈퇴 줄과 같은 모양: 한 줄에 이름과 설명, 누르면 그 자리에서 펼친다.
 * 펼친 칸은 흰 바탕 · 가는 테두리(회색 상자를 쓰지 않는다)
 */
export type AccountPanel = 'name' | 'password'
const field = 'h-10 w-full max-w-xs rounded-md border border-line bg-white px-3 text-[14px] outline-none focus:border-ink'
const panel = 'mt-3 rounded-lg border border-line bg-white px-3.5 py-3'
const cancel = 'h-10 px-3 text-[14px] font-semibold text-faint hover:text-ink'

export { retryMinutes } from './PasswordChangeForm'
/** 내 계정 줄 오른쪽 단추: 모두 같은 폭으로 오른쪽 끝을 맞춘다(11-12) */
export const ROW_BUTTON = 'w-36 shrink-0'

export function AccountRows({ gateway, server, opened, onOpen }: { gateway: Pick<TeamGateway, 'rename' | 'changePassword'>; server: boolean; opened: string | null; onOpen: (panel: AccountPanel | null) => void }) {
  const { user, login } = useStore()
  const reloadUser = useReloadServerUser()
  const [sending, setSending] = useState(false)
  // 이름
  const [name, setName] = useState('')
  const trimmed = name.trim()
  const nameError = trimmed.length > 50 ? '50자 이하로 넣어 주십시오.' : ''
  const openName = () => { setName(user?.name ?? ''); onOpen(opened === 'name' ? null : 'name') }
  const saveName = async () => {
    if (!trimmed || nameError || sending || trimmed === user?.name) return
    setSending(true)
    try {
      await gateway.rename(trimmed)
      // 지금 계정에 이름만 바꿔 넣는다. login에 이름만 주면 예시 계정으로 바뀌어 회사 연결이 사라졌다(11-13)
      const renamed = () => { if (user) login({ ...user, name: trimmed }) }
      if (server) await reloadUser().catch(renamed)
      else renamed()
      onOpen(null)
      showToast('이름을 바꿨습니다.')
    } catch (error) {
      showToast(error instanceof ApiError ? (error.fieldErrors[0]?.reason ?? error.message) : '이름을 바꾸지 못했습니다.')
    } finally { setSending(false) }
  }
  const openPassword = () => onOpen(opened === 'password' ? null : 'password')
  const enter = (run: () => void) => (e: React.KeyboardEvent) => { if (e.key === 'Enter') { e.preventDefault(); run() } }

  return <>
    <li className="border-b border-line py-4">
      <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
        <div className="min-w-0 flex-1">
          <p className="text-[13px] text-faint">이름</p>
          <p className="mt-0.5 text-[15px] font-semibold">{user?.name}</p>
        </div>
        <Button type="button" aria-expanded={opened === 'name'} onClick={openName} variant="line" size="md" className={ROW_BUTTON}>이름 바꾸기</Button>
      </div>
      {opened === 'name' && (
        <div role="group" aria-label="이름 바꾸기" className={panel}>
          <input autoFocus value={name} onChange={(e) => setName(e.target.value)} onKeyDown={enter(() => void saveName())} maxLength={60} autoComplete="name" placeholder="새 이름" aria-label="새 이름" aria-invalid={!!nameError} className={field} />
          {nameError && <p className="mt-1.5 text-[13px] text-hot">{nameError}</p>}
          <div className="mt-3 flex gap-2">
            <Button type="button" onClick={() => void saveName()} disabled={!trimmed || !!nameError || sending || trimmed === user?.name} variant="fill" size="md">저장</Button>
            <button type="button" onClick={() => onOpen(null)} className={cancel}>취소</button>
          </div>
        </div>
      )}
    </li>
    <li className="border-b border-line py-4">
      <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
        <div className="min-w-0 flex-1">
          <p className="text-[13px] text-faint">비밀번호</p>
          <p className="mt-0.5 text-[14px] text-ink">바꾸면 다른 기기는 다시 로그인해야 합니다.</p>
        </div>
        <Button type="button" aria-expanded={opened === 'password'} onClick={openPassword} variant="line" size="md" className={ROW_BUTTON}>비밀번호 바꾸기</Button>
      </div>
      {opened === 'password' && (
        <div role="group" aria-label="비밀번호 바꾸기" className={`${panel} grid gap-3`}>
          <PasswordChangeForm save={gateway.changePassword} onDone={() => onOpen(null)} onCancel={() => onOpen(null)} />
        </div>
      )}
    </li>
  </>
}
