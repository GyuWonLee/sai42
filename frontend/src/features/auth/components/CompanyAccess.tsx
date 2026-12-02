import { ArrowRight, Lock } from 'lucide-react'
import type { SyntheticEvent } from 'react'
import { showToast } from '../../../shared/ui/Toast'
import { Outlet, useLocation } from 'react-router'
import { Link } from '../../../shared/motion/NavigationMotion'
import { buttonClass } from '../../../shared/ui/Button'
import { useStore } from '../../../app/store'
import { LOCKED_NOTE, verificationOf, type Verification } from '../lib/verification'

// 받침이 있으면 '은', 없으면 '는'
const topic = (word: string) => ((word.charCodeAt(word.length - 1) - 0xac00) % 28 ? '은' : '는')

/**
 * 지금 사용자가 조회 전용(관리자 후보 · 승인 대기 · 연결 없음)인지. 막는 일 자체는 store가 하고, 화면은 이걸로 잠금 표시만 한다.
 * chatLocked: 사이42에게 묻기(AI 대화)를 못 쓰는지. 관리자 후보는 대화할 수 있다(11-05 사용자 결정)
 */
export function useAccess() {
  const { user, reviews } = useStore()
  const status = verificationOf(user, reviews ?? {})
  return { status, locked: status !== 'verified', chatLocked: status !== 'verified' && status !== 'candidate', note: status === 'verified' ? '' : LOCKED_NOTE[status] }
}

/**
 * 상태별로 닫힌 화면(11-05 명세 표). 승인 대기 · 연결 없음은 회사 데이터 화면 전부, 관리자 후보는 참여 준비(기업 준비)만.
 * 관리자 후보의 검색은 BE 확인 전이라 열어 둔다. 닫힌 화면도 메뉴에서 숨기지 않고, 들어가면 블러 위에 이유를 띄운다
 */
const BLOCKED_PATHS: Record<Exclude<Verification, 'verified'>, string[]> = {
  candidate: ['/prepare', '/documents'],
  joining: ['/home', '/search', '/prepare', '/documents', '/company'],
  detached: ['/home', '/search', '/prepare', '/documents', '/company'],
}
const PAGE_NAME: Record<string, string> = { '/home': '맞춤 공고', '/search': '검색', '/prepare': '참여 준비', '/documents': '자료함', '/company': '회사 정보' }
/**
 * 라우트 지킴이: 닫힌 화면은 흐리게(블러) 보여 주고 그 위에 안내 카드를 띄운다. 흐린 화면은 누를 수 없고 읽어 주지도 않는다.
 * 실제 서버에서는 닫힌 화면의 회사 데이터를 주지 않으므로, 연결할 때 블러 뒤에는 예시 화면을 둔다
 */
export function CompanyOnly() {
  const { status } = useAccess()
  const { user } = useStore()
  const { pathname } = useLocation()
  // Personal saved notices remain readable/releasable after leaving a company.
  // The server preparation page separately gates all company preparation actions.
  if (pathname === '/prepare') return <Outlet />
  if (status === 'verified' || !BLOCKED_PATHS[status].some((path) => pathname.startsWith(path))) return <Outlet />
  const pageKey = Object.keys(PAGE_NAME).find((path) => pathname.startsWith(path)) ?? ''
  const page = PAGE_NAME[pageKey] ?? '이 화면'
  const [title, body, cta] =
    status === 'joining' ? ['승인 대기 중입니다', `${user?.company ?? '회사'} 관리자가 가입을 승인하면 ${page}${topic(page)} 쓸 수 있습니다. 그동안은 전체 공고를 볼 수 있습니다.`, '가입 요청 보기']
    : status === 'detached' ? ['회사와 연결되어 있지 않습니다', `회사에 다시 가입을 요청해 관리자가 승인하면 ${page}${topic(page)} 쓸 수 있습니다. 그동안은 전체 공고를 볼 수 있습니다.`, '가입 다시 요청하기']
    : ['회사 확인 뒤에 쓸 수 있습니다', `${page}${topic(page)} 운영자가 회사 소속을 확인하면 쓸 수 있습니다. 그동안에도 공개 자료로 만든 맞춤 공고는 볼 수 있습니다.`, '확인 요청 보기']
  return (
    <div className="locked-route">
      <div className="locked-route-page" aria-hidden inert><Outlet /></div>
      <div className="locked-route-cover">
        <div role="status" className="locked-route-card">
          <p className="text-[18px] font-bold">{title}</p>
          <p className="mt-2 text-[15px] leading-relaxed text-muted">{body}</p>
          <div className="mt-6 flex flex-wrap gap-2">
            <Link to="/verify" className={buttonClass('fill', 'md')}>{cta} <ArrowRight className="size-4" /></Link>
            <Link to={status === 'candidate' ? '/home' : '/notices'} className={buttonClass('line', 'md')}>{status === 'candidate' ? '맞춤 공고 보기' : '전체 공고 보기'}</Link>
          </div>
        </div>
      </div>
    </div>
  )
}

