// 시연용 예시 공고. 실제 나라장터 공고가 아니다.
import { contractsById, contractLabel, PATENTS, type ContractId } from '../../company/data/company'
import { reviewStatus } from '../lib/reviewStatus'
import { BUSINESS_FIELDS } from '../../company/data/businessFields'
import type { EvidenceAccess } from '../lib/evidenceAccess'

export type Stage = '사전규격' | '본공고'
export type Status = 'active' | 'conditional' | 'check' | 'no'
export type TaskId = 'isms' | 'small' | 'registration' | 'software'
/**
 * 정보 부족: 회사 정보가 없어 판정하지 못함 → 알려 주면 바로 풀린다
 * 확인 필요: 공고 조건의 뜻이 애매함 → 발주기관 문의가 필요하다
 */
export type QualState = '충족' | '미충족' | '정보 부족' | '확인 필요' | '해당 없음'
export type Strength = '공공 기록' | '공시 자료' | '회사 소개' | '자료 없음'

export interface Qual {
  name: string
  state: QualState
  evidence: string
  source: string
  /** 원문 조항 */
  clause: string
  /** '정보 부족'인 경우, 어떤 질문에 답하면 풀리는지 */
  pending?: TaskId
  /** 원문 근거 조회 상태(API 3.12). 없으면 쓸 수 있음. 쓸 수 없으면 원문 조항(clause)과 위치를 화면에 내지 않는다 */
  evidenceAccess?: EvidenceAccess
}

export interface TaskMatch {
  task: string
  result: '대응 확인' | '일부 대응' | '불일치' | '판단 불가'
  evidence: string
  strength: Strength
  recordIds?: ContractId[]
}

/** 평가 항목과, 그 항목에서 내세울 수 있는 회사 이력. 예상 점수는 계산하지 않는다 */
export interface EvalItem {
  item: string
  kind: '정량' | '정성'
  /** 공고 평가표에 적힌 배점 (공고 정보) */
  points: number
  meaning: string
  links: { title: string; strength: Strength; recordId?: ContractId }[]
  /** 연결된 이력이 없을 때 안내 */
  empty?: string
}

export interface Resolution {
  status: Status
  reason: string
  /** 카드에 쓰는 줄글 이유 */
  why: string
}

export interface Notice {
  id: string
  parentNoticeId?: string | null
  title: string
  summary: string
  /** 사업 설명(summary) 안에서 색을 넣어 보이는 낱말. summary에 그대로 들어 있는 말만 쓴다 */
  keywords?: string[]
  agency: string
  budget: number
  stage: Stage
  posted: string
  /** 대표 마감일(API 7.1 대표 마감). 마감 기준이 빠졌거나 서로 맞지 않으면 null이고 공고 상태는 UNKNOWN(마감 미확정)이다 */
  deadline: string | null
  status: Status
  /** 카드에 보이는 판단 이유 한 줄 */
  reason: string
  /** 왜 이 공고를 보여 주는지, 카드에 쓰는 줄글 */
  why: string
  /** 홈 카드의 '우리와 맞는 이유' 한 줄. 없으면 why의 첫 문장 */
  pitch?: string
  /** 보완 안내: 다음 단계로 올라가려면 무엇을 하면 되는지 */
  fix: string
  tags: string[]
  /** 이 공고의 자격·과업 검토에 실제로 연결한 계약. 추천·상세·대화의 공통 근거. */
  recordIds: ContractId[]
  isNew?: boolean
  contract: string
  joint: string
  period: string
  quals: Qual[]
  tasks: TaskMatch[]
  evals: EvalItem[]
  /** 공고 핵심 요약 */
  outline: { purpose: string; scope: string[]; skills: string[] }
  /** 원문·첨부 */
  files: { name: string; size: string; points: string[]; url?: string }[]
  doc: string
  history: { date: string; text: string }[]
  pending?: TaskId
  resolved?: Record<'yes' | 'no', Resolution>
  /** 나라장터 공고번호(API 7.2 bidNoticeNumber)와 현재 차수(currentOrder). 정정공고가 나오면 차수가 오른다 */
  bidNoticeNumber: string
  order: string
  /** 공고 상태(API 7.1 status): 진행 · 마감 · 취소 · 마감 미확정. 판정 결과(status)와 다른 값이다 */
  noticeStatus: NoticeStatus
  /** 마감 미확정(UNKNOWN, statusReason DEADLINE_UNDETERMINED)인 까닭: 원문에 적힌 마감 후보들. 화면은 어느 쪽이 맞다고 고르지 않는다 */
  deadlineIssue?: DeadlineIssue
  /**
   * 참가 조건 0건이 정상으로 확인됨(자격 검토 완료 · 필수 입력 누락 없음 · 적용 범위 확인, API 대표 자격 합성).
   * 서버가 알려 주는 값이다. 이때는 조건이 없어도 '충족'이고 '참여 자격을 확인하지 못했습니다' 안내를 띄우지 않는다
   */
  conditionsVerifiedNone?: boolean
  /** 원문을 열 수 있는지(서버 값). false면 [원문 보기]를 만들지 않는다(10-29 BE3 회신) */
  sourceAvailable?: boolean
  /** 취소된 공고: 취소일과 사유. 취소되면 분석 결과를 쓰지 않고(결과 무효) 새 준비 · 저장을 막는다 */
  cancelled?: { date: string; reason: string }
  /** 정정 전후 내용(차수마다). 공고 원문 정정을 그대로 옮긴 예시 */
  corrections?: Correction[]
  /** 확정 전 정정 공고(API 8.2 pendingNoticeCorrection, 11-08 BE3 회신): 있으면 상세에 '정정 공고 확인 중' 한 줄 */
  pendingCorrection?: PendingCorrection
  /**
   * 참가 가능 지역(API 7.1 region). '전국'은 원천이 지역 제한 없음이라고 준 경우만.
   * 원천에 지역 조건이 없으면 null(미확인): 지역 행이 없다고 제한 없음으로 바꿔 보이지 않는다(BE2 11-01)
   */
  region: string | null
  /** 서비스 범위(API 7.1 scope): SW·AI 공고면 안, 장비 설치처럼 범위 밖이면 밖. AI 분류 전이면 null이고 범위 밖으로 단정하지 않는다(BE2 11-01) */
  serviceScope: 'IN' | 'OUT' | null
  /** 입찰참가등록 마감일. 모르면 비워 두고 자격 기준일은 입찰 마감일을 잠정으로 쓴다(기능명세 6.2.2) */
  registrationDeadline?: string
  /**
   * 서버 추천 카드(8.1)로 만든 공고(11-11). 그룹 · 점수 · 이유는 이 값을 그대로 쓰고 다시 계산하지 않는다.
   * 8.1에 없는 예산 · 참가자격 충족률 · 유사 실적 건수는 카드에서 '확인 전'(BE3 요청 중)
   */
  server?: ServerRecommendation
  /** 서버 공고 목록(7.1)에서 온 아직 분석 결과가 없는 공고(11-13 관심 분야). 판정을 흉내 내지 않고 '분석 전'으로 둔다 */
  awaitingAnalysis?: boolean
}

export type ServerRecommendation = {
  group: 'PRIORITY_REVIEW' | 'FIT_REVIEW' | 'CHECK_BEFORE_REVIEW' | 'ENRICHMENT_REQUIRED' | 'EXCLUDED'
  /** 8.1이 제공한 적합도 총점(score.total). 채점 전이면 null. */
  score: number | null
  eligibilityStatus: string
  taskFit: string
  /** 자격 조건 수(해당 없음 제외)와 그중 충족 수. 없으면 null → 충족률 '확인 전' */
  eligibility: { satisfied: number; total: number } | null
  /** 과업과 직접 · 부분 관련으로 연결된 회사 실적 수. 근거를 볼 수 없으면 null → '확인 전' */
  relatedProjects: number | null
}

/** 취소가 먼저, 다음으로 마감을 정할 수 없으면 UNKNOWN, 그다음 마감 시각과 비교해 OPEN · CLOSED(API 7.1 우선순위) */
export type NoticeStatus = 'OPEN' | 'CLOSED' | 'CANCELLED' | 'UNKNOWN'
export type DeadlineIssue = { candidates: { date: string; where: string }[] }
export type Correction = { date: string; order: string; changes: { field: string; before: string; after: string }[] }
/** 확정 전 정정: 차수 · 알게 된 시각 · 바뀐 항목 코드(화면 이름은 FE가 바꾼다) */
export type PendingCorrection = { order: string; detectedAt: string; changedFields: string[] }

