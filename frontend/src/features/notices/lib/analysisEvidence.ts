import { SOURCE } from '../../company/data/company'
import { SOURCE_KEY } from '../../company/lib/profileFacts'
import type { AnalysisChangeEvent, AnalysisEvaluationItem, CompanyEvidenceSource } from '../api/noticeAnalysisApi'

/* 서버 분석 결과(8.2 · 8.3) 표시용. 판정 · 점수는 계산하지 않고 받은 값만 옮긴다 */

export const NO_TASK_TITLE = '과업 이름을 불러오지 못했습니다'
export const NO_ITEM_TITLE = '항목 이름을 불러오지 못했습니다'

const basisDate = (date: string | null) => {
  if (!date) return ''
  const [y, m, d] = date.slice(0, 10).split('-').map(Number)
  return y && m && d ? ` · ${y}년 ${m}월 ${d}일 기준` : ''
}
/** 근거 출처 하나: "나라장터 계약·낙찰 정보 · 2026년 10월 20일 기준" */
export function evidenceSourceText(source: CompanyEvidenceSource): string {
  const name = source.sourceKind === 'MEMBER_INPUT' ? '회사 직접 입력'
    : source.sourceKind === 'DOCUMENT_REVIEW' ? '회사가 확인한 자료'
    : source.sourceCode && Object.hasOwn(SOURCE_KEY, source.sourceCode) ? SOURCE[SOURCE_KEY[source.sourceCode]] : '공공 자료'
  return name + basisDate(source.basisDate)
}
/** 근거 출처 한 줄(여러 개는 쉼표). 빈 배열이면 null(근거 줄을 숨긴다) */
export function evidenceSourcesText(sources: readonly CompanyEvidenceSource[] | null | undefined): string | null {
  if (!sources?.length) return null
  return [...new Set(sources.map(evidenceSourceText))].join(', ')
}

/** 평가 항목 근거 보기(11-17): 근거가 부족한 상태마다 왜 부족한지와 보완할 점 */
export const EVALUATION_GUIDE: Record<string, { why: string; todo: string }> = {
  PREPARATION_REQUIRED: {
    why: '회사 자료만으로는 이 항목의 점수를 확정할 수 없어 제안서에서 준비해야 합니다.',
    todo: '제안서에 쓸 관련 실적·인증·특허 자료를 준비하고, 회사 정보에 등록해 두면 다음 분석에 반영됩니다.',
  },
  COMPANY_INFO_REQUIRED: {
    why: '평가에 필요한 회사 정보(실적·인력·인증 등)가 회사 정보에 없어 판단하지 못했습니다.',
    todo: '회사 정보에서 관련 실적이나 인증을 등록하거나 확인 자료를 올리면 다시 분석합니다.',
  },
  SOURCE_REVIEW_REQUIRED: {
    why: '공고 원문에서 이 항목의 평가 방법을 확정하지 못했습니다.',
    todo: '첨부된 제안요청서의 평가 기준표에서 이 항목의 배점과 평가 방법을 직접 확인하세요.',
  },
}

/**
 * 준비 필요 항목의 준비물(11-17): 평가 항목 이름으로 무엇을 준비하고 어디서 발급받거나 어디에 쓰는지 안내한다.
 * 맞는 규칙이 없으면 null(상태별 안내를 쓴다). 위에서부터 처음 맞는 규칙 하나만 쓴다.
 * 낱말 하나만으로 걸지 않는다("장애 대응"이 장애인기업으로, "사용자 인증"이 인증서로 잡히지 않게 서류를 특정할 수 있는 표현만).
 */
export type PreparationHint = { what: string; where: string }
const SOCIAL_ENTERPRISE_CERTIFICATE: PreparationHint = {
  what: '사회적기업 인증서',
  where: '고용노동부 사회적기업 인증서를 제출 서류에 함께 냅니다.',
}
const EXCLUDED_PRELIMINARY_SOCIAL_ENTERPRISE =
  /예비\s*사회적\s*기업\s*(?:[은을이]\s*)?(?:제외|미인정|불인정|인정\s*(?:안(?!내)|(?:하지|되지)\s*않))/g

