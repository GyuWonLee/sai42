import type { Notice, Stage } from '../../notices/data/notices'
import { daysLeft, STATUS_ORDER } from '../../notices/lib/noticeFormat'
import { noticeDetailPath } from '../../notices/lib/noticeDetailPath'
import type { Message } from '../model/conversation'

export const SEARCH_EXAMPLES = ['챗봇 공고 찾아줘', '사전규격 문서 검색 공고', '10억 이상 데이터 사업']

const FIELD_WORDS: [RegExp, string][] = [
  [/챗봇|상담|질의응답|민원/, 'AI 챗봇·상담'],
  [/문서|요약|법령/, '문서 인식·검색'],
  [/데이터|플랫폼/, '데이터 구축·라벨링'],
  [/트윈/, 'GIS·디지털 트윈'],
  [/영상|cctv/i, '영상 분석'],
]
type Condition = { label: string; test: (notice: Notice) => boolean }

// 기존 검색 화면의 프론트 시연용 조건 해석을 채팅에서도 공유한다.
// 실제 AI 검색이나 API의 참가자격 판단을 대체하지 않는다.
export function searchConditions(query: string): Condition[] {
  const conditions: Condition[] = []
  const fields = FIELD_WORDS.filter(([re]) => re.test(query)).map(([, field]) => field)
  if (fields.length) conditions.push({ label: fields.join(' · '), test: notice => notice.tags.some(tag => fields.includes(tag)) })
  const stage: Stage | null = /사전규격/.test(query) ? '사전규격' : /본공고/.test(query) ? '본공고' : null
  if (stage) conditions.push({ label: stage, test: notice => notice.stage === stage })

  const span = query.match(/(\d+)\s*(주|일)/)
  const days = /일주일/.test(query) ? 7 : span ? Number(span[1]) * (span[2] === '주' ? 7 : 1) : null
  if (days && /넘게|이상|남은|여유/.test(query)) conditions.push({ label: `마감 ${days}일 이상 남음`, test: notice => notice.deadline !== null && daysLeft(notice.deadline) >= days })
  else if (/이번\s?주|임박|급한/.test(query)) conditions.push({ label: '마감 7일 이내', test: notice => notice.deadline !== null && daysLeft(notice.deadline) >= 0 && daysLeft(notice.deadline) <= 7 })

  const min = query.match(/(\d+(?:\.\d+)?)\s*억\s*(이상|넘는|넘게|초과)/)
  const max = query.match(/(\d+(?:\.\d+)?)\s*억\s*(이하|미만|아래)/)
  if (min) conditions.push({ label: `예산 ${min[1]}억 원 이상`, test: notice => notice.budget >= Number(min[1]) * 1e8 })
  if (max) conditions.push({ label: `예산 ${max[1]}억 원 이하`, test: notice => notice.budget <= Number(max[1]) * 1e8 })
  if (/낼 수 있|지원 가능|참여할 수|입찰 가능|자격 충족/.test(query)) conditions.push({ label: '참가자격 충족', test: notice => notice.status === 'active' || notice.status === 'conditional' })
  return conditions
}

export function hasNoticeSearchIntent(query: string, inNoticeConversation = false) {
  if (inNoticeConversation && !/(다른|새로운).*(공고|사업)|찾아|검색\s*(해|부탁)/.test(query)) return false
  return /공고.*(찾|검색)|사업.*찾|찾.*공고|검색해|검색\s*(해줘|부탁)/.test(query) || searchConditions(query).length > 0 && /공고|사업/.test(query)
}

export function searchNoticeReply(query: string, notices: Notice[]): Omit<Message, 'role'> {
  const conditions = searchConditions(query)
  // 조건으로 해석하지 못한 요청은 전체 목록을 일치 결과처럼 제시하지 않는다.
  const titleQuery = query.replace(/(공고|사업|찾아줘|찾아주세요|검색해줘|검색해주세요|검색|보여줘|보여주세요|알려줘|알려주세요)/g, '').trim()
  const hasTitle = titleQuery.length >= 2
  const matches = notices.filter(notice => conditions.length
    ? conditions.every(condition => condition.test(notice))
    : hasTitle && `${notice.title} ${notice.agency}`.includes(titleQuery))
    .sort((a, b) => STATUS_ORDER.indexOf(a.status) - STATUS_ORDER.indexOf(b.status) || daysLeft(a.deadline) - daysLeft(b.deadline))
  if (!conditions.length && !hasTitle) return { text: '찾으시는 분야나 공고명을 알려주세요. 예산과 마감 조건도 함께 말씀하실 수 있어요.' }
  return {
    text: matches.length ? `조건에 맞는 공고 ${matches.length}건을 찾았어요.${matches.length > 5 ? ' 먼저 5건을 보여드릴게요.' : ''}` : '조건에 맞는 공고를 찾지 못했어요. 분야나 예산 범위를 바꿔 다시 찾아볼까요?',
    search: { query, conditions: conditions.map(condition => condition.label), total: matches.length },
    references: matches.map(notice => ({ kind: 'notice', to: noticeDetailPath(notice), label: notice.title, due: notice.deadline, why: notice.pitch ?? notice.why.split('. ')[0] })),
  }
}