/* 포티투마루 공통 자격 — 공고마다 같은 회사 정보로 판정한다 */
const SRC_G2B = '나라장터 업체 정보 · 10월 20일 기준'
const reg: Qual = {
  name: '경쟁입찰참가자격 등록',
  state: '충족',
  evidence: '용역 분야 경쟁입찰참가자격이 등록되어 있습니다.',
  source: SRC_G2B,
  clause: '「국가를 당사자로 하는 계약에 관한 법률 시행령」 제12조에 따른 경쟁입찰참가자격을 갖춘 자',
}
const sw: Qual = {
  name: '소프트웨어사업자 신고 (업종코드 1468)',
  state: '충족',
  evidence: '소프트웨어사업자 업종이 등록되어 있습니다.',
  source: SRC_G2B,
  clause: '「소프트웨어 진흥법」 제58조에 따라 소프트웨어사업자(컴퓨터관련서비스사업, 업종코드 1468)로 신고한 자',
}
const sme: Qual = {
  name: '중소기업',
  state: '충족',
  evidence: '중소기업 확인서가 2027년 3월 31일까지 유효합니다.',
  source: '회사 제출 확인서 · 관리자 확인',
  clause: '「중소기업기본법」 제2조에 따른 중소기업으로서 중소기업 확인서를 제출할 수 있는 자',
}
const sanction: Qual = {
  name: '부정당업자 제재 없음',
  state: '충족',
  evidence: '입찰참가자격 제한 이력이 없습니다.',
  source: '조달청 부정당제재 정보 · 10월 20일 기준',
  clause: '입찰 공고일 현재 「국가계약법」 제27조에 따른 입찰참가자격 제한을 받고 있지 않은 자',
}
const record = (what: string, state: QualState, evidence = '확인된 유사 실적이 없습니다.'): Qual => ({
  name: `최근 5년 ${what} 실적`,
  state,
  evidence,
  source: '나라장터 계약 이력',
  clause: `공고일 기준 최근 5년 이내 ${what} 실적이 1건 이상인 자`,
})

function evalsFor(s: Seed): EvalItem[] {
  const records = contractsById(s.recordIds).map(record => ({ title: contractLabel(record), strength: record.strength, recordId: record.id }))
  const languageAI = s.tags.some(tag => ['AI 챗봇·상담', '문서 인식·검색'].includes(tag))
  return [
    {
      item: '유사 사업 수행 실적',
      kind: '정량',
      points: 10,
      meaning: '최근 몇 년 동안 비슷한 공공 사업을 몇 건, 얼마 규모로 수행했는지 봅니다.',
      links: records,
      empty: '확인된 관련 계약이 없습니다. 수행 실적증명서가 필요합니다.',
    },
    {
      item: '기업 신용도',
      kind: '정량',
      points: 5,
      meaning: '신용평가 등급으로 사업을 끝까지 수행할 재무 안정성을 봅니다.',
      links: [],
      empty: '재무 탭에 신용등급을 넣으면 연결합니다.',
    },
    {
      item: '기술 구현 방안',
      kind: '정성',
      points: 25,
      meaning: '요구 기능을 어떤 기술로, 어떻게 구현할지 제안서로 봅니다.',
      links: languageAI ? PATENTS.filter(p => p.mine === true && p.status === '등록').map(p => ({ title: `특허 · ${p.title}`, strength: '공공 기록' as const })) : s.match.strength === '회사 소개' ? [{ title: s.match.evidence, strength: '회사 소개' }] : [],
      empty: '요구 기술을 확인할 기술 자료가 필요합니다.',
    },
    {
      item: '유사 시스템 구축 경험',
      kind: '정성',
      points: 15,
      meaning: '비슷한 시스템을 직접 만들고 운영해 본 경험을 제안서로 봅니다.',
      links: s.match.result === '대응 확인' ? records : [],
      empty: '이 분야의 구축 경험을 확인할 수행 실적증명서가 필요합니다.',
    },
    {
      item: '사업 관리·투입 인력',
      kind: '정성',
      points: 10,
      meaning: '투입 인력의 경력과 일정·품질 관리 방안을 봅니다.',
      links: [],
      empty: '투입 인력 이력은 공개 자료로 확인되지 않습니다.',
    },
    { item: '사업 이해도', kind: '정성', points: 15, meaning: '사업 목적과 발주기관의 현황을 얼마나 이해했는지 제안서로 봅니다.', links: [], empty: '제안서 내용으로 평가해서 연결할 이력이 없습니다.' },
    { item: '입찰 가격', kind: '정량', points: 20, meaning: '입찰 가격으로 평가합니다. 회사 이력과는 관계가 없습니다.', links: [], empty: '해당 없음' },
  ]
}

interface Seed {
  id: string
  title: string
  summary: string
  keywords?: string[]
  agency: string
  budget: number
  stage: Stage
  posted: string
  /** 마감 미확정 공고는 null과 deadlineIssue를 함께 준다 */
  deadline: string | null
  deadlineIssue?: DeadlineIssue
  status: Status
  reason: string
  /** 왜 이 공고를 보여 주는지, 카드에 쓰는 줄글 */
  why: string
  pitch?: string
  fix: string
  tags: string[]
  recordIds: ContractId[]
  isNew?: boolean
  joint?: string
  period?: string
  core: string
  record: [what: string, state: QualState, evidence?: string]
  match: TaskMatch
  extra?: Qual[]
  /** 이 공고에는 없는 공통 자격. 공고마다 참가자격 수가 다르다 */
  omit?: ('sme' | 'sanction')[]
  history?: { date: string; text: string }[]
  pending?: TaskId
  resolved?: Record<'yes' | 'no', Resolution>
  purpose?: string
  scope?: string[]
  skills?: string[]
  /** 공고번호 · 차수(없으면 000) */
  no: string
  order?: string
  cancelled?: Notice['cancelled']
  corrections?: Correction[]
  /** 비우면 '전국'. null은 원천에 지역 조건이 없는 공고 */
  region?: string | null
  /** AI가 아직 서비스 범위 · 분야를 분류하지 않은 공고 */
  unclassified?: boolean
  /** 입찰참가등록 마감일을 공고에서 찾지 못한 본공고(기준일을 입찰 마감으로 잠정 적용) */
  noRegistration?: boolean
  /** 조건 이름별 원문 근거 조회 상태(쓸 수 없는 근거 예시) */
  evidenceAccess?: Record<string, EvidenceAccess>
  /** 공고 원문에서 참가 조건 · 핵심 과업을 찾지 못한 공고(FE-02 · FE-03 예시). 조건 · 과업을 비워 둔다 */
  noConditions?: boolean
  noTasks?: boolean
  /** 조건 0건이 정상으로 확인된 공고(noConditions와 함께 쓴다) */
  conditionsVerifiedNone?: boolean
  /** 두 번째 핵심 과업(기존 시스템 연계)에 회사 근거가 있는 공고만 덮어쓴다 */
  linkTask?: Pick<TaskMatch, 'result' | 'evidence' | 'strength'>
}

// 입찰참가등록 마감은 보통 입찰 마감 전날이다(예시 데이터)
const dayBefore = (iso: string) => new Date(new Date(`${iso}T00:00:00Z`).getTime() - 86_400_000).toISOString().slice(0, 10)
// 예시 화면 날짜(lib/format의 TODAY)와 같은 날. 마감이 지났으면 마감 공고
const MOCK_TODAY = '2026-10-21'

function filesFor(s: Seed): Notice['files'] {
  return [
    s.stage === '사전규격'
      ? { name: '사전규격서', size: '9쪽', points: ['사업 개요와 예산', '참가자격 초안', '규격에 대한 의견 제출 방법'] }
      : { name: '입찰공고문', size: '6쪽', points: ['참가자격과 제한 조건', '입찰·제안서 제출 일정', '제출 서류 목록'] },
    { name: '제안요청서', size: '48쪽', points: ['Ⅲ. 입찰 참가자격 (p.12)', `핵심 과업: ${s.core}`, '수행 실적 인정 기준'] },
    { name: '과업지시서', size: '22쪽', points: ['수행 범위와 산출물', '보안·개인정보 준수 사항', '하자보수와 운영 지원 기간'] },
    { name: '기술평가표', size: '3쪽', points: ['평가 항목 7개', '정량 3개 · 정성 4개'] },
    { name: '제출 서식', size: '11종', points: ['제안서 표지와 요약서', '실적증명서 양식', '보안 서약서'] },
  ]
}

