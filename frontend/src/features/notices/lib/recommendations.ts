import { RECORD_FIELDS, type Notice } from '../data/notices'
import { CONTRACTS, contractsById } from '../../company/data/company'
import { byDeadlineDate } from './noticeFormat'
import { taskFitOf } from './taskFit'

/** 숨김은 공고 단위다. 신청 단위별 추천 카드와 공고 목록에서 온 관심 분야 카드에 같은 기준을 적용한다. */
export function visibleHomeNotices(notices: readonly Notice[], hidden: Readonly<Record<string, string>>): Notice[] {
  return notices.filter(notice =>
    (notice.noticeStatus === 'OPEN' || notice.noticeStatus === 'UNKNOWN') &&
    !Object.hasOwn(hidden, notice.parentNoticeId ?? notice.id))
}

/**
 * 추천 그룹(API 4.4 recommendationGroup · 3.11 합성표, BE3에 보낸 기준표). 서버가 없어 예시 데이터로 흉내 낸다.
 * 서버와 연결하면 이 계산을 쓰지 않고 응답의 recommendationGroup을 그대로 보여 준다(과업 적합성만으로 다시 계산하지 않는다).
 *
 *   자격 \ 과업      높음   보통   낮음   확인 불가
 *   충족              ①      ②      제외   ④
 *   확인 필요          ③      ④      제외   ④
 *   참여 제한          제외   제외   제외   제외
 *
 * 예시 데이터의 자격: active · conditional = 충족, check = 확인 필요(조건 0건 포함), no = 참여 제한
 */
export type RecommendationGroup = 'PRIORITY_REVIEW' | 'FIT_REVIEW' | 'CHECK_BEFORE_REVIEW' | 'ENRICHMENT_REQUIRED' | 'EXCLUDED'
export function recommendationGroup(notice: Notice): RecommendationGroup {
  if (notice.server) return notice.server.group
  if (notice.status === 'no') return 'EXCLUDED'
  const fit = taskFitOf(notice).fit
  if (fit === 'LOW') return 'EXCLUDED'
  if (fit === 'UNDETERMINED') return 'ENRICHMENT_REQUIRED'
  const satisfied = notice.status === 'active' || notice.status === 'conditional'
  if (satisfied) return fit === 'HIGH' ? 'PRIORITY_REVIEW' : 'FIT_REVIEW'
  return fit === 'HIGH' ? 'CHECK_BEFORE_REVIEW' : 'ENRICHMENT_REQUIRED'
}
/**
 * 단독 참여 기준 안내를 붙일 공고(FE-01): 공동수급을 허용하고 결과가 ① 우선 검토가 아닐 때만.
 * 시연에서는 공고의 계약 방식 글자로 본다. 서버와 연결하면 BE2가 같은 공고 버전에서 확인한 공동수급 허용 값과 서버 그룹으로 정한다(10-29 BE3 회신)
 */
export const showsSingleBidNote = (notice: Notice) => notice.joint.startsWith('공동수급 허용') && recommendationGroup(notice) !== 'PRIORITY_REVIEW'
/** 공고에서 참가 조건을 하나도 찾지 못했다(FE-02). '조건 없음 = 충족'으로 보이지 않고 원문 확인으로 안내한다 */
export const noConditionsFound = (notice: Notice) => !notice.conditionsVerifiedNone && !notice.quals.some(q => q.state !== '해당 없음')
/** 조건 0건이 정상으로 확인된 공고: '충족'으로 보이고 원문 확인 안내를 띄우지 않는다 */
export const conditionsVerifiedNone = (notice: Notice) => !!notice.conditionsVerifiedNone && !notice.quals.some(q => q.state !== '해당 없음')
/**
 * 화면 이름(10-29 C안): 이름에는 다음에 할 일 하나만, 이미 된 것은 GROUP_NOTE로 작게.
 * ①은 '모두 적합'이 선정 보장처럼 읽혀 API 표시명 '우선 검토'를 쓴다(BE3 회신). 서버 코드는 그대로다
 */
export const GROUP_LABEL: Record<RecommendationGroup, string> = {
  PRIORITY_REVIEW: '우선 검토',
  FIT_REVIEW: '과업 검토 필요',
  CHECK_BEFORE_REVIEW: '자격 확인 필요',
  ENRICHMENT_REQUIRED: '정보 보완 필요',
  EXCLUDED: '추천 제외',
}
/** 이름 아래 작은 글씨: 자격 · 과업 중 이미 된 것(이름과 같은 말을 되풀이하지 않는다) */
export const GROUP_NOTE: Record<RecommendationGroup, string> = {
  PRIORITY_REVIEW: '자격 충족 · 과업 높음',
  FIT_REVIEW: '자격 충족 · 과업 보통',
  CHECK_BEFORE_REVIEW: '과업 높음',
  ENRICHMENT_REQUIRED: '자격 또는 과업 확인 불가',
  EXCLUDED: '',
}

/** Use the same company records as the detail view; never expose demo records to a new company. */
export function recommendationRecords(notice: Notice, hasCompanyEvidence: boolean) {
  if (!hasCompanyEvidence) return []
  return contractsById(notice.recordIds)
}