const PREPARATION_HINTS: ReadonlyArray<readonly [RegExp, PreparationHint]> = [
  // 가격: 실제로 가격을 평가하는 표현만("비가격 평가"는 제외)
  [/(?<!비)가격\s*(평가|점수)|입찰\s*(금액|가격)/, { what: '입찰 금액과 가격 산출 내역(가격 제안서). 가격 점수는 제출한 입찰 금액으로 계산됩니다.', where: '나라장터 전자입찰에서 입찰서에 금액을 넣고, 산출 내역은 공고가 정한 방법(가격 제안서 첨부 등)으로 냅니다.' }],
  [/경영\s*상태|신용/, { what: '신용평가등급 확인서(입찰 공고일 기준 유효기간 안의 것)', where: '신용평가기관에서 발급받아 제안서 제출 서류에 함께 냅니다.' }],
  [/실적/, { what: '유사 사업 실적증명서 또는 계약서·완료 확인 서류', where: '사업을 맡긴 발주기관에 실적증명 발급을 요청해 제안서 실적 부분에 붙입니다.' }],
  [/투입\s*인력|인력\s*(구성|투입|적정)|참여\s*인력|기술자/, { what: '투입 인력 명단과 재직·경력 증명서, 자격증 사본', where: 'SW 기술자 경력은 한국소프트웨어산업협회에서 발급받고, 제안서 투입 인력 부분에 붙입니다.' }],
  // 기업 유형마다 서류와 발급처가 다르다
  [/여성\s*기업/, { what: '여성기업 확인서', where: '공공구매종합정보망 SMPP에서 신청·출력합니다(지방중소벤처기업청 발급). 제출 서류에 함께 냅니다.' }],
  [/장애인\s*기업/, { what: '장애인기업 확인서', where: '공공구매종합정보망 SMPP에서 신청·출력합니다(지방중소벤처기업청 발급). 제출 서류에 함께 냅니다.' }],
  // 두 유형을 함께 허용한 표현을 단일 유형보다 먼저 판별한다.
  [/\(\s*예비\s*\)\s*사회적\s*기업|예비\s*사회적\s*기업\s*(및|또는|·|,)\s*사회적\s*기업|(?<!예비\s*)사회적\s*기업\s*(및|또는|·|,)\s*예비\s*사회적\s*기업|사회적\s*기업\s*\(?\s*예비\s*사회적\s*기업\s*포함/, { what: '사회적기업 인증서 또는 예비사회적기업 지정서', where: '사회적기업은 고용노동부 인증서, 예비사회적기업은 지정한 기관(지방자치단체 또는 중앙부처)의 지정서를 제출 서류에 함께 냅니다.' }],
  [/예비\s*사회적\s*기업/, { what: '예비사회적기업 지정서', where: '지정한 기관(지방자치단체 또는 중앙부처)이 발급한 지정서를 제출 서류에 함께 냅니다.' }],
  [/사회적\s*기업/, SOCIAL_ENTERPRISE_CERTIFICATE],
  // 중소기업 여부를 평가하는 항목만("상생협력 추진 계획"처럼 기업 규모 증빙을 뜻하지 않는 제목은 제외)
  [/중소\s*기업\s*(여부|확인|우대|가점|해당)/, { what: '중소기업 확인서', where: '중소기업현황정보시스템에서 발급받아 제출 서류에 함께 냅니다.' }],
  // 인증: 보유·취득을 평가하는 표현만("공동인증서 로그인 구현", "ISO 8601 날짜 형식" 같은 기술 항목은 제외)
  [/인증\s*(보유|취득|현황)|인증서\s*(보유|사본|제출)|(ISO\s*\d+|GS)\s*인증/i, { what: '보유 인증서 사본(ISO, GS 인증, 보안 인증 등)', where: '인증기관이 발급한 인증서를 제안서 해당 부분에 붙입니다.' }],
  [/특허|지식\s*재산/, { what: '특허 등록증 사본', where: '특허청 특허로·KIPRIS에서 확인해 제안서 해당 부분에 붙입니다.' }],
  [/교육|훈련/, { what: '교육·훈련 계획(대상, 일정, 방법, 교재)', where: '제안서의 교육·훈련 부분에 작성합니다.' }],
  [/유지\s*보수|하자/, { what: '유지보수·하자보수 계획(기간, 담당 인력, 장애 대응 시간)', where: '제안서의 유지보수 부분에 작성합니다.' }],
  [/일정|관리\s*방법론|사업\s*관리/, { what: '추진 일정표(WBS)와 사업 관리 조직·보고 체계', where: '제안서의 사업 관리 부분에 작성합니다.' }],
  [/보안|기밀/, { what: '보안 관리 계획(자료 반출 통제, 접근 통제, 보안 서약)', where: '제안서의 보안 부분에 작성하고, 보안서약서는 착수 때 냅니다.' }],
]
export function preparationHint(title: string | null | undefined): PreparationHint | null {
  if (!title) return null
  const withoutExclusion = title.replace(EXCLUDED_PRELIMINARY_SOCIAL_ENTERPRISE, ' ')
  const excludesPreliminary = withoutExclusion !== title
  // 제외 조건이 있으면 제목 앞쪽의 '(예비)사회적기업'이나 열거된 예비사회적기업도 평가 대상에서 뺀다.
  const eligibleTitle = excludesPreliminary
    ? withoutExclusion.replace(/\(\s*예비\s*\)|예비\s*사회적\s*기업|\(\s*\)/g, ' ')
    : title

  for (const [pattern, hint] of PREPARATION_HINTS) {
    if (!pattern.test(eligibleTitle)) continue
    if (excludesPreliminary && hint === SOCIAL_ENTERPRISE_CERTIFICATE) {
      return { ...hint, where: hint.where + ' 예비사회적기업은 인정되지 않습니다.' }
    }
    return hint
  }
  return null
}

export type EvaluationGroup = { head: AnalysisEvaluationItem | null; items: AnalysisEvaluationItem[]; sum: number; incomplete: boolean }
/**
 * 평가 항목 묶기: 상위 항목(leaf=false)은 묶음 제목, 각 leaf는 가장 가까운 상위 항목 아래로. 배점 합계는 leaf만 더한다.
 * leaf가 빠진 예전 응답은 모두 leaf로 본다. 배점이 빠진 항목이 있으면 incomplete(합계 뒤 '이상')
 */
export function groupEvaluationItems(items: readonly AnalysisEvaluationItem[]): { groups: EvaluationGroup[]; total: number; incomplete: boolean } {
  const byId = new Map(items.map(item => [item.evaluationCriterionId, item]))
  const isLeaf = (item: AnalysisEvaluationItem) => item.leaf !== false
  const headOf = (item: AnalysisEvaluationItem) => {
    let parent = item.parentCriterionId ? byId.get(item.parentCriterionId) : undefined
    const seen = new Set<string>()
    while (parent && isLeaf(parent) && parent.parentCriterionId && !seen.has(parent.evaluationCriterionId)) {
      seen.add(parent.evaluationCriterionId); parent = byId.get(parent.parentCriterionId)
    }
    return parent && !isLeaf(parent) ? parent : null
  }
  const groups: EvaluationGroup[] = []
  for (const item of items.filter(isLeaf)) {
    const head = headOf(item)
    let group = groups.find(g => g.head?.evaluationCriterionId === (head?.evaluationCriterionId ?? null) || (!g.head && !head))
    if (!group) groups.push(group = { head, items: [], sum: 0, incomplete: false })
    group.items.push(item)
    if (typeof item.points === 'number') group.sum += item.points
    else group.incomplete = true
  }
  return { groups, total: groups.reduce((sum, g) => sum + g.sum, 0), incomplete: groups.some(g => g.incomplete) }
}

const TRIGGER: Record<string, string> = {
  ON_DEMAND_REQUESTED: '분석 요청', SCHEDULED_DAILY_REFRESH: '정기 확인', COMPANY_PROFILE_CHANGED: '회사 정보 변경',
  INTEREST_INDUSTRIES_CHANGED: '관심 분야 변경', COMPANY_EVIDENCE_CONFIRMED: '회사 자료 확인', COMPANY_EVIDENCE_DELETED: '회사 자료 삭제',
  ADMIN_AUTHORITY_REVOKED: '관리자 권한 변경', NOTICE_CORRECTED: '공고 정정', NOTICE_VERSION_CREATED: '공고 변경',
}
/** 가장 최근에 추천 그룹이 바뀐 게시. 처음 게시 · 그룹이 같은 다시 게시는 넘긴다 */
export function lastGroupChange(events: readonly AnalysisChangeEvent[]) {
  const event = events.find(e => e.eventType === 'ANALYSIS_PUBLISHED' && e.publication?.changeType === 'REPLACE'
    && e.publication.before?.recommendationGroup && e.publication.after?.recommendationGroup
    && e.publication.before.recommendationGroup !== e.publication.after.recommendationGroup)
  if (!event?.publication?.before || !event.publication.after) return null
  return {
    before: event.publication.before.recommendationGroup!, after: event.publication.after.recommendationGroup!,
    at: event.occurredAt, trigger: event.trigger && Object.hasOwn(TRIGGER, event.trigger) ? TRIGGER[event.trigger] : null,
  }
}