function make(s: Seed): Notice {
  const records = contractsById(s.recordIds)
  const recordQual = record(...s.record)
  if (records.length) recordQual.evidence = `관련 계약 ${records.length}건: ${records.map(contractLabel).join(' / ')}`
  const quals = (s.noConditions ? [] : [reg, sw, ...(s.omit?.includes('sme') ? [] : [sme]), ...(s.omit?.includes('sanction') ? [] : [sanction]), recordQual, ...(s.extra ?? [])])
    .map(q => s.evidenceAccess?.[q.name] ? { ...q, evidenceAccess: s.evidenceAccess[q.name] } : q)
  const match = { ...s.match, recordIds: s.match.strength === '공공 기록' && s.match.result !== '불일치' ? s.recordIds : [] }
  if (match.result === '대응 확인') match.evidence = records.map(contractLabel).join(' / ')
  const status = reviewStatus(quals, s.noTasks ? undefined : match, s.conditionsVerifiedNone)
  return {
    id: s.id,
    title: s.title,
    summary: s.summary,
    keywords: s.keywords,
    agency: s.agency,
    budget: s.budget,
    stage: s.stage,
    posted: s.posted,
    deadline: s.deadline,
    status,
    reason: status === 'active' ? `필수자격 ${quals.filter(q => q.state !== '해당 없음').length}개 모두 충족 · 유사 실적 ${records.length}건` : s.reason,
    why: s.why,
    pitch: s.pitch,
    fix: s.fix,
    tags: s.tags,
    recordIds: s.recordIds,
    isNew: s.isNew,
    contract: '협상에 의한 계약',
    joint: s.joint ?? '공동수급 허용 (3개사 이하)',
    period: s.period ?? '계약일로부터 8개월',
    quals,
    tasks: s.noTasks ? [] : [
      match,
      { task: '기존 업무 시스템과 연계', ...(s.linkTask ?? { result: '일부 대응', evidence: '연계 경험은 회사 소개 자료에만 있습니다.', strength: '회사 소개' }) },
      { task: '운영·유지관리', result: '판단 불가', evidence: '운영 인력 계획은 제안서에서 확인됩니다.', strength: '자료 없음' },
    ],
    evals: evalsFor(s),
    outline: {
      purpose: s.purpose ?? s.summary,
      scope: s.scope ?? [s.core, '기존 업무 시스템과 연계', '시범 운영과 유지관리'],
      skills: s.skills ?? [`${s.record[0]} 경험`, '공공기관 보안·개인정보 기준 준수', '운영 인력 상주 또는 원격 지원'],
    },
    files: filesFor(s),
    doc: s.stage === '사전규격' ? '사전규격서 p.4 · Ⅲ. 입찰 참가자격' : '제안요청서 p.12 · Ⅲ. 입찰 참가자격',
    history: s.history ?? [{ date: s.posted, text: s.stage === '사전규격' ? '사전규격 공개' : '입찰공고 게시' }],
    pending: s.pending,
    resolved: s.resolved,
    bidNoticeNumber: s.no,
    order: s.order ?? '000',
    noticeStatus: s.cancelled ? 'CANCELLED' : s.deadline === null ? 'UNKNOWN' : s.deadline < MOCK_TODAY ? 'CLOSED' : 'OPEN',
    deadlineIssue: s.deadlineIssue,
    conditionsVerifiedNone: s.conditionsVerifiedNone,
    cancelled: s.cancelled,
    corrections: s.corrections,
    region: s.region === undefined ? '전국' : s.region,
    serviceScope: s.unclassified ? null : s.tags.length ? 'IN' : 'OUT',
    registrationDeadline: s.stage === '본공고' && !s.noRegistration && s.deadline ? dayBefore(s.deadline) : undefined,
  }
}

const directProd: Qual = {
  name: '직접생산확인 (소프트웨어 개발)',
  state: '충족',
  evidence: '직접생산확인 증명서가 2027년 2월까지 유효합니다.',
  source: '회사 제출 증명서 · 회사 확인',
  clause: '「판로지원법」 제9조에 따른 직접생산확인 증명서(소프트웨어 개발)를 보유한 자',
}
const ictBiz: Qual = {
  name: '정보통신공사업 등록',
  state: '미충족',
  evidence: '정보통신공사업 등록 내역이 없습니다.',
  source: SRC_G2B,
  clause: '「정보통신공사업법」 제14조에 따라 정보통신공사업을 등록한 자',
}
const defense: Qual = {
  name: '방산업체 지정',
  state: '미충족',
  evidence: '방산업체로 지정된 내역이 없습니다.',
  source: '방위사업청 공개 정보',
  clause: '「방위사업법」 제35조에 따라 방산업체로 지정된 자',
}
const securityCheck: Qual = {
  name: '국방 보안측정 통과',
  state: '미충족',
  evidence: '국방 분야 계약 이력이 없어 보안측정을 받은 적이 없습니다.',
  source: '나라장터 계약 이력',
  clause: '입찰 공고일 현재 국군방첩사령부 보안측정을 통과한 자',
}

const ismsQual: Qual = {
  name: '정보보호 관리체계(ISMS) 인증',
  state: '정보 부족',
  evidence: '공개 자료에서 인증 내역을 찾지 못했습니다. 미충족으로 보지 않고, 알려주시면 참여 자격을 확인합니다.',
  source: '자료 없음',
  clause: '「정보통신망법」 제47조에 따른 정보보호 관리체계(ISMS) 인증을 보유한 자',
  pending: 'isms',
}

