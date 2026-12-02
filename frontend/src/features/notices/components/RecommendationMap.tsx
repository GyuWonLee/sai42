import { useId } from 'react'
import { Link } from '../../../shared/motion/NavigationMotion'
import { useStore } from '../../../app/store'
import type { Notice } from '../data/notices'
import { GROUP_LABEL, noConditionsFound, reasonFor, recommendationGroup, type RecommendationGroup } from '../lib/recommendations'
import { taskFitOf } from '../lib/taskFit'
import { fitScore } from '../lib/fitScore'
import { excludedScoreText, formatFitScore } from '../lib/noticeFitScore'
import type { RecommendationScore } from '../api/noticeAnalysisApi'

/**
 * 공고 상세 맨 위 판정(11-10 A안): 판정 이름 · 적합도 → 대표 사유 → 근거 한 줄. 사분면 지도는 여기서 그리지 않는다. 추천 API 8.1 카드(RecommendationCard)의 값을 그대로 받는 모양으로 둔다:
 * group · score · representativeReason · needsCompanyInput · needsSourceReview · dataBasis.
 * 서버와 연결하면 verdictFromNotice(시연 계산) 대신 응답 값을 넣는다. 순위 숫자는 받지 않고 보이지도 않는다.
 */
export type ApiRecommendationGroup = 'PRIORITY_REVIEW' | 'FIT_REVIEW' | 'CHECK_BEFORE_REVIEW' | 'ENRICHMENT_REQUIRED' | 'EXCLUDED_ELIGIBILITY' | 'EXCLUDED_TASK_FIT'
/** 8.1과 8.2의 total은 서버가 공식 점수와 가산점을 합산해 반올림한 적합도다. */
export type { RecommendationScore } from '../api/noticeAnalysisApi'
export type NoticeVerdict = {
  group: ApiRecommendationGroup | RecommendationGroup
  score: RecommendationScore | null
  representativeReason: string | null
  needsCompanyInput: boolean
  needsSourceReview: boolean
  dataBasis: 'COMPANY_SHARED' | 'PUBLIC_ONLY'
}

/** 서버의 제외 그룹 두 개는 화면에서 '추천 제외' 하나로 */
const shownGroup = (group: NoticeVerdict['group']): RecommendationGroup =>
  group === 'EXCLUDED_ELIGIBILITY' || group === 'EXCLUDED_TASK_FIT' ? 'EXCLUDED' : group

/** 제외 사유가 대표 사유로 오지 않을 때 쓰는 한 줄 */
const EXCLUDED_NOTE: Partial<Record<NoticeVerdict['group'], string>> = {
  EXCLUDED_ELIGIBILITY: '참여 제한 조건이 있어 추천하지 않습니다.',
  EXCLUDED_TASK_FIT: '과업이 우리 회사 일과 거리가 멀어 추천하지 않습니다.',
  EXCLUDED: '참여 제한 조건이 있거나 과업 관련성이 낮아 추천하지 않습니다.',
}

/** 시연 데이터로 8.1 카드 값을 흉내 낸다. 시연에는 가산 항목 자료가 없어 가산은 0점 */
export function verdictFromNotice(n: Notice, user: Parameters<typeof reasonFor>[1], fields: string[]): NoticeVerdict {
  const fit = taskFitOf(n)
  const official = fitScore(n).total
  return {
    group: recommendationGroup(n),
    score: { official, bonus: 0, total: official },
    representativeReason: reasonFor(n, user, fields) || null,
    needsCompanyInput: (fit.fit === 'UNDETERMINED' && fit.total > 0) || n.quals.some(q => q.state === '정보 부족'),
    needsSourceReview: noConditionsFound(n) || fit.total === 0,
    dataBasis: user && user.example !== false ? 'COMPANY_SHARED' : 'PUBLIC_ONLY',
  }
}

export function useNoticeVerdict(n: Notice) {
  const { user, fields } = useStore()
  return verdictFromNotice(n, user, fields)
}

/** evidence: 판정 아래 근거 한 줄(참여 자격 · 과업 일치 · 유사 실적). 있는 것만 가운뎃점으로 잇는다 */
/** 소제목 줄 오른쪽에 두는 판정 답(11-11 A안): 그룹 이름 · 적합도 점수 */
export function NoticeVerdictAnswer({ verdict }: { verdict: NoticeVerdict }) {
  const group = shownGroup(verdict.group)
  // 11-12: 추천 제외는 까닭이 드러나는 이름으로(전체 요약과 같게)
  const label = verdict.group === 'EXCLUDED_ELIGIBILITY' ? '참여 자격 제한' : verdict.group === 'EXCLUDED_TASK_FIT' ? '과업 연관성 낮음' : GROUP_LABEL[group]
  return <span className="notice-verdict-answer" data-group={group}><span className="notice-verdict-answer-group">{label}</span>{verdict.score && <> · 적합도 {formatFitScore(verdict.score.total)}점</>}</span>
}

