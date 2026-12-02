import { ArrowRight } from 'lucide-react'
import { lazy, Suspense, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { useSearchParams } from 'react-router'
import AgencyIdentity from '../../../shared/brand/AgencyIdentity'
import { Link } from '../../../shared/motion/NavigationMotion'
import { landingBtn as btn } from '../../../shared/ui/controlStyles'
import { Logo } from '../../../shared/brand/Logo'
import { NOTICES, RECORD_FIELDS, type Notice } from '../../notices/data/notices'
import { daysLeft, dday, isUrgent, won } from '../../notices/lib/noticeFormat'
import { customNotices, GROUP_LABEL, GROUP_NOTE, reasonFor, recommendationGroup, recommendationRecords, type RecommendationGroup } from '../../notices/lib/recommendations'

const LandingService = lazy(() => import('./LandingPage'))

/*
 * 첫 페이지: 첫 화면 한 장에 헤드라인 하나, 바로 넣는 입력칸, 실제 결과를 모은다.
 * 아래 섹션은 그 결과를 증명하는 순서로 놓는다.
 * 1 첫 화면(문장 + 입력 + 결과) → 2 왜 필요한가 → 3 어떻게 가능한가 → 4 마무리
 */

/** 사업자등록번호를 000-00-00000 모양으로 */
export function formatBizNo(v: string) {
  const d = v.replace(/\D/g, '').slice(0, 10)
  return [d.slice(0, 3), d.slice(3, 5), d.slice(5)].filter(Boolean).join('-')
}

// 예시 기업의 맞춤 공고: 홈과 같은 기준(마감 전 공고 중 실적 분야와 겹치거나 자격 확인이 필요한 공고)
const byDeadline = (a: Notice, b: Notice) => daysLeft(a.deadline) - daysLeft(b.deadline)
const POOL = customNotices(NOTICES.filter((n) => n.noticeStatus === 'OPEN' || n.noticeStatus === 'UNKNOWN'), null, RECORD_FIELDS).sort(byDeadline)
const firstOf = (group: RecommendationGroup) => POOL.find((n) => recommendationGroup(n) === group)
// 첫 화면은 우선 검토 공고 한 장만(10-31): 그룹을 고르는 칸까지 두면 무엇을 봐야 하는지 흐려진다. 여러 그룹은 아래 '이렇게 검토합니다' 장면에서
const FEATURED = firstOf('PRIORITY_REVIEW') ?? POOL[0]
// 큰 카드 아래 흐리게 비치는 다음 공고
const NEXT = POOL.find((n) => n !== FEATURED)

/** 마감 날짜: '10.31(금)' */
const deadlineDate = (iso: string) => {
  const d = new Date(`${iso}T00:00:00+09:00`)
  return `${d.getMonth() + 1}.${String(d.getDate()).padStart(2, '0')}(${'일월화수목금토'[d.getDay()]})`
}

export default function Landing() {
  const [params] = useSearchParams()
  if (params.get('design') === 'service') return <Suspense fallback={<div role="status" className="p-8 text-sm text-muted">화면 준비 중</div>}><LandingService /></Suspense>
  return (
    <div className="route-content landing-flow bg-white">
      <Hero />
      <Problem />
      <Story />
      <Closing />
    </div>
  )
}

/* 1. 첫 화면: 헤드라인 하나 + 바로 넣는 입력칸 + 실제 결과(처음엔 예시 기업, 넣으면 그 회사) */
function Hero() {
  return (
    // 첫 화면은 화면 높이를 가득 채운다(10-31): 문장 · 버튼 · 예시 카드만 보이고, 다음 영역은 스크롤해야 나온다
    <section className="flex min-h-svh flex-col border-b border-line bg-canvas text-ink">
      <header className="mx-auto flex h-18 w-full max-w-6xl shrink-0 items-center px-5">
        <Logo />
        <nav className="ml-auto flex items-center gap-6 text-[15px] font-semibold">
          <Link to="/login" className="text-muted hover:text-ink">
            로그인
          </Link>
          <Link to="/signup" className="rounded-xl border border-line bg-white px-4 py-2 hover:border-indigo">
            회원가입
          </Link>
        </nav>
      </header>

      <div className="mx-auto grid w-full max-w-6xl flex-1 content-center items-center gap-14 px-5 pb-16 pt-8 lg:grid-cols-[minmax(0,1fr)_minmax(0,500px)] lg:gap-14 lg:pb-16 lg:pt-8">
        <div className="animate-rise">
          {/* 슬로건 · 설명 문장(11-01 확정) */}
          <h1 className="text-[36px] font-bold leading-[1.25] tracking-[-0.04em] sm:text-[46px]">
            첨부파일 깊은 곳의
            <br />
            <span className="marker on">조건 한 줄까지</span>
            <br />
            우리 회사와 맞춰 봅니다
          </h1>
          <p className="mt-6 max-w-[30rem] text-[17px] leading-relaxed text-muted">사이42는 첨부파일 깊은 곳의 조건 한 줄까지 우리 회사와 맞춰, 지원할 수 있는 공고인지 먼저 알려 줍니다.</p>

          {/* 입력칸 없이: 오른쪽은 예시 기업의 결과. 우리 회사 결과는 가입하면 바로 본다 */}
          <div className="mt-10 flex flex-wrap items-center gap-3">
            <Link to="/signup" className={btn.dark}>
              가입하고 맞춤 공고 보기 <ArrowRight className="size-4" />
            </Link>
            <Link to="/login" className={btn.line}>
              로그인
            </Link>
          </div>
          {/* 단계는 글자로만(번호 동그라미 없이) */}
          <p className="mt-6 text-sm font-medium text-muted">회사 정보 확인 · 맞춤 공고 검토 · 서류 준비</p>
        </div>

        <Result />
      </div>
    </section>
  )
}

/** 오른쪽 결과: 홈 '먼저 볼 공고' 큰 카드 한 장(좁은 칸이라 흰 칸 · 색 칸을 위아래로). 아래에 나머지 건수로 가입을 권한다 */
function Result() {
  return (
    <div className="animate-rise">
      {/* 카드 위 설명 줄(예시 기업 · 공고 건수)은 두지 않는다(10-31): 카드가 바로 보이게 */}
      <HeroCard notice={FEATURED} />
      {/* 나머지 맞춤 공고는 다음 카드(위 카드와 같은 모양) 윗부분만 흐리게 잘라 보여 '더 있다'만 알리고, 그 위 단추로 가입으로 이어 준다 */}
      {NEXT && (
        <div className="relative mt-3 h-[96px] overflow-hidden">
          <div inert className="h-full select-none opacity-60 blur-[4px] [mask-image:linear-gradient(to_bottom,black_25%,transparent_95%)]">
            <HeroCard notice={NEXT} />
          </div>
          <div className="absolute inset-0 grid place-items-center">
            <Link to="/signup" className={btn.dark}>
              가입하고 나머지 {POOL.length - 1}건 보기 <ArrowRight className="size-4" />
            </Link>
          </div>
        </div>
      )}
    </div>
  )
}

/*
 * 홈 '먼저 볼 공고' 카드와 같은 모양(Home.tsx TodayCard · WhyTab). 홈 부품은 로그인 · 분석 상태에 묶여 있어 같은 클래스로 정적으로 그린다.
 * 위에 붙은 탭은 D-day와 마감 일정, 카드는 흰 칸(기관 · 공고명 · 사업예산) + 그룹 색 칸(그룹 · 추천 이유 · 근거 실적). 어디를 눌러도 가입으로
 */
function HeroCard({ notice: n }: { notice: Notice }) {
  const group = recommendationGroup(n)
  const records = recommendationRecords(n, true)
  const kind = n.stage === '사전규격' ? '의견 마감' : '입찰 마감'
  return (
    <div className="landing-hero-card">
      <div className="today-why-tab">
        <b className={isUrgent(n.deadline) ? 'is-hot' : undefined}>{n.deadline ? dday(n.deadline) : '미정'}</b>
        <span className="today-why-lines">
          <span>{n.deadline ? `${deadlineDate(n.deadline)} ${kind}` : '마감일 미확정 · 원문 확인 필요'}</span>
        </span>
      </div>
      <article className="today-card" data-status={n.status} data-group={group}>
        <div className="today-main">
          <div className="today-agency">
            <AgencyIdentity name={n.agency} size="detail" />
            <span className="today-phase">{n.stage}{n.corrections?.length ? ` · 정정 ${Number(n.order)}차` : ''}</span>
          </div>
          <h3 className="today-title"><Link to="/signup" draggable={false} className="today-link">{n.title}</Link></h3>
          <p className="today-summary">{n.summary}</p>
        </div>
        <div className="today-facts today-facts-cell">
          <div><p className="today-fact-label">사업예산</p><p className="today-fact-value">{won(n.budget)}</p></div>
          <div><p className="today-fact-label">{kind}</p><p className={isUrgent(n.deadline) ? 'today-fact-value is-urgent' : 'today-fact-value'}>{n.deadline ? dday(n.deadline) : '미확정'}</p></div>
        </div>
        <div className="today-why-body">
          <div className="today-band">
            <span>{GROUP_LABEL[group]}<small className="today-group-note">{GROUP_NOTE[group]}</small></span>
          </div>
          <p className="today-reason">{reasonFor(n, null, [])}</p>
        </div>
        <div className="today-rows today-criteria">
          <div className="today-evidence">
            <p className="today-evidence-label">근거 실적 {records.length ? `${records.length}건` : '없음'}</p>
            {records[0] && <p className="today-evidence-name">{records[0].year} {records[0].agency} {records[0].title}</p>}
          </div>
          <Link to="/signup" draggable={false} className="today-start">자세히 보기<ArrowRight className="size-4" /></Link>
        </div>
      </article>
    </div>
  )
}

/** 홈 '맞춤 공고 전체' 카드와 같은 모양(Home.tsx Row): 위 흰 칸은 공고, 아래 그룹 색 칸은 왜 맞는지. to가 없으면 누를 수 없는 그림 */
function LandingRow({ notice: n, to }: { notice: Notice; to?: string }) {
  const group = recommendationGroup(n)
  return (
    <article className="home-row" data-status={n.status} data-group={group} data-unseen>
      <div className="home-row-top">
        <div className="home-row-agency"><AgencyIdentity name={n.agency} size="compact" /></div>
      </div>
      <h3 className="home-row-title">
        {to ? <Link to={to} draggable={false} className="home-row-link">{n.title}</Link> : <span className="home-row-link">{n.title}</span>}
      </h3>
      <div className="home-row-facts">
        <b className="home-row-budget">{won(n.budget)}</b>
        <p className={isUrgent(n.deadline) ? 'home-row-due is-urgent' : 'home-row-due'}>
          {n.stage === '사전규격' ? '의견 마감' : '입찰 마감'} <b>{n.deadline ? dday(n.deadline) : '미확정'}</b>
        </p>
      </div>
      <div className="home-row-why">
        <p className="home-row-group">{GROUP_LABEL[group]}<small className="home-row-group-note">{GROUP_NOTE[group]}</small></p>
        <p className="home-row-reason">{reasonFor(n, null, [])}</p>
      </div>
    </article>
  )
}

/* 4. 마무리: 슬로건 */
function Closing() {
  return (
    <section className="bg-night text-white">
      <div className="mx-auto flex max-w-6xl flex-col items-start gap-8 px-5 py-24 lg:flex-row lg:items-end lg:justify-between">
        <h2 className="text-[32px] font-bold leading-tight tracking-[-0.035em] sm:text-[40px]">
          첨부파일 깊은 곳의 <span className="text-mint">조건 한 줄</span>까지
          <br />
          우리 회사와 맞춰 봅니다
        </h2>
        <Link to="/signup" className={btn.white}>
          회원가입 <ArrowRight className="size-4" />
        </Link>
      </div>
    </section>
  )
}

/* 2. 왜 필요한가: 지금은 문서를 다 열어야 하고, 사이42는 한 줄로 판정한다 */

const DOCS = [
  ['입찰공고문', '6쪽', '참여 자격, 마감일'],
  ['제안요청서', '48쪽', '핵심 과업, 실적 요건'],
  ['과업지시서', '22쪽', '수행 범위, 산출물'],
  ['기술평가표', '3쪽', '평가 항목'],
  ['제출 서식', '11종', '준비할 증빙 서류'],
]

function Problem({
  title = (
    <>
      공고 한 건을 판단하려면,
      <br />
      지금은 이만큼 열어 봐야 합니다
    </>
  ),
}: {
  title?: ReactNode
}) {
  return (
    <section className="bg-white">
      <div className="mx-auto max-w-6xl px-5 py-24 lg:py-32">
        <p className="text-[15px] font-semibold text-indigo">왜 사이42인가</p>
        <h2 className="mt-3 max-w-[44rem] text-[32px] font-bold leading-tight tracking-[-0.035em] sm:text-[40px]">{title}</h2>

        <div className="mt-14 grid items-stretch gap-4 lg:grid-cols-[minmax(0,1fr)_48px_minmax(0,1fr)]">
          <div>
            <p className="pb-3 text-[13px] text-faint">지금 · 공고마다 반복하는 일</p>
            <ul className="divide-y divide-line border-y border-line">
              {DOCS.map(([name, size, what]) => (
                <li key={name} className="flex items-baseline gap-3 py-3.5 text-[15px]">
                  <span className="font-semibold">{name}</span>
                  <span className="text-[13px] tabular-nums text-faint">{size}</span>
                  <span className="ml-auto text-right text-[13px] text-faint">{what}</span>
                </li>
              ))}
              <li className="py-4 text-[15px] leading-relaxed text-muted">그다음 회사 쪽에서 업체 등록 정보, 계약 이력, 인증서를 따로 찾아 조건과 하나씩 대조합니다.</li>
            </ul>
          </div>

          <div className="hidden items-center justify-center lg:flex">
            <ArrowRight className="size-6 text-faint" />
          </div>

          <div className="flex flex-col">
            <p className="pb-3 text-[13px] font-semibold text-indigo">사이42 · 공고가 올라오면 바로</p>
            <div className="flex flex-1 flex-col justify-center gap-5">
              <LandingRow notice={NOTICES[0]} to="/signup" />
              <p className="text-[15px] leading-relaxed text-muted">검토 결과에는 원문의 어느 조항으로 판단했는지, 회사의 어떤 기록과 맞췄는지가 함께 붙어 있습니다.</p>
            </div>
          </div>
        </div>
      </div>
    </section>
  )
}

/* 3. 어떻게 가능한가: 화면을 붙잡아 두고, 스크롤 양(0→1)으로 장면이 이어진다 */

const STEPS = [
  { title: '공고 묶음을 모읍니다', body: '사전규격부터 제안요청서, 평가표, 제출 서식까지 흩어진 문서를 한 공고로 묶습니다.' },
  { title: '참여 자격을 하나씩 확인합니다', body: '문서 곳곳에 있는 조건을 회사 정보와 맞춰 봅니다. 확인할 수 없는 조건은 미충족으로 단정하지 않습니다.' },
  { title: '비슷한 실적을 찾아 잇습니다', body: '공고의 핵심 과업과 회사의 계약 이력, 특허를 연결하고 근거의 강도도 표시합니다.' },
  { title: '우리 회사와 연결되는 공고를 찾습니다', body: '회사 사업과 관심 분야로 공고를 추천하고, 참여 자격과 필요한 근거를 함께 확인합니다.' },
]
// 단계마다 스크롤 구간을 나눠 갖는다
const ENDS = [0.25, 0.5, 0.72, 1]
const clamp01 = (v: number) => Math.min(1, Math.max(0, v))
/** p가 a에서 b로 가는 동안 0→1 */
const seg = (p: number, a: number, b: number) => clamp01((p - a) / (b - a))

/** 섹션이 화면을 지나가는 정도(0→1). 섹션이 붙잡혀 있는 동안 스크롤한 만큼 오른다 */
function useSectionProgress(ref: { current: HTMLElement | null }) {
  const [p, setP] = useState(0)
  useEffect(() => {
    // 마우스 휠은 한 번에 100px씩 뚝뚝 움직인다. 그 값을 바로 쓰면 장면이 끊겨 보여서,
    // 화면에 쓰는 값(current)이 실제 스크롤 값(target)을 매 프레임 12%씩 따라가게 한다
    let target = 0
    let current = 0
    let frame = 0
    const read = () => {
      const el = ref.current
      if (!el) return
      const r = el.getBoundingClientRect()
      const total = r.height - window.innerHeight
      target = total > 0 ? clamp01(-r.top / total) : 0
    }
    const tick = () => {
      current += (target - current) * 0.12
      if (Math.abs(target - current) < 0.0005) current = target
      setP(current)
      frame = current === target ? 0 : requestAnimationFrame(tick)
    }
    const onScroll = () => {
      read()
      if (!frame) frame = requestAnimationFrame(tick)
    }
    read()
    current = target
    setP(current)
    window.addEventListener('scroll', onScroll, { passive: true })
    window.addEventListener('resize', onScroll)
    return () => {
      cancelAnimationFrame(frame)
      window.removeEventListener('scroll', onScroll)
      window.removeEventListener('resize', onScroll)
    }
  }, [ref])
  return p
}

function Story() {
  const ref = useRef<HTMLElement>(null)
  const [reduced] = useState(() => {
    try {
      return window.matchMedia('(prefers-reduced-motion: reduce)').matches
    } catch {
      return false
    }
  })
  const live = useSectionProgress(ref)
  // 움직임 줄이기를 켠 사용자에게는 붙잡지 않고 마지막 장면만 보여 준다
  const p = reduced ? 1 : live
  const found = ENDS.findIndex((e) => p < e)
  const active = found === -1 ? STEPS.length - 1 : found

  return (
    <section ref={ref} aria-label="사이42가 공고를 검토하는 방법" className={`relative border-t border-line bg-white ${reduced ? 'py-24' : 'h-[640vh]'}`}>
      <div className={`mx-auto grid max-w-6xl content-center gap-6 px-5 lg:grid-cols-[minmax(0,0.85fr)_minmax(0,1.15fr)] lg:items-center lg:gap-14 ${reduced ? '' : 'sticky top-0 h-svh'}`}>
        <div className="order-2 lg:order-1">
          <p className="text-[13px] font-semibold text-indigo">이렇게 검토합니다</p>
          <div className="mt-5 flex max-w-[260px] gap-1.5" aria-hidden>
            {STEPS.map((_, i) => (
              <span key={i} className="h-1 flex-1 overflow-hidden bg-line">
                <i className="block h-full origin-left bg-indigo" style={{ transform: `scaleX(${seg(p, i ? ENDS[i - 1] : 0, ENDS[i])})` }} />
              </span>
            ))}
          </div>
          <ol className="mt-8 space-y-6">
            {STEPS.map((s, i) => {
              const on = reduced || i === active
              return (
                <li key={s.title} aria-current={on ? 'step' : undefined} className={`transition-opacity duration-300 ${on ? 'opacity-100' : 'opacity-25 max-lg:hidden'}`}>
                  <p className="text-[13px] font-bold tabular-nums text-indigo">0{i + 1}</p>
                  <h3 className="mt-1 text-[24px] font-bold leading-snug tracking-[-0.03em] sm:text-[30px]">{s.title}</h3>
                  {/* 지금 단계만 설명을 펼친다. 다 펼치면 낮은 화면에서 글이 고정 영역보다 길어진다 */}
                  <p className={`overflow-hidden text-[15px] leading-relaxed text-muted transition-all duration-300 ${on ? 'mt-2 max-h-40' : 'mt-0 max-h-0'}`}>{s.body}</p>
                </li>
              )
            })}
          </ol>
        </div>
        <Stage p={p} />
      </div>
    </section>
  )
}

/* 무대 뒤 '수많은 공고': 예시 공고와 채움용 제목을 섞고, 추천될 세 건을 앞쪽에 둔다.
   추천될 세 건은 그룹마다 한 건(우선 검토 · 과업 검토 필요 · 자격 확인 필요): 맞는 것과 남은 확인을 함께 알려 준다는 것을 색으로 보여 준다 */
const PICKS = (['PRIORITY_REVIEW', 'FIT_REVIEW', 'CHECK_BEFORE_REVIEW'] as const).map((g) => firstOf(g)).filter((n): n is Notice => !!n)
const FILLER = [
  '탄소중립 공정 전환 실증',
  '지역 특화산업 기술개발',
  '디지털 헬스케어 실증',
  '물류 자동화 솔루션 구축',
  '스마트시티 데이터 서비스',
  '공공 클라우드 전환 컨설팅',
  '해양 데이터 활용 플랫폼',
  '의료기기 임상 실증 지원',
  '사이버보안 관제 고도화',
  '농식품 스마트팜 실증',
  '전자문서 유통 시스템 고도화',
  '스마트공장 데이터 연계 구축',
  '지능형 교통신호 제어 실증',
  '공공 안전 영상 플랫폼 구축',
]
const SEA = (() => {
  const rows: { title: string; d: string; pick: number | null }[] = [
    ...NOTICES.filter((n) => !PICKS.includes(n)).map((n) => ({ title: n.title, d: dday(n.deadline), pick: null })),
    ...FILLER.map((title, i) => ({ title, d: `D-${6 + ((i * 7) % 30)}`, pick: null })),
  ]
  PICKS.forEach((n, i) => rows.splice([3, 8, 13][i], 0, { title: n.title, d: dday(n.deadline), pick: i }))
  return rows
})()
const liftStart = (i: number) => 0.76 + i * 0.06
const LIFT_LENGTH = 0.1
const FIELD_DRIFT = -40
const easeInOut = (t: number) => (t < 0.5 ? 4 * t * t * t : 1 - (-2 * t + 2) ** 3 / 2)
const lerp = (a: number, b: number, t: number) => a + (b - a) * t

type Box = { x: number; y: number; w: number; h: number }
type Geometry = { row: Box; slot: Box }

function Stage({ p }: { p: number }) {
  const glow = seg(p, 0.72, 0.76)
  const cardOut = seg(p, 0.69, 0.74)
  // 공고 목록은 4단계 직전까지 천천히 올라가다 멈춘다. 멈춘 뒤에 줄이 떠오르므로 출발 위치가 흔들리지 않는다
  const fieldShift = FIELD_DRIFT * seg(p, 0, 0.7)
  const fieldOpacity = p < 0.86 ? 0.55 + 0.4 * glow : 0.95 - 0.6 * seg(p, 0.86, 0.96)

  // 빛난 줄이 어디 있고, 다 자란 카드가 어디에 놓이는지 재 둔다. 카드는 정확히 그 줄 위에서 출발한다
  const stage = useRef<HTMLDivElement>(null)
  const list = useRef<HTMLUListElement>(null)
  const rowRefs = useRef<(HTMLLIElement | null)[]>([])
  const slotRefs = useRef<(HTMLDivElement | null)[]>([])
  const [geo, setGeo] = useState<Geometry[]>([])
  useLayoutEffect(() => {
    const measure = () => {
      const ul = list.current
      if (!ul) return
      setGeo(
        PICKS.map((_, i) => {
          const r = rowRefs.current[i]
          const s = slotRefs.current[i]
          if (!r || !s) return { row: { x: 0, y: 0, w: 0, h: 0 }, slot: { x: 0, y: 0, w: 0, h: 0 } }
          // offset 값은 transform을 무시하므로, 목록이 다 올라간 뒤의 위치(FIELD_DRIFT)를 더해 준다
          return {
            row: { x: ul.offsetLeft + r.offsetLeft, y: ul.offsetTop + r.offsetTop + FIELD_DRIFT, w: r.offsetWidth, h: r.offsetHeight },
            slot: { x: s.offsetLeft, y: s.offsetTop, w: s.offsetWidth, h: s.offsetHeight },
          }
        }),
      )
    }
    measure()
    const ro = new ResizeObserver(measure)
    if (stage.current) ro.observe(stage.current)
    document.fonts?.ready.then(measure)
    return () => ro.disconnect()
  }, [])

  return (
    <div ref={stage} className="landing-stage relative order-1 h-[50svh] lg:order-2 lg:h-[min(640px,calc(100svh-112px))]" aria-hidden>
      <div className="absolute inset-0 overflow-hidden bg-night">
        <ul ref={list} className="relative grid grid-cols-2 gap-2 p-5" style={{ transform: `translateY(${fieldShift}px)`, opacity: fieldOpacity }}>
          {SEA.map((r, i) => {
            const pick = r.pick !== null
            const lifted = pick && p >= liftStart(r.pick!)
            const lit = pick && !lifted && glow > 0
            return (
              <li
                key={i}
                ref={
                  pick
                    ? (el) => {
                        rowRefs.current[r.pick!] = el
                      }
                    : undefined
                }
                className="flex h-10 items-center gap-2 px-3 text-[13px] font-semibold"
                style={{ background: lit ? `color-mix(in srgb, var(--color-mint) ${(0.15 + 0.85 * glow) * 100}%, transparent)` : 'rgba(255,255,255,0.06)', color: lit && glow > 0.5 ? 'var(--color-ink)' : 'rgba(255,255,255,0.55)' }}
              >
                <span className="min-w-0 truncate" style={{ opacity: lifted ? 0 : 1 }}>
                  {r.title}
                </span>
                <small className="ml-auto shrink-0 text-[11px]" style={{ opacity: lifted ? 0 : 0.75 }}>
                  {r.d}
                </small>
              </li>
            )
          })}
        </ul>
      </div>

      {/* 공고 한 건: 1~3단계 동안 앞에 떠서, 단계마다 내용이 쌓인다 */}
      <div className="pointer-events-none absolute inset-0 grid place-items-center p-5" style={{ opacity: 1 - cardOut, transform: `scale(${1 - 0.06 * cardOut})` }}>
        <DocCard p={p} />
      </div>

      {/* 4단계: 다 자란 카드가 놓일 자리(보이지 않음). 크기와 위치를 재는 데만 쓴다 */}
      <div className="pointer-events-none invisible absolute inset-0 flex flex-col items-center justify-center gap-3 p-5">
        {PICKS.map((n, i) => (
          <div
            key={n.id}
            ref={(el) => {
              slotRefs.current[i] = el
            }}
            className="w-[min(360px,100%)]"
          >
            <PickCard notice={n} />
          </div>
        ))}
      </div>

      {/* 4단계: 빛난 줄이 그 자리에서 떠올라 커지며 추천 카드가 된다 */}
      {geo.length > 0 &&
        PICKS.map((n, i) => {
          const g = geo[i]
          const t = seg(p, liftStart(i), liftStart(i) + LIFT_LENGTH)
          if (p < liftStart(i) || !g) return null
          const e = easeInOut(t)
          return (
            <div
              key={n.id}
              className="pointer-events-none absolute overflow-hidden rounded-[10px] bg-white"
              style={{
                left: lerp(g.row.x, g.slot.x, e),
                top: lerp(g.row.y, g.slot.y, e),
                width: lerp(g.row.w, g.slot.w, e),
                height: lerp(g.row.h, g.slot.h, e),
                transform: `scale(${1 + 0.05 * Math.sin(Math.PI * t)})`,
                boxShadow: `0 ${18 * e}px ${44 * e}px -16px rgba(0,0,0,${0.5 * e})`,
                zIndex: PICKS.length - i,
              }}
            >
              {/* 카드 얼굴: 다 자란 크기로 미리 그려 두고, 커지는 동안 서서히 드러낸다 */}
              <div style={{ width: g.slot.w, opacity: clamp01((t - 0.4) / 0.4) }}>
                <PickCard notice={n} />
              </div>
              {/* 줄 얼굴: 목록에서 빛나던 모습 그대로 출발해, 커지기 시작하면 사라진다 */}
              <div className="absolute inset-0 flex items-center gap-2 bg-mint px-3 text-[13px] font-semibold text-ink" style={{ opacity: 1 - clamp01(t / 0.35) }}>
                <span className="min-w-0 truncate">{n.title}</span>
                <small className="ml-auto shrink-0 text-[11px] opacity-75">{dday(n.deadline)}</small>
              </div>
            </div>
          )
        })}
    </div>
  )
}

/** 4단계에서 떠오른 추천 카드: 홈 맞춤 공고 카드 그대로(누르지 않는 그림) */
function PickCard({ notice }: { notice: Notice }) {
  return <LandingRow notice={notice} />
}

const DOCS_IN_CARD = ['사전규격서', '입찰공고문', '제안요청서', '과업지시서', '기술평가표', '제출 서식']
const CLAUSES = ['소프트웨어사업자 신고 (업종코드 1468)', '중소기업', '입찰참가자격 제한 없음', '최근 5년 AI 상담 시스템 구축 실적']
const LINKS = [
  ['민원 유형 자동 분류', '2025 국민건강보험공단 상담 시스템', '공공 기록'],
  ['근거를 붙인 답변 생성', '특허 · 기계독해 답변 생성', '공공 기록'],
  ['기존 민원 시스템 연계', '홈페이지 · 연계 경험', '근거 약함'],
]

/** 공고 한 건 카드: 지금 단계의 칸만 펼치고, 지난 칸은 한 줄 요약으로 접는다 */
function DocCard({ p }: { p: number }) {
  const open = [p < 0.27, p >= 0.25 && p < 0.52, p >= 0.5]
  const done = [p >= 0.27, p >= 0.52, false]
  const rows = [
    { label: '공고 묶음', summary: '문서 6개 · 정정 1건 반영' },
    { label: '참여 자격', summary: '필수자격 5개 모두 충족' },
    { label: '실적 연결', summary: '' },
  ]
  const body = [
    <div key="docs">
      <ul className="grid grid-cols-3 gap-x-3 gap-y-2 text-[13px]">
        {DOCS_IN_CARD.map((d, i) => {
          const t = seg(p, 0.02 + i * 0.03, 0.05 + i * 0.03)
          return (
            <li key={d} style={{ opacity: t, transform: `translateY(${(1 - t) * 8}px)` }}>
              {d}
            </li>
          )
        })}
      </ul>
      <p className="mt-3 text-[13px] text-muted" style={{ opacity: seg(p, 0.2, 0.23) }}>
        정정 공고 · 사업예산 3.0억 → <span className="font-semibold text-ink">3.2억 원</span>
      </p>
    </div>,
    <ul key="quals" className="space-y-2 text-[13px]">
      {CLAUSES.map((c, i) => {
        const t = seg(p, 0.27 + i * 0.05, 0.31 + i * 0.05)
        return (
          <li key={c} className="flex items-baseline gap-3">
            <span className="marker" style={{ backgroundSize: `${t * 100}% 45%`, transition: 'none' }}>
              {c}
            </span>
            <span className="ml-auto shrink-0 font-semibold text-indigo" style={{ opacity: t }}>
              충족
            </span>
          </li>
        )
      })}
    </ul>,
    <ul key="links" className="space-y-2 text-[13px]">
      {LINKS.map(([task, ev, s], i) => {
        const t = seg(p, 0.53 + i * 0.05, 0.57 + i * 0.05)
        return (
          <li key={task} className="grid grid-cols-[minmax(0,1fr)_14px_minmax(0,1.1fr)] items-baseline gap-2" style={{ opacity: t, transform: `translateX(${(1 - t) * -10}px)` }}>
            <span className="truncate font-semibold">{task}</span>
            <ArrowRight className="size-3.5 translate-y-0.5 text-faint" />
            <span className="truncate">
              {ev} <span className={s === '근거 약함' ? 'text-amber' : 'text-faint'}>· {s}</span>
            </span>
          </li>
        )
      })}
    </ul>,
  ]

  return (
    <div className="w-[min(400px,100%)] bg-white shadow-[0_24px_60px_-24px_rgba(0,0,0,0.5)]">
      <div className="border-b border-line px-5 py-3.5">
        <p className="text-[15px] font-bold">성남시 AI 민원 상담 챗봇 구축 사업</p>
        <p className="mt-0.5 text-[13px] text-faint">본공고 · 성남시 · 3.2억 원</p>
      </div>
      {rows.map((r, i) => (
        <div key={r.label} className="border-b border-line px-5 py-3 last:border-b-0">
          <p className="flex items-center gap-2 text-[13px]">
            <span className={`font-bold tabular-nums ${open[i] || done[i] ? 'text-indigo' : 'text-faint/60'}`}>0{i + 1}</span>
            <span className={`font-semibold ${open[i] || done[i] ? 'text-ink' : 'text-faint/60'}`}>{r.label}</span>
            {done[i] && (
              <span className="ml-auto text-muted">{r.summary}</span>
            )}
          </p>
          <div className={`grid transition-[grid-template-rows] duration-300 ${open[i] ? 'grid-rows-[1fr]' : 'grid-rows-[0fr]'}`}>
            <div className="overflow-hidden">
              <div className="pt-3">{body[i]}</div>
            </div>
          </div>
        </div>
      ))}
    </div>
  )
}