export const NOTICES: Notice[] = [
  make({
    id: 'n1',
    no: 'R26BK01736088',
    recordIds: ['seoul-chatbot', 'nhis-consultation'],
    omit: ['sanction'],
    extra: [directProd],
    title: '성남시 AI 민원 상담 챗봇 구축 사업',
    summary: '시민 민원을 자동으로 분류하고 답하는 챗봇을 만드는 사업입니다.',
    keywords: ['민원', '챗봇'],
    agency: '성남시',
    budget: 320_000_000,
    stage: '본공고',
    posted: '2026-10-19',
    deadline: '2026-10-26',
    status: 'active',
    reason: '참여 자격 충족 · 상담 시스템 구축 경험',
    why: '2024년 서울시 AI 민원 상담 챗봇 고도화 경험을 활용할 수 있습니다. 참여 자격도 충족합니다.',
    pitch: '거의 같은 챗봇을 작년에 만들었습니다',
    fix: '참여 자격을 충족하고 유사 실적도 확인했습니다. 재무 탭에 신용등급을 넣으면 기업 신용도 항목에 내세울 근거가 생깁니다.',
    tags: ['AI 챗봇·상담'],
    isNew: true,
    core: '민원 유형 자동 분류와 답변 생성',
    purpose: '시민이 홈페이지와 메신저로 넣는 민원을 자동으로 분류하고, 자주 묻는 민원은 바로 답해 담당 공무원의 반복 응대를 줄입니다.',
    scope: ['민원 유형 자동 분류 모델 구축', '근거 문서를 붙인 답변 생성', '기존 민원 시스템(새올)과 연계', '6개월 시범 운영과 유지관리'],
    skills: ['AI 상담·질의응답 시스템 구축 경험', '공공기관 개인정보 보호 기준 준수', '민원 데이터 정제와 학습'],
    record: ['AI 기반 상담·질의응답 시스템 구축', '충족'],
    match: { task: '민원 유형 자동 분류와 답변 생성', result: '대응 확인', evidence: '2025 국민건강보험공단 지능형 상담 시스템 구축 (4.1억 원)', strength: '공공 기록' },
    linkTask: { result: '대응 확인', evidence: '2024 서울시 AI 민원 상담 챗봇 고도화에서 기존 민원 시스템 연계를 맡았습니다.', strength: '공공 기록' },
    // 정정공고(001차): 사업예산과 입찰 마감이 바뀌었다
    order: '001',
    corrections: [{ date: '2026-10-20', order: '001', changes: [{ field: '사업예산', before: '3.0억 원', after: '3.2억 원' }, { field: '입찰 마감', before: '10월 24일', after: '10월 26일' }] }],
    history: [
      { date: '2026-10-19', text: '입찰공고 게시' },
      { date: '2026-10-20', text: '정정공고(001차) · 사업예산이 3.0억 원에서 3.2억 원으로, 입찰 마감이 10월 24일에서 10월 26일로 바뀌었습니다' },
    ],
  }),
  make({
    id: 'n2',
    no: 'R26BK01738215',
    recordIds: ['klri-search', 'moj-qa'],
    omit: ['sme', 'sanction'],
    title: '서울시 업무 지침 문장 검색 서비스 구축',
    summary: '직원이 업무 지침과 내부 규정을 문장으로 물어 찾을 수 있게 검색 서비스를 만드는 사업입니다.',
    keywords: ['업무 지침과 내부 규정', '검색 서비스'],
    agency: '서울특별시',
    budget: 980_000_000,
    stage: '사전규격',
    posted: '2026-10-20',
    deadline: '2026-10-24',
    status: 'active',
    reason: '참여 자격 충족 · 문서 검색 구축 경험',
    why: '한국법제연구원 문서 검색과 법무부 법령 질의응답을 만들어 본 경험이 그대로 쓰입니다. 아직 사전규격이라 본공고 전에 준비할 시간이 있습니다.',
    pitch: '해 본 문서 검색 실적이 그대로 쓰입니다',
    fix: '사전규격 단계입니다. 본공고가 나오기 전에 제안 준비를 시작할 수 있습니다.',
    tags: ['문서 인식·검색'],
    isNew: true,
    period: '계약일로부터 10개월',
    core: '자연어 질의 기반 지침 검색',
    purpose: '업무 지침과 내부 규정을 낱말이 아니라 문장으로 물어도 찾을 수 있게 검색 서비스를 만듭니다. 직원이 "출장비는 어떤 기준으로 정산하나"처럼 물으면 관련 조항을 근거와 함께 보여 주는 것이 목표입니다.',
    record: ['문서 검색·질의응답 시스템 구축', '충족'],
    match: { task: '자연어 질의 기반 지침 검색', result: '대응 확인', evidence: '2024 한국법제연구원 공공 문서 지능형 검색 구축 (5.6억 원)', strength: '공공 기록' },
    linkTask: { result: '대응 확인', evidence: '2023 법무부 법령 질의응답 서비스에서 기존 문서 시스템과 연계했습니다.', strength: '공공 기록' },
  }),
  make({
    id: 'n3',
    no: 'R26BK01729904',
    recordIds: ['nhis-consultation', 'seoul-chatbot'],
    extra: [directProd],
    title: '사회보장 상담 데이터 기반 AI 질의응답 서비스 구축',
    summary: '복지 상담 기록을 학습해 국민 질문에 답하는 질의응답 서비스를 만드는 사업입니다.',
    keywords: ['복지 상담 기록', '질의응답 서비스'],
    agency: '한국사회보장정보원',
    budget: 1_450_000_000,
    stage: '본공고',
    posted: '2026-10-15',
    deadline: '2026-11-02',
    status: 'active',
    reason: '참여 자격 충족 · 공공 상담 구축 경험',
    why: '국민건강보험공단·서울시의 상담 시스템 구축 경험을 활용할 수 있습니다. 참여 자격도 충족합니다.',
    pitch: '공공 상담 시스템을 두 번 만들어 봤습니다',
    fix: '참여 자격을 충족하고 유사 실적도 확인했습니다. 투입 인력 이력을 올리면 사업 관리·투입 인력 항목에 내세울 근거가 생깁니다.',
    tags: ['AI 챗봇·상담'],
    period: '계약일로부터 12개월',
    core: '상담 데이터 정제와 질의응답 모델 구축',
    purpose: '복지 상담사가 쌓아 온 상담 기록을 정제해, 국민이 복지 제도를 물으면 자격 조건과 신청 방법을 바로 답하는 서비스를 만듭니다. 상담 대기 시간을 줄이고 상담사는 어려운 상담에 집중하게 하는 것이 목표입니다.',
    record: ['AI 기반 상담·질의응답 시스템 구축', '충족'],
    match: { task: '상담 데이터 정제와 질의응답 모델 구축', result: '대응 확인', evidence: '2025 국민건강보험공단 지능형 상담 시스템 구축 외 1건', strength: '공공 기록' },
    linkTask: { result: '대응 확인', evidence: '2025 국민건강보험공단 지능형 상담 시스템에서 기존 상담 시스템과 연계했습니다.', strength: '공공 기록' },
    // 입찰참가등록 마감을 공고에서 찾지 못한 예: 자격 기준일을 입찰 마감으로 잠정 적용한다
    noRegistration: true,
  }),
  make({
    id: 'n4',
    no: 'R26BK01731157',
    region: '경기',
    recordIds: ['klri-search'],
    omit: ['sanction'],
    title: '경기도 AI 민원서류 자동 분류 시스템 구축',
    summary: '접수된 민원서류를 읽어 담당 부서로 자동 배정하는 시스템을 만드는 사업입니다.',
    keywords: ['민원서류', '자동 배정'],
    agency: '경기도',
    budget: 620_000_000,
    stage: '본공고',
    posted: '2026-10-16',
    deadline: '2026-10-30',
    status: 'no',
    reason: '경기도 소재 업체만 참여할 수 있습니다',
    why: '경기도에 본점이 있는 업체만 참여할 수 있어서, 서울에 있는 포티투마루는 참여할 수 없습니다.',
    pitch: '경기도 업체만 참여할 수 있습니다',
    fix: '지역 제한은 회사가 보완할 수 없는 조건입니다.',
    tags: ['문서 인식·검색'],
    core: '민원서류 문서 인식과 부서 자동 분류',
    purpose: '시민이 내는 민원서류를 스캔하면 글자를 읽어 서류 종류를 알아내고, 담당 부서로 자동으로 넘깁니다. 지금은 직원이 서류를 하나씩 읽고 나누고 있어 처리까지 하루 이상 걸리는 일을 줄입니다.',
    record: ['문서 인식·분류 시스템 구축', '충족'],
    match: { task: '민원서류 문서 인식과 부서 자동 분류', result: '대응 확인', evidence: '2024 한국법제연구원 공공 문서 지능형 검색 구축 (5.6억 원)', strength: '공공 기록' },
    extra: [
      {
        name: '경기도 소재 업체',
        state: '미충족',
        evidence: '본사 소재지가 서울입니다.',
        source: SRC_G2B,
        clause: '입찰 공고일 전일 기준 경기도에 법인 등기부상 본점을 둔 자',
      },
    ],
  }),
  make({
    id: 'n5',
    no: 'R26BK01733480',
    recordIds: ['nia-data'],
    omit: ['sanction'],
    title: 'AI 학습데이터 품질 관리 플랫폼 구축',
    summary: '공공 AI 학습데이터의 오류를 찾아 고치는 품질 관리 플랫폼을 만드는 사업입니다.',
    keywords: ['AI 학습데이터', '품질 관리 플랫폼'],
    agency: '한국지능정보사회진흥원',
    budget: 2_100_000_000,
    stage: '사전규격',
    posted: '2026-10-17',
    deadline: '2026-10-27',
    status: 'conditional',
    reason: '자격 충족 · 품질 관리 실적 근거 보완 필요',
    why: '학습데이터 구축 사업에 참여한 경험이 있어 참여 자격을 충족합니다. 품질 관리 과업을 확인할 추가 실적과 기술 자료가 필요합니다.',
    pitch: '참여 경험은 있습니다. 품질 관리 실적은 보강 필요',
    fix: '공동수급에서 맡은 범위와 품질 관리 경험을 확인할 실적증명서·기술 자료를 등록하면 근거를 보완할 수 있습니다.',
    tags: ['데이터 구축·라벨링'],
    period: '계약일로부터 9개월',
    core: '학습데이터 오류 탐지와 품질 지표 관리',
    purpose: '공공 AI 학습데이터에 섞인 잘못된 라벨과 중복을 자동으로 찾아내고, 데이터마다 품질 점수를 매겨 관리하는 플랫폼을 만듭니다. 기관들이 구축한 학습데이터를 믿고 다시 쓸 수 있게 하는 것이 목표입니다.',
    record: ['데이터 구축·플랫폼 개발', '충족'],
    match: { task: '학습데이터 오류 탐지와 품질 지표 관리', result: '일부 대응', evidence: '2023 한국지능정보사회진흥원 학습데이터 구축 사업 참여 (공동수급)', strength: '공공 기록' },
  }),
  make({
    id: 'n6',
    no: 'R26BK01739022',
    recordIds: ['nhis-consultation', 'seoul-chatbot'],
    title: '공공 고객센터 음성봇 전환 사업',
    summary: '고객센터 전화 상담 일부를 음성 인식 챗봇으로 바꾸는 사업입니다.',
    keywords: ['전화 상담', '음성 인식 챗봇'],
    agency: '국민건강보험공단',
    budget: 1_800_000_000,
    stage: '사전규격',
    posted: '2026-10-20',
    deadline: '2026-10-29',
    status: 'check',
    reason: 'ISMS 인증 보유 여부가 확인되지 않았습니다',
    why: '하는 일이 회사의 상담 챗봇 경험과 잘 맞습니다. ISMS 인증이 있는지만 알려주시면 참여 자격을 확인합니다.',
    pitch: '상담 챗봇 경험이 맞습니다. ISMS만 확인',
    fix: 'ISMS 인증 보유 여부를 알려주시면 참여 자격을 확인합니다.',
    tags: ['AI 챗봇·상담'],
    isNew: true,
    core: '음성 인식 기반 상담 자동화',
    purpose: '고객센터로 걸려 오는 전화를 음성봇이 먼저 받아 자주 묻는 문의는 바로 답하고, 어려운 문의만 상담사에게 넘깁니다. 상담 연결 대기 시간을 줄이고 야간에도 응대할 수 있게 합니다.',
    record: ['AI 기반 상담·질의응답 시스템 구축', '충족'],
    match: { task: '음성 인식 기반 상담 자동화', result: '일부 대응', evidence: '텍스트 상담 실적은 있지만 음성 인식 실적은 확인되지 않습니다.', strength: '공공 기록' },
    extra: [ismsQual],
    pending: 'isms',
    resolved: {
      yes: { status: 'conditional', reason: '답변 기준 자격 충족 · 음성 인식 실적 근거 보완 필요', why: 'ISMS 인증을 보유했다고 답해 주셨습니다. 참여 자격은 충족하지만 인증서 확인과 음성 인식 실적 근거 보완이 필요합니다.' },
      no: { status: 'no', reason: 'ISMS 인증이 없어 참여 자격을 충족하지 못합니다', why: 'ISMS 인증이 있어야 참여할 수 있는 공고라 이번에는 참여할 수 없습니다.' },
    },
  }),
  make({
    id: 'n7',
    no: 'R26BK01727316',
    recordIds: ['moj-qa', 'klri-search'],
    omit: ['sme'],
    title: '대전시 행정문서 요약 AI 시범 도입',
    summary: '공무원이 받는 긴 보고서를 한 쪽으로 요약해 주는 AI를 시범 도입하는 사업입니다.',
    keywords: ['긴 보고서', '요약해 주는 AI'],
    agency: '대전광역시',
    budget: 240_000_000,
    stage: '본공고',
    posted: '2026-10-14',
    deadline: '2026-10-25',
    status: 'check',
    reason: '소기업만 참여할 수 있는데, 기업 구분이 확인되지 않았습니다',
    why: '문서 검색·법령 질의응답 경험이 이 요약 사업과 잘 맞습니다. 소기업만 참여할 수 있어 기업 구분 확인이 필요합니다.',
    pitch: '문서 요약 경험이 맞습니다. 소기업 여부만 확인',
    fix: '중소기업 확인서상 기업 구분을 알려주시면 참여 자격을 확인합니다.',
    tags: ['문서 인식·검색'],
    joint: '단독 참여만 허용',
    period: '계약일로부터 5개월',
    core: '행정문서 요약 모델 적용',
    purpose: '보고서와 공문처럼 긴 행정문서를 AI가 몇 줄로 요약해, 결재권자가 핵심만 빨리 보게 합니다. 일부 부서에서 먼저 시범으로 써 보고 효과를 재어 전 부서로 넓힐지 정합니다.',
    record: ['문서 요약·검색 시스템 구축', '충족'],
    match: { task: '행정문서 요약 모델 적용', result: '대응 확인', evidence: '2023 법무부 법령 질의응답 서비스 시범 구축 (1.8억 원)', strength: '공공 기록' },
    linkTask: { result: '일부 대응', evidence: '2024 한국법제연구원 문서 검색 구축에서 기존 문서 관리 시스템과 연계했습니다.', strength: '공공 기록' },
    extra: [
      {
        name: '소기업',
        state: '정보 부족',
        evidence: '제출한 중소기업 확인서에서 소기업·중기업 구분은 아직 확인하지 못했습니다.',
        source: '회사 제출 확인서 · 기업 구분 확인 필요',
        clause: '「중소기업기본법 시행령」 제8조에 따른 소기업으로서 중소기업 확인서로 이를 증명할 수 있는 자',
        pending: 'small',
      },
    ],
    pending: 'small',
    resolved: {
      yes: { status: 'active', reason: '답변 기준 자격 충족 · 증빙 확인 필요', why: '소기업이라고 답해 주셨습니다. 답변 기준으로 참여 자격을 충족하며, 소기업 확인서 확인이 필요합니다.' },
      no: { status: 'no', reason: '소기업만 참여할 수 있어 참여 자격을 충족하지 못합니다', why: '소기업만 참여할 수 있는 공고라 중기업인 포티투마루는 참여할 수 없습니다.' },
    },
  }),
  make({
    id: 'n8',
    no: 'R26BK01725671',
    noRegistration: true,
    recordIds: ['nhis-consultation', 'seoul-chatbot'],
    omit: ['sme'],
    title: '대국민 교육 질의응답 지식베이스 구축',
    summary: '교육 정책 문의에 답할 수 있도록 질문과 답변 지식베이스를 만드는 사업입니다.',
    keywords: ['교육 정책 문의', '지식베이스'],
    agency: '한국교육학술정보원',
    budget: 750_000_000,
    stage: '본공고',
    posted: '2026-10-13',
    deadline: '2026-11-05',
    status: 'check',
    reason: '상담 분야 실적이 "교육 분야 실적"으로 인정되는지 발주기관 확인 필요',
    why: '국민건강보험공단·서울시 상담 실적을 ‘교육 분야 실적’으로 인정하는지 발주기관 확인이 필요합니다.',
    pitch: '상담 실적이 교육 분야로 인정되는지 확인 필요',
    fix: '실적 요건의 "교육 분야"에 공공 상담 지식베이스 실적이 포함되는지 공고에 정의되어 있지 않습니다. 발주기관(한국교육학술정보원 사업 담당)에 실적 인정 여부를 확인해야 합니다.',
    tags: ['AI 챗봇·상담'],
    core: '질의응답 지식베이스 설계와 구축',
    purpose: '교육 정책과 제도에 대해 국민이 자주 묻는 질문과 공식 답변을 모아, 검색하고 다시 쓸 수 있는 지식베이스로 만듭니다. 상담 채널마다 답이 달라지는 문제를 줄이는 것이 목표입니다.',
    record: ['AI 기반 상담·질의응답 시스템 구축', '충족'],
    match: { task: '질의응답 지식베이스 설계와 구축', result: '대응 확인', evidence: '2025 국민건강보험공단 지능형 상담 시스템 구축 외 1건', strength: '공공 기록' },
    linkTask: { result: '일부 대응', evidence: '2024 서울시 민원 상담 챗봇 고도화에서 기존 상담 지식 데이터를 옮겨 연계했습니다.', strength: '공공 기록' },
    extra: [
      {
        name: '최근 3년 교육 분야 지식베이스 구축 실적',
        state: '확인 필요',
        evidence: '국민건강보험공단·서울시 상담 실적이 있지만, "교육 분야"의 범위가 공고에 정의되어 있지 않아 인정 여부를 판단할 수 없습니다.',
        source: '나라장터 계약 이력',
        clause: '공고일 기준 최근 3년 이내 교육 분야 지식베이스 또는 질의응답 시스템 구축 실적이 1건 이상인 자',
      },
    ],
  }),
  make({
    id: 'n9',
    no: 'R26BK01722948',
    recordIds: ['nia-data'],
    extra: [directProd],
    title: '도시 교통 디지털 트윈 플랫폼 구축',
    summary: '교통량과 신호 데이터를 가상 도시에 옮겨 혼잡을 미리 시험해 보는 플랫폼을 만드는 사업입니다.',
    keywords: ['교통량과 신호 데이터', '가상 도시'],
    agency: '국토교통부',
    budget: 2_500_000_000,
    stage: '본공고',
    posted: '2026-10-12',
    deadline: '2026-11-10',
    status: 'conditional',
    reason: '필수자격 충족 · 디지털 트윈 실적이 없어 수행 근거 보완 필요',
    why: '참여 자격은 충족하지만 디지털 트윈을 직접 만든 실적은 아직 없습니다. 관심 분야로 고르셔서 보여 드립니다.',
    pitch: '자격은 됩니다. 디지털 트윈 실적은 아직 없습니다',
    fix: '디지털 트윈 관련 기술 자료(특허, 제품 소개, 실증 결과)를 등록하면 근거를 보완할 수 있습니다. 핵심 과업과 관련된 실적을 확인할 근거가 필요합니다.',
    tags: ['GIS·디지털 트윈'],
    period: '계약일로부터 14개월',
    core: '교통 데이터 기반 3차원 가상 도시 구성',
    purpose: '교통량과 신호 데이터를 3차원 가상 도시에 옮겨, 도로를 바꾸거나 신호를 조정하기 전에 혼잡이 어떻게 달라질지 미리 시험합니다. 실제 공사 전에 정책 효과를 확인하는 도구를 만드는 사업입니다.',
    record: ['데이터 플랫폼 구축', '충족'],
    match: { task: '교통 데이터 기반 3차원 가상 도시 구성', result: '불일치', evidence: '디지털 트윈 구축 실적이 확인되지 않습니다.', strength: '자료 없음' },
  }),
  make({
    id: 'n10',
    no: 'R26BK01740113',
    recordIds: [],
    omit: ['sanction'],
    title: 'CCTV 영상 분석 AI 이상행동 탐지 실증',
    summary: '공공 CCTV 영상에서 쓰러짐, 배회 같은 이상행동을 찾아내는 AI를 현장에서 시험하는 사업입니다.',
    keywords: ['CCTV 영상', '이상행동'],
    agency: '행정안전부',
    budget: 1_100_000_000,
    stage: '사전규격',
    posted: '2026-10-21',
    deadline: '2026-10-31',
    status: 'check',
    reason: '영상 분석 수행 실적 확인 필요',
    why: '영상 분석 기술은 회사소개서에서 확인했지만, 참여 자격에 필요한 수행 실적은 아직 확인하지 못했습니다.',
    pitch: '영상 분석 기술은 있습니다. 수행 실적 확인 필요',
    fix: '영상 분석 수행 실적증명서를 등록할 수 있습니다. 등록한 자료의 내용과 인정 범위를 확인한 뒤 자격을 검토합니다.',
    tags: ['영상 분석'],
    isNew: true,
    period: '계약일로부터 7개월',
    core: '영상 기반 이상행동 탐지 모델 실증',
    purpose: 'CCTV 영상에서 쓰러짐, 배회, 싸움 같은 이상행동을 AI가 찾아 관제 요원에게 알리는 기술을 실제 현장에서 시험합니다. 관제 요원 한 명이 많은 화면을 지켜봐야 하는 부담을 덜어 줍니다.',
    record: ['영상 분석 시스템 구축', '정보 부족', '회사 소개서에 영상 분석 솔루션이 있지만 계약 기록은 없습니다. 실적증명서를 등록하면 확인할 수 있습니다.'],
    match: { task: '영상 기반 이상행동 탐지 모델 실증', result: '일부 대응', evidence: '회사 소개서의 영상 분석 솔루션 설명', strength: '회사 소개' },
  }),
  make({
    id: 'n11',
    no: 'R26BK01719835',
    region: '부산',
    // 취소된 공고 예시: 분석 결과는 무효(재분석 없음), 새 준비 · 저장을 막는다
    cancelled: { date: '2026-10-21', reason: '발주기관의 사업 계획이 바뀌어 공고를 취소했습니다.' },
    history: [
      { date: '2026-10-10', text: '입찰공고 게시' },
      { date: '2026-10-21', text: '공고 취소 · 발주기관 사업 계획 변경' },
    ],
    recordIds: ['nia-data'],
    title: '부산항 스마트 물류 데이터 연계 사업',
    summary: '항만 물류 데이터를 한곳에 모아 실시간으로 보여 주는 시스템을 만드는 사업입니다.',
    keywords: ['항만 물류 데이터', '실시간'],
    agency: '부산항만공사',
    budget: 870_000_000,
    stage: '본공고',
    posted: '2026-10-10',
    deadline: '2026-10-28',
    status: 'no',
    reason: '부산 소재 업체만 단독으로 참여할 수 있습니다',
    why: '부산에 본점이 있는 업체만 단독으로 참여할 수 있어서 참여할 수 없습니다.',
    pitch: '부산 업체만 단독으로 참여할 수 있습니다',
    fix: '지역 제한은 회사가 보완할 수 없는 조건입니다.',
    tags: ['데이터 구축·라벨링'],
    joint: '단독 참여만 허용',
    core: '항만 물류 데이터 통합',
    purpose: '항만 안의 선사, 터미널, 운송사가 따로 가진 물류 데이터를 한곳으로 이어, 화물이 지금 어디 있는지 한 화면에서 보이게 합니다. 대기 시간과 빈 차 운행을 줄이는 것이 목표입니다.',
    record: ['데이터 플랫폼 구축', '충족'],
    match: { task: '항만 물류 데이터 통합', result: '일부 대응', evidence: '2023 한국지능정보사회진흥원 학습데이터 구축 사업 참여 (공동수급)', strength: '공공 기록' },
    extra: [
      {
        name: '부산광역시 소재 업체',
        state: '미충족',
        evidence: '본사 소재지가 서울입니다.',
        source: SRC_G2B,
        clause: '입찰 공고일 전일 기준 부산광역시에 법인 등기부상 본점을 둔 자 (공동수급 불허)',
      },
    ],
  }),
  make({
    id: 'n12',
    no: 'R26BK01721460',
    recordIds: [],
    extra: [ictBiz],
    title: '청사 통합 네트워크 장비 교체',
    summary: '청사 네트워크 스위치와 무선 장비를 새것으로 바꾸고 설치하는 사업입니다.',
    keywords: ['네트워크 스위치', '무선 장비'],
    agency: '조달청',
    budget: 1_300_000_000,
    stage: '본공고',
    posted: '2026-10-11',
    deadline: '2026-10-27',
    status: 'no',
    reason: '정보통신공사업 등록이 필요하고, 핵심 과업이 장비 설치입니다',
    why: 'AI 개발이 아니라 네트워크 장비를 설치하는 사업이고, 정보통신공사업 등록도 필요합니다.',
    fix: 'AI·소프트웨어 개발이 아닌 장비 설치 중심 사업입니다.',
    tags: [],
    core: '네트워크 장비 납품과 설치',
    purpose: '정부 청사의 낡은 스위치와 라우터 등 네트워크 장비를 새것으로 바꾸고 설치까지 맡는 사업입니다. 소프트웨어 개발보다 장비 납품과 공사가 중심입니다.',
    record: ['네트워크 장비 설치', '미충족', '장비 설치 실적이 없습니다.'],
    match: { task: '네트워크 장비 납품과 설치', result: '불일치', evidence: '장비 납품·설치 실적이 없습니다.', strength: '자료 없음' },
  }),
  make({
    id: 'n13',
    no: 'R26BK01718027',
    recordIds: [],
    omit: ['sme'],
    title: '공공 웹사이트 웹 접근성 개선',
    summary: '기관 홈페이지를 장애인도 쓸 수 있게 화면과 코드를 고치는 사업입니다.',
    keywords: ['홈페이지', '장애인'],
    agency: '한국문화정보원',
    budget: 190_000_000,
    stage: '본공고',
    posted: '2026-10-09',
    deadline: '2026-10-23',
    status: 'no',
    reason: '웹 접근성 품질인증 실적이 필요하고, AI와 관련 없는 과업입니다',
    why: '웹 접근성을 고치는 사업이라 회사가 하는 일과 다르고, 관련 품질인증 실적도 필요합니다.',
    fix: '핵심 과업이 회사의 사업 분야와 다릅니다.',
    tags: [],
    core: '웹 접근성 진단과 개선',
    purpose: '공공 웹사이트를 장애인과 고령자도 쓸 수 있도록 웹 접근성 기준에 맞춰 진단하고 고칩니다. 화면 읽기 프로그램으로 읽히지 않는 부분과 키보드로 움직일 수 없는 부분을 찾아 바로잡습니다.',
    record: ['웹 접근성 품질인증 획득', '미충족', '유사 실적이 없습니다.'],
    match: { task: '웹 접근성 진단과 개선', result: '불일치', evidence: '유사 실적이 없습니다.', strength: '자료 없음' },
  }),
  make({
    id: 'n14',
    no: 'R26BK01734796',
    recordIds: [],
    extra: [defense, securityCheck],
    title: '국방 지능형 영상 표적 식별 체계 개발',
    summary: '군 감시 영상에서 표적을 자동으로 찾는 체계를 개발하는 사업입니다.',
    keywords: ['감시 영상', '표적'],
    agency: '방위사업청',
    budget: 4_200_000_000,
    stage: '사전규격',
    posted: '2026-10-18',
    deadline: '2026-10-30',
    status: 'no',
    reason: '방산업체 지정과 보안 측정 통과가 필요합니다',
    why: '방산업체로 지정된 회사만 참여할 수 있어서 이번 공고 기간 안에는 준비하기 어렵습니다.',
    fix: '방산업체 지정은 공고 기간 안에 보완하기 어렵습니다.',
    tags: ['영상 분석'],
    core: '감시 영상 표적 자동 식별',
    purpose: '감시 영상에서 차량, 함정 같은 표적을 AI가 자동으로 찾아 구분하는 국방 체계를 개발합니다. 방산업체 지정과 보안측정 같은 국방 분야 자격이 필요한 사업입니다.',
    record: ['국방 영상 분석 체계 개발', '미충족', '관련 계약 실적이 없습니다.'],
    match: { task: '감시 영상 표적 자동 식별', result: '불일치', evidence: '국방 분야 실적이 없습니다.', strength: '자료 없음' },
  }),
  make({
    id: 'n15',
    no: 'R26BK01745502',
    // 마감 미확정 예시(API 7.1 UNKNOWN · DEADLINE_UNDETERMINED): 공고문과 제안요청서의 입찰 마감이 다르고 정정 공고가 없다
    deadline: null,
    deadlineIssue: {
      candidates: [
        { date: '2026-11-06', where: '입찰공고문 2쪽 · 입찰서 제출 마감' },
        { date: '2026-11-09', where: '제안요청서 5쪽 · 제안서 제출 마감' },
      ],
    },
    // 볼 수 없는 근거 예시(API 3.12 BLOCKED): 실적 조건의 원문은 사용이 제한돼 인용문 · 위치를 숨긴다. 판정(충족)은 그대로
    evidenceAccess: { '최근 5년 문서 검색 시스템 구축 실적': 'BLOCKED' },
    recordIds: ['klri-search'],
    title: '기록물 자동 분류 · 검색 시스템 구축',
    summary: '공공 기록물을 읽어 분류하고 문장으로 찾을 수 있게 하는 시스템을 만드는 사업입니다.',
    keywords: ['공공 기록물', '문장으로 찾을'],
    agency: '행정안전부 국가기록원',
    budget: 640_000_000,
    stage: '본공고',
    posted: '2026-10-20',
    status: 'conditional',
    reason: '참여 자격 충족 · 기록물 분류 실적 보완 필요',
    why: '한국법제연구원 문서 검색을 만든 경험이 검색 과업에 쓰입니다. 기록물 분류는 직접 해 본 기록이 아직 없습니다.',
    pitch: '문서 검색 실적이 검색 과업에 쓰입니다',
    fix: '기록물 분류 · 메타데이터 작업 실적증명서가 있으면 등록할 수 있습니다.',
    tags: ['문서 인식·검색'],
    isNew: true,
    period: '계약일로부터 9개월',
    core: '기록물 자동 분류와 의미 검색',
    purpose: '각 기관이 넘긴 공공 기록물을 AI가 읽어 기록물 분류 기준에 맞춰 분류하고, 낱말이 아니라 문장으로 물어도 찾을 수 있게 합니다. 기록연구사가 손으로 하던 분류 시간을 줄이는 것이 목표입니다.',
    record: ['문서 검색 시스템 구축', '충족'],
    match: { task: '기록물 자동 분류와 의미 검색', result: '일부 대응', evidence: '2024 한국법제연구원 공공 문서 지능형 검색 구축', strength: '공공 기록' },
  }),
  make({
    id: 'n16',
    no: 'R26BK01746118',
    // 공고 원문에서 참가 조건 · 핵심 과업을 찾지 못한 예시(BE3 FE-02 · FE-03): 스캔 이미지로만 올라온 공고문.
    // 조건 0건을 '충족'으로 보이지 않고(확인 필요), 과업 0건은 회사 자료가 아니라 공고 원문 확인으로 안내한다. 그룹은 ④ 정보 보완 필요
    noConditions: true,
    noTasks: true,
    recordIds: [],
    title: '지능형 민원 접수 창구 구축',
    summary: '민원 창구에서 받은 서류를 읽어 접수를 돕는 시스템을 만드는 사업입니다.',
    keywords: ['민원 창구', '접수'],
    agency: '경기도 수원시',
    budget: 360_000_000,
    stage: '본공고',
    posted: '2026-10-19',
    deadline: '2026-11-03',
    status: 'check',
    reason: '공고에서 참가 조건과 핵심 과업을 찾지 못했습니다',
    why: '공고문이 스캔 이미지로만 올라와 참가 조건과 핵심 과업을 읽지 못했습니다. 공고 원문을 직접 확인해야 합니다.',
    pitch: '공고 원문에서 조건과 과업을 확인해야 합니다',
    fix: '공고 원문에서 참가 조건과 과업 내용을 확인할 수 있습니다.',
    tags: ['문서 인식·검색'],
    isNew: true,
    core: '민원 서류 접수 지원',
    purpose: '민원 창구에서 받은 서류를 읽어 필요한 항목을 채우고 담당 부서로 넘기는 일을 돕습니다. 공고문이 스캔 이미지로만 올라와 자세한 과업 내용은 원문에서 확인해야 합니다.',
    scope: [],
    skills: ['공공기관 보안·개인정보 기준 준수'],
    record: ['민원 서류 접수 시스템 구축', '정보 부족'],
    match: { task: '민원 서류 접수 지원', result: '판단 불가', evidence: '공고에서 과업을 찾지 못했습니다.', strength: '자료 없음' },
  }),
  make({
    id: 'n17',
    no: 'R26BK01747320',
    // 참가 조건 0건이 정상으로 확인된 예시(10-29 BE3 회신): 서버가 자격 검토를 마쳤다고 알려 주면 조건이 없어도 '충족'이다.
    // n16(조건을 못 찾음 · 원문 확인 필요)과 견준다
    noConditions: true,
    conditionsVerifiedNone: true,
    recordIds: ['seoul-chatbot'],
    title: '구정 소식 안내 챗봇 시범 운영',
    summary: '구 누리집의 소식과 행사 안내를 묻고 답하는 챗봇을 석 달 동안 시범 운영하는 사업입니다.',
    keywords: ['소식과 행사 안내', '챗봇'],
    agency: '서울특별시 마포구',
    budget: 48_000_000,
    stage: '본공고',
    posted: '2026-10-20',
    deadline: '2026-11-05',
    status: 'active',
    reason: '참가 조건이 없는 공고 · 유사 실적 1건',
    why: '서울시 민원 상담 챗봇을 고도화해 본 경험이 그대로 쓰입니다. 공고에 따로 정한 참가 조건은 없습니다.',
    pitch: '챗봇 운영 경험이 맞습니다',
    fix: '참가 조건이 없어 바로 참여 준비를 시작할 수 있습니다.',
    tags: ['AI 챗봇·상담'],
    isNew: true,
    period: '계약일로부터 3개월',
    core: '구정 소식 질의응답 챗봇 운영',
    record: ['상담 챗봇 구축', '충족'],
    match: { task: '구정 소식 질의응답 챗봇 운영', result: '대응 확인', evidence: '', strength: '공공 기록' },
    linkTask: { result: '대응 확인', evidence: '2024 서울특별시 AI 민원 상담 챗봇 고도화', strength: '공공 기록' },
  }),
  // ③ 자격 확인 필요 예시를 늘린다(10-29): 과업은 높음, 자격 하나만 아직 모른다.
  // 회사 정보 질문(ISMS · 소기업)으로 풀리는 공고라 질문 수는 그대로이고, 답하면 판정되는 공고 수만 늘어난다
  make({
    id: 'n18',
    no: 'R26BK01748105',
    recordIds: ['nhis-consultation', 'seoul-chatbot'],
    title: '복지 급여 문의 AI 상담 서비스 구축',
    summary: '기초연금 · 주거급여 같은 복지 급여 문의에 답하는 AI 상담 서비스를 만드는 사업입니다.',
    keywords: ['복지 급여 문의', 'AI 상담 서비스'],
    agency: '한국사회보장정보원',
    budget: 920_000_000,
    stage: '본공고',
    posted: '2026-10-21',
    deadline: '2026-11-10',
    status: 'check',
    reason: 'ISMS 인증 보유 여부가 확인되지 않았습니다',
    why: '건보공단 · 서울시 상담 실적이 이 상담 사업과 그대로 맞습니다. 개인정보를 다루는 사업이라 ISMS 인증 확인이 필요합니다.',
    pitch: '공공 상담 실적이 맞습니다. ISMS만 확인',
    fix: 'ISMS 인증 보유 여부를 알려주시면 참여 자격을 확인합니다.',
    tags: ['AI 챗봇·상담'],
    isNew: true,
    core: '복지 급여 문의 응대 AI 상담',
    purpose: '복지 급여마다 다른 신청 조건과 서류를 묻는 문의에 AI가 먼저 답하고, 개인 상황 판단이 필요한 문의만 상담사에게 넘깁니다. 개인정보를 다루므로 정보보호 인증을 갖춘 업체만 참여할 수 있습니다.',
    record: ['AI 기반 상담·질의응답 시스템 구축', '충족'],
    match: { task: '복지 급여 문의 응대 AI 상담', result: '대응 확인', evidence: '', strength: '공공 기록' },
    linkTask: { result: '일부 대응', evidence: '2024 서울시 민원 상담 챗봇 고도화에서 기존 상담 시스템과 연계했습니다.', strength: '공공 기록' },
    extra: [ismsQual],
    pending: 'isms',
    resolved: {
      yes: { status: 'active', reason: '답변 기준 자격 충족 · 인증서 확인 필요', why: 'ISMS 인증을 보유했다고 답해 주셨습니다. 답변 기준으로 참여 자격을 충족하며, 인증서 확인이 필요합니다.' },
      no: { status: 'no', reason: 'ISMS 인증이 없어 참여 자격을 충족하지 못합니다', why: 'ISMS 인증이 있어야 참여할 수 있는 공고라 이번에는 참여할 수 없습니다.' },
    },
  }),
  make({
    id: 'n19',
    no: 'R26BK01748392',
    // 원천에 참가 지역 조건이 없는 예시: 전국으로 바꾸지 않고 미확인으로 둔다
    region: null,
    recordIds: ['klri-search', 'moj-qa'],
    omit: ['sme'],
    title: '의회 회의록 검색 · 요약 시스템 구축',
    summary: '지난 회의록을 낱말과 뜻으로 찾고, 안건별로 요약해 보여 주는 시스템을 만드는 사업입니다.',
    keywords: ['회의록', '안건별로 요약'],
    agency: '세종특별자치시의회',
    budget: 210_000_000,
    stage: '본공고',
    posted: '2026-10-20',
    deadline: '2026-11-04',
    status: 'check',
    reason: '소기업만 참여할 수 있는데, 기업 구분이 확인되지 않았습니다',
    why: '한국법제연구원 문서 검색 · 법무부 질의응답 실적이 회의록 검색과 잘 맞습니다. 소기업만 참여할 수 있어 기업 구분 확인이 필요합니다.',
    pitch: '문서 검색 실적이 맞습니다. 소기업 여부만 확인',
    fix: '중소기업 확인서상 기업 구분을 알려주시면 참여 자격을 확인합니다.',
    tags: ['문서 인식·검색'],
    joint: '단독 참여만 허용',
    period: '계약일로부터 6개월',
    core: '회의록 의미 검색과 안건 요약',
    purpose: '의원과 직원이 지난 회의에서 어떤 말이 오갔는지 빨리 찾도록, 회의록을 뜻으로 검색하고 안건마다 요약을 붙입니다.',
    record: ['문서 검색 시스템 구축', '충족'],
    match: { task: '회의록 의미 검색과 안건 요약', result: '대응 확인', evidence: '', strength: '공공 기록' },
    linkTask: { result: '일부 대응', evidence: '2024 한국법제연구원 문서 검색 구축에서 기존 문서 관리 시스템과 연계했습니다.', strength: '공공 기록' },
    extra: [{
      name: '소기업',
      state: '정보 부족',
      evidence: '제출한 중소기업 확인서에서 소기업·중기업 구분은 아직 확인하지 못했습니다.',
      source: '회사 제출 확인서 · 기업 구분 확인 필요',
      clause: '「중소기업기본법 시행령」 제8조에 따른 소기업으로서 중소기업 확인서로 이를 증명할 수 있는 자',
      pending: 'small',
    }],
    pending: 'small',
    resolved: {
      yes: { status: 'active', reason: '답변 기준 자격 충족 · 증빙 확인 필요', why: '소기업이라고 답해 주셨습니다. 답변 기준으로 참여 자격을 충족하며, 소기업 확인서 확인이 필요합니다.' },
      no: { status: 'no', reason: '소기업만 참여할 수 있어 참여 자격을 충족하지 못합니다', why: '소기업만 참여할 수 있는 공고라 중기업인 포티투마루는 참여할 수 없습니다.' },
    },
  }),
  make({
    id: 'n20',
    no: 'R26BK01748857',
    // AI 분류 전인 예시: 'SW·AI 사업만'을 켜도 빼지 않는다(범위 밖으로 단정하지 않음)
    unclassified: true,
    recordIds: ['nhis-consultation', 'seoul-chatbot'],
    title: '공공 의료기관 진료 안내 챗봇 구축',
    summary: '진료 예약 · 검사 준비 · 병원 이용 문의에 답하는 안내 챗봇을 만드는 사업입니다.',
    keywords: ['진료 예약', '안내 챗봇'],
    agency: '국립중앙의료원',
    budget: 380_000_000,
    stage: '사전규격',
    posted: '2026-10-21',
    deadline: '2026-11-12',
    status: 'check',
    reason: 'ISMS 인증 보유 여부가 확인되지 않았습니다',
    why: '건보공단 지능형 상담 실적이 진료 안내 챗봇과 잘 맞습니다. 환자 정보를 다루는 사업이라 ISMS 인증 확인이 필요합니다.',
    pitch: '상담 챗봇 실적이 맞습니다. ISMS만 확인',
    fix: 'ISMS 인증 보유 여부를 알려주시면 참여 자격을 확인합니다.',
    tags: ['AI 챗봇·상담'],
    core: '진료 안내 질의응답 챗봇',
    purpose: '환자와 보호자가 자주 묻는 예약 · 검사 준비 · 주차 같은 질문에 챗봇이 답해, 안내 데스크와 전화 문의를 줄입니다.',
    record: ['AI 기반 상담·질의응답 시스템 구축', '충족'],
    match: { task: '진료 안내 질의응답 챗봇', result: '대응 확인', evidence: '', strength: '공공 기록' },
    linkTask: { result: '일부 대응', evidence: '2025 국민건강보험공단 지능형 상담 시스템 구축에서 기존 상담 시스템과 연계했습니다.', strength: '공공 기록' },
    extra: [ismsQual],
    pending: 'isms',
    resolved: {
      yes: { status: 'active', reason: '답변 기준 자격 충족 · 인증서 확인 필요', why: 'ISMS 인증을 보유했다고 답해 주셨습니다. 답변 기준으로 참여 자격을 충족하며, 인증서 확인이 필요합니다.' },
      no: { status: 'no', reason: 'ISMS 인증이 없어 참여 자격을 충족하지 못합니다', why: 'ISMS 인증이 있어야 참여할 수 있는 공고라 이번에는 참여할 수 없습니다.' },
    },
  }),
]

