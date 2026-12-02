import { useEffect, useState } from 'react'
import { ArrowRight, Check } from 'lucide-react'
import { AnimatePresence } from 'motion/react'
import Modal from '../../../shared/ui/Modal'
import { Link } from '../../../shared/motion/NavigationMotion'
import { Button, buttonClass } from '../../../shared/ui/Button'
import { useStore } from '../../../app/store'
import { listenVerifyPrompt } from '../lib/verificationPrompt'

/*
 * 회사 확인 권하기(BE1 10-28 가입 소속 확인 MVP 방향): 관리자 후보가 잠긴 기능을 누르면 작은 알림 대신 이 창을 띄운다.
 * 가입은 먼저 받고 공개 자료로 만든 추천은 바로 보게 하되, 확인하면 무엇이 좋아지는지(+N건 판정)를 크게 보여 준다.
 * 승인 대기(이미 관리자가 있는 회사)는 서류를 내지 않고 관리자 승인만 기다리므로 이 창을 쓰지 않는다(알림 그대로).
 * 처리 시간 '보통 1영업일'은 운영 목표가 정해질 때까지의 잠정 문구다
 */
// 받침이 있으면 '은', 없으면 '는'
const topic = (word: string) => ((word.charCodeAt(word.length - 1) - 0xac00) % 28 ? '은' : '는')

const UNLOCKS = ['회사 실적 · 인증 입력', '자료 올리기와 읽은 값 확인', '사이42에게 묻기', '참여 자격 분석 요청', '공고 저장과 참여 준비']

export function VerifyPrompt() {
  const [what, setWhat] = useState<string | null>(null)
  const { user, notices } = useStore()
  useEffect(() => {
    listenVerifyPrompt(setWhat)
    return () => listenVerifyPrompt(null)
  }, [])
  // 회사 정보가 없어 판정하지 못한 조건이 있는 공고(마감 · 취소 제외): 회사 확인 뒤 정보를 넣으면 판정할 수 있다
  const gain = notices.filter(n => (n.noticeStatus === 'OPEN' || n.noticeStatus === 'UNKNOWN') && n.quals.some(q => q.state === '정보 부족')).length
  const submitted = !!user?.proof
  const close = () => setWhat(null)
  return (
    <AnimatePresence>
      {what !== null && (
        <Modal title={submitted ? '운영자가 회사 서류를 확인하고 있습니다' : '회사 확인을 마치면 추천이 더 정확해집니다'} onClose={close}>
          <div className="verify-prompt">
            {what && <p className="verify-prompt-what">{what}{topic(what)} 회사 확인을 마친 뒤에 쓸 수 있습니다.</p>}
            {!submitted && gain > 0 && (
              <div className="verify-prompt-gain">
                <strong>+{gain}건</strong>
                <span>
                  <b>공고를 더 판정할 수 있습니다</b>
                  지금은 공개 자료로만 판정해서, 회사 실적 · 인증이 필요한 조건은 비어 있습니다.
                </span>
              </div>
            )}
            <div>
              <p className="verify-prompt-h">회사 확인 뒤에 열리는 것</p>
              <ul className="verify-prompt-list">
                {UNLOCKS.map(item => <li key={item}><Check className="size-4" strokeWidth={2.5} aria-hidden />{item}</li>)}
              </ul>
            </div>
            <p className="verify-prompt-note">
              {submitted ? '낸 서류는 보통 1영업일 안에 확인합니다.' : '사업자등록증과 재직 증빙을 내면 운영자가 확인합니다. 보통 1영업일 걸립니다.'} 확인하는 동안에도 공고와 추천은 계속 볼 수 있습니다.
            </p>
            <div className="verify-prompt-actions">
              <Link to="/verify" onClick={close} className={buttonClass('fill', 'md')}>{submitted ? '확인 요청 보기' : '서류 내고 회사 확인하기'}<ArrowRight className="size-4" /></Link>
              <Button type="button" onClick={close} variant="line" size="md">나중에</Button>
            </div>
          </div>
        </Modal>
      )}
    </AnimatePresence>
  )
}