// Cold-start relevance uses only supplied business text and interests.
// This ordering never changes eligibility or claims verified company evidence.
const TOPICS: [RegExp, RegExp][] = [
  [/문서|검색|요약|RAG|질의응답/i, /문서|검색|요약|질의응답/],
  [/챗봇|상담|언어|생성형|LLM/i, /챗봇|상담|질의응답|요약/],
  [/음성|인식|합성/, /음성|음성봇/],
  [/데이터|분석|플랫폼/, /데이터|분석|플랫폼/],
  [/트윈|GIS|공간정보/i, /트윈|교통|공간/],
  [/영상|CCTV/i, /영상|CCTV|표적/i],
  [/보안|정보보호/, /보안|정보보호/],
  [/네트워크|통신/, /네트워크|통신|장비/],
  [/웹|모바일|접근성/, /웹|모바일|접근성/],
  [/의료|헬스케어/, /의료|건강|보건/],
  [/교육|에듀테크/, /교육|학습/],
]

const TOPIC_LABELS = ['문서 검색·질의응답', '언어 AI·상담', '음성 AI', '데이터 분석', '디지털 트윈·공간정보', '영상 분석', '정보보호', '네트워크·통신', '웹·모바일', '의료·헬스케어', '교육']

/** Relevance explains the supplied input, never an unverified performance record. */
export function recommendationReason(notice: Notice, description: string, interests: string[]): string {
  const text = `${notice.title} ${notice.tags.join(' ')} ${notice.summary}`
  const business = TOPICS.findIndex(([source, target]) => source.test(description) && target.test(text))
  if (business >= 0) return `입력한 ${TOPIC_LABELS[business]} 사업과 연결됩니다.`
  const interest = interests.find(value => TOPICS.some(([source, target]) => source.test(value) && target.test(text)))
  return interest ? `선택한 ${interest} 분야의 사업입니다.` : '회사 사업과 연결되는 내용을 살펴볼 수 있습니다.'
}

export function firstRecommendations(notices: Notice[], description: string, interests: string[], limit = 6): Notice[] {
  const score = (n: Notice) => {
    const text = `${n.title} ${n.tags.join(' ')} ${n.summary}`
    return TOPICS.reduce((total, [source, target]) => total + (target.test(text) ? (source.test(description) ? 3 : 0) + (interests.some(value => source.test(value)) ? 1 : 0) : 0), 0)
  }
  return notices.map(notice => ({ notice, score: score(notice) }))
    .filter(item => item.score > 0)
    .sort((a, b) => b.score - a.score || byDeadlineDate(a.notice.deadline, b.notice.deadline))
    .slice(0, limit).map(item => item.notice)
}

type RecommendationUser = { example?: boolean; description?: string } | null

/**
 * 맞춤 공고(홈 '맞춤 공고 전체'에 들어가는 공고). 전체 공고에서도 같은 기준으로 '맞춤 공고'를 표시하고 결과를 바로 보여 준다.
 * 예시 회사: 실적 분야와 겹치거나 자격 확인이 필요한 공고 중 자격 충족 · 부분 충족 · 확인 필요. 새 회사: 입력한 사업 설명과 관심 분야로 고른 공고.
 * 추천 제외(참여 제한 · 과업 낮음)는 넣지 않는다(기준표 · API 3.11)
 */
export function customNotices(notices: Notice[], user: RecommendationUser, fields: string[]): Notice[] {
  if (user?.example === false) return firstRecommendations(notices, user.description ?? '', fields).filter(n => recommendationGroup(n) !== 'EXCLUDED')
  const records = fields.filter(f => RECORD_FIELDS.includes(f))
  return notices
    .filter(n => (n.status === 'active' || n.status === 'conditional' || n.status === 'check') && (n.tags.some(t => records.includes(t)) || n.status === 'check'))
    .filter(n => recommendationGroup(n) !== 'EXCLUDED')
}

/** 추천 이유 한 줄: 예시 회사는 공고 자료의 한 줄, 새 회사는 입력한 사업 설명 · 관심 분야와 이어지는 말 */
export const reasonFor = (notice: Notice, user: RecommendationUser, fields: string[]) =>
  user?.example === false ? recommendationReason(notice, user.description ?? '', fields) : notice.pitch ?? notice.why.split('. ')[0]

/**
 * 관심 분야 추가 제안(10-30 FE 요청, 목데이터). 추천은 회사가 고른 관심 분야 공고만 대상으로 해서(REC-001),
 * 관심 분야를 좁게 고른 회사는 잘 맞는 공고를 놓칠 수 있다. 공고 대신 회사의 과거 계약을 분야별로 한 번만 분류해 두고,
 * 2건 이상 해 본 분야가 관심 분야에 없으면 가장 많이 해 본 분야 하나를 제안한다. '다음에'를 누른 분야는 다시 띄우지 않는다.
 * 지금은 예시 회사 계약의 분야(CONTRACTS.field)로 흉내 낸다. 서버와 연결하면 BE가 내려주는 제안 분야와 근거 계약 건수를 그대로 쓴다(API 미정)
 */
export function fieldSuggestion(fields: string[], dismissed: string[], hasCompanyEvidence: boolean): { field: string; count: number } | null {
  if (!hasCompanyEvidence) return null
  const counts = new Map<string, number>()
  CONTRACTS.forEach(c => counts.set(c.field, (counts.get(c.field) ?? 0) + 1))
  const [best] = [...counts].filter(([field, count]) => count >= 2 && !fields.includes(field) && !dismissed.includes(field)).sort((a, b) => b[1] - a[1])
  return best ? { field: best[0], count: best[1] } : null
}