/** 회사 정보가 모자라 판정을 기다리는 질문. 답하면 관련 공고가 한꺼번에 판정된다 */
// yesNo: 있다 · 없다로 답하는 질문. 홈 질문판은 답 단추를 O · X로 줄인다(답한 뒤에는 label 문장을 보여 준다)
export const QUESTIONS: { id: TaskId; question: string; why: string; yesNo?: boolean; options: { value: 'yes' | 'no'; label: string }[] }[] = [
  {
    id: 'registration',
    question: '나라장터에 경쟁입찰참가자격이 등록되어 있습니까?',
    yesNo: true,
    why: '회사 정보에서 등록 여부를 확인하지 못했습니다. 알고 계신 내용만 알려 주시면 됩니다.',
    options: [{ value: 'yes', label: '등록되어 있습니다' }, { value: 'no', label: '아직 등록 전입니다' }],
  },
  {
    id: 'software',
    question: '소프트웨어사업자 업종코드 1468로 등록되어 있습니까?',
    yesNo: true,
    why: '이 공고에 필요한 업종입니다. 등록 자료가 있다면 함께 확인할 수 있습니다.',
    options: [{ value: 'yes', label: '등록되어 있습니다' }, { value: 'no', label: '아직 등록 전입니다' }],
  },
  {
    id: 'isms',
    question: '정보보호 관리체계(ISMS) 인증을 보유하고 있습니까?',
    yesNo: true,
    why: '개인정보를 다루는 공고의 참여 자격에 필요한 인증입니다. 공개 자료에서는 찾지 못했습니다.',
    options: [
      { value: 'yes', label: '보유하고 있습니다' },
      { value: 'no', label: '없습니다' },
    ],
  },
  {
    id: 'small',
    question: '중소기업 확인서에 적힌 기업 구분은 무엇입니까?',
    why: '소기업만 참여할 수 있는 공고가 있습니다. 공개 자료에는 중소기업 여부만 나와 있습니다.',
    options: [
      { value: 'yes', label: '소기업' },
      { value: 'no', label: '중기업' },
    ],
  },
]

