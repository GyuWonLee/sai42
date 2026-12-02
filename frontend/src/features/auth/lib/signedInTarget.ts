import { useState } from 'react'
import { useLocation } from 'react-router'
import { useStore } from '../../../app/store'

/**
 * 이미 로그인한 채로 로그인 · 가입 주소에 들어오면(주소 직접 입력 · 뒤로 가기) 입력 화면 대신 들어갈 곳을 돌려준다(11-12).
 * 들어온 순간의 상태만 본다: 가입을 마쳐 결과 안내를 보는 중이거나 로그인 직후 이동할 때는 보내지 않는다.
 * 운영자는 운영자 화면, 승인 대기 · 연결 없음은 가입 요청 화면, 나머지는 맞춤 공고.
 * 서버 계정의 로그인이 이미 끝났으면 그쪽 화면이 refresh에 실패해 로그인 화면(만료 안내)으로 다시 보낸다.
 * ?switch: 개발 도구에서 다른 계정으로 바꿔 들어갈 때는 보내지 않는다
 */
export function useSignedInTarget(): string | null {
  const { user, operator } = useStore()
  const [target] = useState(() =>
    operator ? '/admin'
      : !user ? null
      : user.verification === 'joining' || user.verification === 'detached' ? '/verify'
      : '/home')
  const switching = new URLSearchParams(useLocation().search).has('switch')
  return switching ? null : target
}