/**
 * 조회 전용 안내 띠: 화면 맨 위에 한 번(11-08 다시 그림). 흰 바탕 · 가는 테두리 한 줄에 무엇이 막혔는지(굵게)와 언제 풀리는지(옅게),
 * 오른쪽 끝에 확인 요청 화면으로 가는 단추 하나. 파스텔 바탕 · 자물쇠 아이콘 · 밑줄 링크 두 개는 뺐다.
 * what: 이 화면에서 막힌 일(예: '자료 등록')
 */
export function LockedBanner({ what, className = '' }: { what: string; className?: string }) {
  const { status, locked } = useAccess()
  if (!locked) return null
  const when = status === 'candidate' ? '운영자가 회사 소속을 확인하면 바로 쓸 수 있습니다.' : status === 'joining' ? '관리자가 가입을 승인하면 쓸 수 있습니다.' : '회사에 다시 가입하면 쓸 수 있습니다.'
  return (
    <div role="status" className={`locked-banner ${className}`}>
      <span className="locked-banner-icon" aria-hidden><Lock className="size-4" strokeWidth={2.25} /></span>
      <p className="locked-banner-text"><strong>{what}{topic(what)} 아직 쓸 수 없습니다</strong><span>{when}</span></p>
      <Link to="/verify" className="locked-banner-link">{status === 'candidate' ? '확인 요청 보기' : '가입 요청 보기'}<ArrowRight className="size-4" /></Link>
    </div>
  )
}

/**
 * 관리자 후보 입력 막기(11-08): 회사 정보 · 자료함에서 입력하려는 순간(칸을 누르거나 입력 · 수정 · 추가 · 삭제 단추를 누를 때) 바로 알린다.
 * 서버도 403(AFFILIATION_VERIFICATION_REQUIRED)으로 막지만, 다 쓰고 저장할 때가 아니라 시작할 때 알려 준다.
 * 보기만 하는 칸(검색 · 자세히 보기 · 탭)은 그대로 둔다
 */
const EDIT_WORDS = /입력|수정|추가|삭제|지우기|저장|등록|올리기|빼기|바꾸기|고르기|확인 완료|다시 처리|다시 읽기/
const CANDIDATE_TOAST = '운영자가 회사 소속을 확인한 뒤에 입력할 수 있습니다.'
export function useCandidateGuard() {
  const { status } = useAccess()
  if (status !== 'candidate') return {}
  const stop = (event: SyntheticEvent) => {
    const target = event.target as HTMLElement
    const field = target.closest('input, textarea, select, [contenteditable="true"]') as HTMLInputElement | null
    const button = target.closest('button, label') as HTMLElement | null
    const reading = field && (field.type === 'search' || field.closest('[data-read-only-input]'))
    const tab = button?.closest('[role=tablist], [role=tab], .flow-tabs')
    const editing = (field && !reading) || (button && !tab && EDIT_WORDS.test((button.getAttribute('aria-label') ?? '') + button.textContent))
    if (!editing) return
    event.preventDefault()
    event.stopPropagation()
    if (field) field.blur()
    showToast(CANDIDATE_TOAST)
  }
  return { onClickCapture: stop, onFocusCapture: stop }
}