/**
 * 비슷한 기업이 보고 있는 공고 (회사 정보가 적을 때의 초기 추천).
 * 유사 기업의 정의와 데이터 확보 방식은 팀에서 논의 중이라, 자격은 판정하지 않고 보여 준다.
 */
export const SIMILAR: { id: string; title: string; summary: string; agency: string; budget: number; stage: Stage; deadline: string; saved: number }[] = [
  { id: 's1', title: '지역 관광 안내 AI 챗봇 구축', summary: '관광객 질문에 여러 언어로 답하는 안내 챗봇을 만드는 사업입니다.', agency: '강원관광재단', budget: 280_000_000, stage: '본공고', deadline: '2026-10-31', saved: 14 },
  { id: 's2', title: '공공 계약서 자동 검토 AI 시범 사업', summary: '기관이 맺는 계약서의 위험 조항을 AI가 찾아 표시해 주는 사업입니다.', agency: '조달청', budget: 560_000_000, stage: '사전규격', deadline: '2026-10-28', saved: 9 },
  { id: 's3', title: '보건소 상담 기록 요약 서비스 개발', summary: '보건소 상담 기록을 요약해 다음 상담 때 바로 볼 수 있게 하는 사업입니다.', agency: '서울특별시', budget: 410_000_000, stage: '본공고', deadline: '2026-11-07', saved: 7 },
  { id: 's4', title: '시립도서관 AI 도서 안내 챗봇 구축', summary: '이용자 질문에 맞춰 책과 프로그램을 안내하는 챗봇을 만드는 사업입니다.', agency: '부산광역시', budget: 190_000_000, stage: '본공고', deadline: '2026-11-05', saved: 6 },
]

/** 계약 이력에서 찾은 분야와, 실적은 없지만 관심으로 고를 수 있는 분야 */
export const RECORD_FIELDS = ['AI 챗봇·상담', '문서 인식·검색', '데이터 구축·라벨링']
/** 실적이 없어도 고를 수 있는 관심 분야. 코드표(data/businessFields.ts)에서 실적 분야를 뺀 나머지를 그룹별로 묶는다 */
export const INTEREST_GROUPS: { group: string; fields: string[] }[] = [...new Set(BUSINESS_FIELDS.map(f => f.group))]
  .map(group => ({ group, fields: BUSINESS_FIELDS.filter(f => f.group === group && !RECORD_FIELDS.includes(f.name)).map(f => f.name) }))
  .filter(g => g.fields.length > 0)
export const INTEREST_FIELDS = INTEREST_GROUPS.flatMap((g) => g.fields)
