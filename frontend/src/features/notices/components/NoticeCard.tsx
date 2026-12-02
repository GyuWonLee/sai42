import AgencyIdentity from '../../../shared/brand/AgencyIdentity'
import { type ReactNode } from 'react'
import { Link } from '../../../shared/motion/NavigationMotion'
import { type Notice } from '../data/notices'
import { dateKo, dday, isUrgent, won } from '../lib/noticeFormat'
import { useStore } from '../../../app/store'
import { UnseenMark, StatusBadge, NewMark } from './NoticeStatus'

/*
 * 화면 정돈 기준 (모든 화면 공통)
 * 1. 상자는 누르거나 입력하는 것에만. 섹션은 여백과 가는 선으로 나눈다
 * 2. 섹션 설명 문장은 꼭 필요할 때만
 * 3. 동작은 블루, 충족은 청록, 확인은 앰버. 상태는 글자로도 함께 표시한다
 * 4. 글자 크기: 32 화면 제목 / 20 섹션 / 17 카드 제목 / 15 본문 / 13 보조
 * 5. 한 화면의 주인공은 하나
 */

/**
 * 공고 카드 몸통: 왼쪽은 분야와 기관 / 제목 / 무슨 사업인지 한 줄 / 판정과 '왜 보여 주는지' 줄글,
 * 오른쪽은 큰 D-day 칸(마감 종류 · D-day · 날짜 · 예산). 좁은 화면에서는 D-day 칸이 카드 아래 한 줄로 내려간다.
 * 홈 추천 카드, 첫 페이지 결과, 공고 목록, 공고 찾기 보고에서 같이 쓴다. titleTo가 있으면 제목이 카드 전체를 덮는 링크가 된다
 */
export function CardBody({ notice: n, titleTo, judged = true, save }: { notice: Notice; titleTo?: string; judged?: boolean; save?: ReactNode }) {
  const field = n.tags[0]
  const { seen } = useStore()
  const urgent = isUrgent(n.deadline)
  const kind = n.stage === '사전규격' ? '의견 마감' : '입찰 마감'
  return (
    <div className="flex flex-1 flex-col gap-3 sm:flex-row sm:gap-5">
      <div className="min-w-0 flex-1">
        <p className="flex items-center gap-2 text-[13px] text-faint">
          <span className="min-w-0 truncate">
            <AgencyIdentity name={n.agency} size="compact" /> <span className="ml-2">{field ?? '기타'}</span>
          </span>
          {!seen.includes(n.id) && <UnseenMark />}
          {save && <span className="relative z-10 -my-2 ml-auto shrink-0">{save}</span>}
        </p>
        <h3 className="mt-0.5 line-clamp-2 text-[17px] font-bold leading-snug tracking-[-0.01em] group-hover:text-indigo">
          {titleTo ? (
            <Link to={titleTo} className="outline-none after:absolute after:inset-0">
              {n.title}
            </Link>
          ) : (
            n.title
          )}
        </h3>
        <p className="mt-1.5 line-clamp-1 text-[13px] text-muted">{n.summary}</p>
        {judged && (
          // 상태와 이유를 다른 줄에 두어 긴 설명이 배지를 압축하지 않게 한다.
          <p className="mt-2.5 flex flex-col items-start gap-1.5 text-[14px] leading-relaxed">
            <StatusBadge status={n.status} className="mt-px" />
            <span className="line-clamp-3 min-w-0">{n.why}</span>
          </p>
        )}
      </div>

      {/* 큰 D-day 칸: 마감 종류와 남은 일수를 함께 표시한다. */}
      <div className="flex items-baseline justify-between gap-3 border-t border-line pt-3 tabular-nums sm:w-[112px] sm:shrink-0 sm:flex-col sm:items-center sm:justify-center sm:gap-0 sm:border-l sm:border-t-0 sm:pl-5 sm:pt-0">
        {/* 마감 미확정(API UNKNOWN): D-day를 지어내지 않고 '미확정'과 원문 확인 안내만 */}
        <span className={`text-[13px] sm:hidden ${!n.deadline ? 'font-semibold text-amber' : urgent ? 'font-semibold text-hot' : 'text-muted'}`}>
          {n.deadline ? `${kind} ${dday(n.deadline)} · ${dateKo(n.deadline)}` : `${kind} 미확정 · 원문 확인 필요`}
        </span>
        <span className="hidden text-[12px] text-faint sm:block">{kind}</span>
        <span className={`hidden text-[30px] font-extrabold leading-tight tracking-[-0.03em] sm:block ${!n.deadline ? 'text-amber' : urgent ? 'text-hot' : 'text-ink'}`}>{n.deadline ? dday(n.deadline) : '미확정'}</span>
        <span className="hidden text-[12px] text-muted sm:block">{n.deadline ? dateKo(n.deadline) : '원문 확인 필요'}</span>
        <span className="text-[13px] text-muted sm:mt-2 sm:font-semibold sm:text-ink">{won(n.budget)}</span>
      </div>
    </div>
  )
}

/**
 * 요약 카드(홈 추천 카드의 닫힌 모양과 같다): 판정 칸 · NEW · D-day / 공고 이름 / 무슨 사업인지 한 줄 / 왜 맞는지 두 줄.
 * 카드 전체가 링크. 로그인 전 첫 화면처럼 펼침 없이 카드만 보여 줄 때 쓴다
 */
export function SummaryCard({ notice: n, to, state }: { notice: Notice; to?: string; state?: unknown }) {
  return (
    <Link to={to ?? `/notices/${n.id}`} state={state} className="group flex h-full flex-col rounded-[8px] border border-line bg-white px-5 pb-4 pt-4 text-ink transition-colors hover:border-ink">
      <AgencyIdentity name={n.agency} className="mb-3" />
      <p className="flex items-center gap-2 text-[13px]">
        <StatusBadge status={n.status} />
        {n.isNew && <NewMark />}
        <span className={`ml-auto text-[15px] font-extrabold tabular-nums tracking-[-0.02em] ${isUrgent(n.deadline) ? 'text-hot' : 'text-ink'}`}>{dday(n.deadline)}</span>
      </p>
      <h3 className="mt-2 line-clamp-2 text-[17px] font-bold leading-snug tracking-[-0.01em] group-hover:text-indigo">{n.title}</h3>
      <p className="mt-1 line-clamp-1 text-[13px] text-muted">{n.summary}</p>
      <p className="mt-2.5 line-clamp-2 text-[14px] leading-relaxed">{n.why}</p>
    </Link>
  )
}

/** 공고 카드(닫힌 모양): 카드 전체가 링크 */
export function NoticeCard({ notice: n, to, state }: { notice: Notice; to?: string; state?: unknown }) {
  return (
    <Link to={to ?? `/notices/${n.id}`} state={state} className="group relative flex h-full flex-col rounded-[8px] border border-line bg-white px-5 pb-4 pt-4 text-ink transition-colors hover:border-ink">
      <CardBody notice={n} />
    </Link>
  )
}