/** hideHead: 판정 이름 · 점수를 소제목 줄에 따로 둘 때(NoticeVerdictAnswer) */
export function NoticeVerdictHeader({ noticeId, verdict, stale = false, evidence = [], hideHead = false }: { noticeId: string; verdict: NoticeVerdict; stale?: boolean; evidence?: (string | null | undefined | false)[]; hideHead?: boolean }) {
  const titleId = useId()
  const group = shownGroup(verdict.group)
  const excluded = excludedScoreText(verdict.score)
  const basis = evidence.filter(Boolean).join(' · ')
  const reason = group === 'EXCLUDED' ? verdict.representativeReason ?? EXCLUDED_NOTE[verdict.group] : verdict.representativeReason
  return (
    <section className={`notice-verdict${stale ? ' analysis-stale' : ''}`} data-group={group} aria-labelledby={hideHead ? undefined : titleId} aria-label={hideHead ? `추천 결과 ${GROUP_LABEL[group]}` : undefined}>
      <div className="notice-verdict-copy">
        {!hideHead && <div className="notice-verdict-head">
          <h2 id={titleId} className="notice-verdict-name">{GROUP_LABEL[group]}</h2>
          {verdict.score && <p className="notice-verdict-score"><span>적합도</span><b>{formatFitScore(verdict.score.total)}</b><span>점</span>{excluded && <small className="notice-verdict-score-note">{excluded}</small>}</p>}
        </div>}
        {/* 11-11: 판정 문장이 이유로 읽히게 이름표를 붙인다 */}
        {reason && <p className="notice-verdict-reason"><span className="notice-verdict-reason-label">추천 이유</span>{reason}</p>}
        {basis && <p className="notice-verdict-evidence">{basis}</p>}
        {hideHead && excluded && <p className="notice-fit-score-excluded">{excluded}</p>}
        {(verdict.needsCompanyInput || verdict.needsSourceReview) && group !== 'EXCLUDED' && <ul className="notice-verdict-todos">
          {verdict.needsCompanyInput && <li><span>회사 정보를 채우면 바로 다시 판정합니다</span><Link to="/company">회사 정보 채우기</Link></li>}
          {verdict.needsSourceReview && <li><span>원문에서 확인할 조건이 있습니다</span><Link replace to={`/notices/${noticeId}?tab=files#notice-details`}>원문 보기</Link></li>}
        </ul>}
        {verdict.dataBasis === 'PUBLIC_ONLY' && <p className="notice-verdict-basis">공개 정보 기준</p>}
      </div>
    </section>
  )
}

/**
 * 사분면 판정 지도(11-10 1안 용어): 세로축 '참여 자격'(충족 / 미확인), 가로축 '과업 일치'(높음 / 보통·미확인).
 * 축 이름은 한 번만 쓰고 칸 옆에는 답만 둔다. 미확인 = 확인 필요 · 정보 부족, 보통·미확인 = 과업 보통 · 확인 불가(정보 보완 필요 칸).
 * 칸 위치는 recommendations.ts 합성표를 따른다
 */
const CELLS: Exclude<RecommendationGroup, 'EXCLUDED'>[] = ['PRIORITY_REVIEW', 'FIT_REVIEW', 'CHECK_BEFORE_REVIEW', 'ENRICHMENT_REQUIRED']
const AXIS: Record<Exclude<RecommendationGroup, 'EXCLUDED'>, string> = {
  PRIORITY_REVIEW: '참여 자격 충족, 과업 일치 높음',
  FIT_REVIEW: '참여 자격 충족, 과업 일치 보통 또는 미확인',
  CHECK_BEFORE_REVIEW: '참여 자격 미확인, 과업 일치 높음',
  ENRICHMENT_REQUIRED: '참여 자격 미확인, 과업 일치 보통 또는 미확인',
}

export default function GroupMap({ group }: { group: RecommendationGroup }) {
  const label = group === 'EXCLUDED' ? '판정 지도: 네 칸 밖, 추천 제외' : `판정 지도: ${AXIS[group]} 칸, ${GROUP_LABEL[group]}`
  return (
    <div className="group-map-board" role="img" aria-label={label}>
      <span className="group-map-axis is-y">참여 자격</span>
      <span className="group-map-row" style={{ gridRow: 1 }}>충족</span>
      <span className="group-map-row" style={{ gridRow: 2 }}>미확인</span>
      <div className="group-map-plane">
        {CELLS.map(g => <div key={g} className="group-map-cell" data-group={g} data-active={g === group || undefined}><span>{GROUP_LABEL[g]}</span></div>)}
      </div>
      <span className="group-map-col is-high">높음</span>
      <span className="group-map-col is-mid">보통·미확인</span>
      <span className="group-map-axis is-x">과업 일치</span>
    </div>
  )
}
