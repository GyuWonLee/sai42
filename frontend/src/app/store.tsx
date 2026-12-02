import { createContext, useContext, useEffect, useMemo, useState, type Context, type ReactNode } from 'react'
import { DEFAULT_USER } from '../features/company/data/company'
import { DEMO_MODE } from '../shared/api/httpClient'
import { migrateFieldNames } from '../features/company/data/businessFields'
import { NOTICES, QUESTIONS, RECORD_FIELDS, type Notice, type TaskId } from '../features/notices/data/notices'
import { applyAnswers, applyInquiries, withoutCompanyEvidence } from '../features/notices/lib/noticeAnswers'
import type { Answer, Conversation, Message, Receipt, ReviewNote } from '../features/chat/model/conversation'
import type { CompanyLookup } from '../features/company/api/companyLookup'
import { dayIso } from '../features/notices/lib/noticeFormat'
import { LOCKED_TOAST, verificationOf, type Verification } from '../features/auth/lib/verification'
import { showToast } from '../shared/ui/Toast'
import { ApiError } from '../shared/api/httpClient'
import { hideNotice, isServerNoticeId, unhideNotice } from '../features/notices/api/hiddenNoticeApi'
import { showVerifyPrompt } from '../features/auth/lib/verificationPrompt'
import type { SignupConsentRecord } from '../features/auth/lib/signupConsent'
import { canStopPreparation, PREPARATION_REMAINS_TOAST, type ChecklistVerification, type CustomPrepItem } from '../features/preparation/lib/preparation'

/** 알림 메일 수신 동의(가입 때 선택 약관). 없으면 예전 계정이라 동의한 것으로 본다 */
type MailConsent = { agreed: boolean; at: string }
/** 회사 안의 역할: 관리자는 팀원 승인 · 초대를 할 수 있고, 멤버는 같은 화면을 보되 그 버튼이 없다. 없으면 관리자(처음 가입한 사람) */
export type Role = '관리자' | '멤버'
/**
 * verification: 확인 상태(없으면 확인됨). autoCheck: 가입 중 자동 확인이 실패한 이유(관리자 후보).
 * proof: 관리자 후보가 운영자 확인을 위해 낸 서류(원본은 확인이 끝나면 파기). consent: 가입 약관 동의 기록.
 * server: 실제 서버로 가입 · 로그인한 계정(새로고침하면 refresh 쿠키로 토큰을 다시 받는다). companyId: 서버의 기업 ID
 */
type User = typeof DEFAULT_USER & { description?: string; companyFacts?: CompanyLookup; consent?: SignupConsentRecord; example?: boolean; mailConsent?: MailConsent; role?: Role; verification?: Verification; autoCheck?: string; proof?: { documents: string[]; at: string }; server?: boolean; companyId?: string | null; lastCompanyId?: string }
type Memo = { who: string; text: string; at: string }

interface State {
  accounts: Record<string, Omit<State, 'accounts'>>
  user: User | null
  lastUser: User | null
  answers: Partial<Record<TaskId, Answer>>
  deferred: TaskId[]
  answerTexts: Partial<Record<TaskId, string>>
  /** AI 대화: 공고 대화는 공고 id 키로 하나씩, 일반 대화는 general… 키로 여러 개(lib/review의 Conversation) */
  conversations: Record<string, Conversation>
  reviewNotes: Record<string, ReviewNote[]>
  receipts: Record<string, Receipt>
  /** 스크랩(책갈피): 나중에 다시 볼 공고 */
  saved: string[]
  /** 저장한 날짜(공고 id → YYYY-MM-DD). 저장 목록에 보인다(API 7.3, 사람마다 따로) */
  savedAt: Record<string, string>
  /** 준비 중: '준비 시작하기'를 누른 공고. 준비 탭에서 체크리스트로 준비한다(스크랩과 따로) */
  preparing: string[]
  /** 제출 완료: 준비를 끝내고 낸 공고. 준비 탭의 '완료'에서 본다 */
  submitted: string[]
  /** 중단한 준비(API STOPPED): 체크 · 담당자는 남기고 준비 중에서 빠진다. 다시 시작해도 저절로 재개하지 않고 '재개'로만 돌아온다 */
  stopped: Record<string, { by: string; at: string }>
  /** 준비를 시작한 사람(공고 id → 이메일). 중단은 시작한 사람과 관리자만 할 수 있다 */
  startedBy: Record<string, string>
  /** 제출 항목 확인(원문과 대조, API 7.5). 항목 구성이 바뀌면 다시 확인해야 완료가 된다 */
  verifications: Record<string, ChecklistVerification>
  /** 공고 정정 뒤 다시 확인한 항목(공고 id → 항목 id, API 7.7 재확인) */
  reconfirmed: Record<string, string[]>
  /** 회사가 직접 추가한 준비 항목(공고 id → 항목) */
  customItems: Record<string, CustomPrepItem[]>
  /** 준비 항목에 연결한 자료함 자료(공고 id → 항목 id → 자료 id, API 보관 자료 수동 연결) */
  itemDocs: Record<string, Record<string, string[]>>
  /** 관심 없음으로 숨긴 공고와 고른 이유(다음 추천에 반영) */
  hidden: Record<string, string>
  /** 준비 체크리스트에서 회사가 체크한 항목(공고별) */
  checks: Record<string, string[]>
  fields: string[]
  /** 관심 분야 마지막 변경(서버 updatedAt · updatedBy). 서버 계정만 있다 */
  fieldsMeta?: { at: string; by: string | null } | null
  memos: Record<string, Memo[]>
  /** 회사 정보에서 회사가 직접 고친 값(항목 이름 → 고친 값). 원래 값은 공공 데이터에 그대로 남는다 */
  edits: Record<string, string>
  /**
   * 발주기관 문의(공고 id → 상태): 보냄 → 답을 받으면 '인정' 또는 '불인정'.
   * 답이 오면 '확인 필요'였던 자격이 충족/미충족으로 바뀌고 판정이 다시 난다
   */
  inquiries: Record<string, 'sent' | 'yes' | 'no'>
  /** 한 번이라도 열어 본 공고. 안 본 공고는 NEW와 굵은 제목으로 보이고, 공고 상세를 열면 여기에 들어간다(순서는 바뀌지 않는다) */
  seen: string[]
  /** 이미 판정한 공고. 한 번 판정하면 어느 화면에서든 결과를 바로 보여 주고 다시 판정하지 않는다(AI 비용) */
  judged: string[]
  /** 검색 탭의 검색 기록(AI 대화 목록과 따로 보여 준다). 최근 것이 앞, 같은 문장은 하나만 */
  searches: SearchRecord[]
  /** 준비 체크리스트 담당자(공고 id → 할 일 id → 팀원 이메일) */
  assignees: Record<string, Record<string, string>>
  /** 운영자 처리 결과(키 → 승인 · 반려 + 사유). 소속 확인(aff:…) · 관리자 이의제기(claim:…)가 남고, 설정 > 팀원이 소속 확인 결과를 읽는다 */
  reviews: Record<string, Review>
  /** 운영자로 로그인한 이메일(회사 로그인과 따로). 있을 때만 운영자 화면이 열린다 */
  operator: string | null
  lastReviewedId?: string
  /** 예시 데이터 판: 올리면 예전에 저장된 상태에도 새 예시(준비 중인 공고 등)를 한 번 채운다 */
  seed: number
}
type SearchRecord = { q: string; at: string }
// 같은 회사 팀원이 함께 쓰는 자료: 회사 정보 답변 · 준비 · 체크 · 메모 · 담당자 · 판정 기록 등. 나머지(공고 저장 · 본 공고 · 대화)는 사람마다 따로(API 7.3: 저장은 개인 단위)
const SHARED_KEYS = ['answers', 'deferred', 'answerTexts', 'reviewNotes', 'receipts', 'preparing', 'submitted', 'stopped', 'startedBy', 'verifications', 'reconfirmed', 'customItems', 'itemDocs', 'hidden', 'checks', 'fields', 'memos', 'edits', 'inquiries', 'assignees', 'judged'] as const satisfies readonly (keyof State)[]
type SharedKey = (typeof SHARED_KEYS)[number]
// 조회 전용(관리자 후보 · 승인 대기)일 때 막는 일: 저장 · 준비 · 회사 정보 입력 · AI 대화 · 메모 · 문의 · 담당자
const LOCKED_ACTIONS = ['updateCompany', 'rememberSearch', 'assign', 'answer', 'appendMessages', 'addReviewNote', 'recordReceipt', 'toggleSave', 'togglePrepare', 'stopPrepare', 'resumePrepare', 'verifyChecklist', 'reconfirmItem', 'addPrepItem', 'removePrepItem', 'linkDocument', 'submit', 'hide', 'toggleCheck', 'setFields', 'addMemo', 'editMemo', 'removeMemo', 'setInquiry'] as const
// 막힌 일을 창에 보여 줄 이름(관리자 후보에게 '○○은 회사 확인 뒤에 쓸 수 있습니다')
const LOCKED_ACTION_LABEL: Record<(typeof LOCKED_ACTIONS)[number] | 'editInfo', string> = {
  updateCompany: '회사 정보 입력', rememberSearch: '검색 기록 저장', assign: '담당자 지정', answer: '회사 정보 답하기', appendMessages: '사이42에게 묻기',
  addReviewNote: '추가 설명 남기기', recordReceipt: '접수 기록', toggleSave: '공고 저장', togglePrepare: '참여 준비', stopPrepare: '준비 중단', resumePrepare: '준비 재개',
  verifyChecklist: '원문 대조 확인', reconfirmItem: '항목 재확인', addPrepItem: '준비 항목 추가', removePrepItem: '준비 항목 삭제', linkDocument: '자료 연결',
  submit: '제출 완료 표시', hide: '관심 없음', toggleCheck: '준비 항목 체크', setFields: '관심 분야 설정', addMemo: '팀 메모', editMemo: '팀 메모 수정', removeMemo: '팀 메모 삭제', setInquiry: '기관 문의 결과 기록', editInfo: '회사 정보 수정',
}
// 운영자 처리 결과: 승인 · 반려 · 재제출 요청(API 6.17). 재제출 요청은 사유와 다시 낼 서류를 함께 남긴다. 이의제기는 인정 · 기각을 같은 값으로 남긴다
export type Review = { result: 'approved' | 'rejected' | 'resubmit'; at: string; reason?: string; documents?: string[] }

// 시연용 지난 대화: 예시 회사로 들어오면 묻기 패널 · 검색 탭의 '지난 대화'가 비어 있지 않게 몇 개를 넣어 둔다
const EXAMPLE_CONVERSATIONS: Record<string, Conversation> = {
  n1: { draft: '', lastMessageAt: `${dayIso(-1)}T16:20:00`, messages: [
    { role: 'user', text: '작년 서울시 챗봇 실적으로 유사 사업 실적 인정돼?' },
    { role: 'ai', text: '네. 공고는 최근 3년 내 공공 상담 챗봇 구축 실적을 요구하고, 2025 서울시 민원 챗봇 구축(4.1억 원)이 금액과 분야 모두 맞습니다.' },
    { role: 'user', text: '투입 인력 조건도 맞아?' },
    { role: 'ai', text: 'PM 1명(특급)과 개발 3명 이상이 조건입니다. 등록된 인력 기준으로 충족합니다.' },
  ] },
  n7: { draft: '', lastMessageAt: `${dayIso(-4)}T10:05:00`, messages: [
    { role: 'user', text: '협상 계약이면 기술 점수 비중이 얼마나 돼?' },
    { role: 'ai', text: '기술 90점 · 가격 10점입니다. 기술 평가에서 요약 품질 검증 방안 배점이 가장 큽니다(25점).' },
  ] },
  // 일반 대화는 여러 개(API 4.11): 최근 대화가 목록 맨 위
  general: { draft: '', lastMessageAt: `${dayIso(0)}T09:10:00`, messages: [
    { role: 'user', text: '이번 주에 마감되는 공고를 알려 주십시오' },
    { role: 'ai', text: '이번 주 마감은 2건입니다. 서울시 업무 지침 문장 검색 서비스 구축(D-3)와 대전시 행정문서 요약 AI 시범 도입(D-4)입니다.', references: [{ kind: 'notice', to: '/notices/n2', label: '서울시 업무 지침 문장 검색 서비스 구축' }, { kind: 'notice', to: '/notices/n7', label: '대전시 행정문서 요약 AI 시범 도입' }] },
  ] },
  'general:example-docs': { draft: '', lastMessageAt: `${dayIso(-2)}T14:30:00`, messages: [
    { role: 'user', text: '회사 정보에서 더 채우면 좋은 항목은 무엇입니까?' },
    { role: 'ai', text: '현재 확인하지 못한 회사 정보와 증빙은 회사 정보 화면에서 보완할 수 있습니다. 필요한 항목을 확인한 뒤 보유 자료를 등록하면 됩니다.', references: [{ kind: 'screen', to: '/company', label: '회사 정보' }, { kind: 'screen', to: '/documents', label: '자료함' }] },
  ] },
}
const EXAMPLE_SEARCHES: SearchRecord[] = [
  { q: '우리 회사가 낼 수 있는 챗봇 사업 중 마감이 일주일 넘게 남은 것', at: dayIso(-1) },
  { q: '10억 이상 데이터 사업 중에 참여할 수 있는 것', at: dayIso(-3) },
  { q: '사전규격 단계의 문서 검색 공고', at: dayIso(-6) },
]

const INITIAL: State = {
  accounts: {},
  user: null,
  lastUser: null,
  answers: {},
  deferred: [], answerTexts: {}, conversations: EXAMPLE_CONVERSATIONS, reviewNotes: {}, receipts: {}, searches: EXAMPLE_SEARCHES, assignees: {}, reviews: {}, operator: null, judged: [],
  // 시연용: 준비 중인 공고 넷(몇 가지는 체크해 둔다)과 스크랩만 해 둔 공고 셋
  saved: ['n1', 'n9', 'n10'],
  savedAt: { n1: dayIso(-6), n9: dayIso(-3), n10: dayIso(-1) },
  preparing: ['n1', 'n2', 'n7', 'n5'],
  submitted: ['n4'],
  // 시연용: 팀원이 중단해 둔 준비 하나(재개 버튼을 볼 수 있게)와 직접 추가한 항목 하나
  stopped: { n8: { by: '이영희', at: dayIso(-2) } },
  startedBy: {},
  verifications: {},
  reconfirmed: {},
  customItems: { n1: [{ id: 'u:발표 평가 자료', label: '발표 평가 자료(PT)', optional: false, by: '이영희' }] },
  itemDocs: {},
  hidden: {},
  checks: {
    n1: ['d:제안서와 요약서', 'd:가격 입찰서', 'd:경쟁입찰참가자격 등록증', 'd:중소기업 확인서', 'd:유사 사업 실적증명서', 'e:기업 신용도'],
    n2: ['d:경쟁입찰참가자격 등록증', 'd:유사 사업 실적증명서'],
    n7: ['d:제안서와 요약서', 'd:경쟁입찰참가자격 등록증'],
    n5: ['d:경쟁입찰참가자격 등록증'],
  },
  fields: [...RECORD_FIELDS, 'GIS·디지털 트윈', '영상 분석'],
  memos: { n1: [{ who: '이영희', text: '작년 서울시 챗봇 투입 인력 그대로 갈 수 있는지 확인 부탁드립니다.', at: '10월 21일 09:12' }] },
  edits: {},
  inquiries: {},
  // 시연용: 어제 이후 올라온 공고(isNew)만 아직 안 본 상태로 둔다
  // 시연용: 홈 추천 중 사회보장 질의응답(n3)과 고객센터 음성봇(n6)만 아직 안 읽은 상태. 스크랩 · 준비 · 제출한 공고는 모두 본 공고다
  seen: NOTICES.map((n) => n.id).filter((id) => id !== 'n3' && id !== 'n6'),
  seed: 10,
}

export const DEV_SCENES = ['first-visit', 'recommendations', 'review', 'documents', 'preparation', 'evidence-one', 'evidence-two', 'evidence-missing', 'evidence-joint', 'agency-review', 'narrow-interests', 'no-featured'] as const
function selectedScenario() {
  // ?dev= 시나리오는 시연 모드(npm run dev:demo)에서만
  if (!import.meta.env?.DEV || !DEMO_MODE) return null
  const requested = new URLSearchParams(location.search).get('dev')
  try {
    if (requested === 'off') sessionStorage.removeItem('sai42-wireframe2.active-scenario')
    // 'no-featured'(먼저 볼 공고 없음 시연)은 주소에 붙였을 때 그 화면에서만. 다른 시연처럼 남겨 두지 않는다(11-02: 남아서 먼저 볼 공고가 계속 안 떴음)
    else if (requested === 'no-featured') { if (sessionStorage.getItem('sai42-wireframe2.active-scenario') === 'no-featured') sessionStorage.removeItem('sai42-wireframe2.active-scenario'); return requested }
    else if (DEV_SCENES.some(scene => scene === requested)) sessionStorage.setItem('sai42-wireframe2.active-scenario', requested!)
    const stored = sessionStorage.getItem('sai42-wireframe2.active-scenario')
    return DEV_SCENES.some(scene => scene === stored) && stored !== 'no-featured' ? stored : null
  } catch { return DEV_SCENES.some(scene => scene === requested) ? requested : null }
}
export const devScene = selectedScenario()
const noFeaturedScene = (list: Notice[]) => devScene === 'no-featured' ? list.map(n => n.status === 'active' || n.status === 'conditional' ? { ...n, status: 'check' as const } : n) : list
// 시연 도구(예시 값 채우기 등): 개발 서버는 ?dev= 시나리오일 때, 공유용 한 파일(build:share)은 주소에 값을 붙일 수 없어서 늘 보인다
export const demoTools = DEMO_MODE && (import.meta.env?.DEV ? !!devScene : true)
const isolated = DEV_SCENES.some(scene => scene === devScene)
// 서버 모드는 저장 칸을 따로 쓴다(시연 계정 · 시연 진행 상태가 서버 화면에 섞이지 않게, 11-06)
const KEY = isolated ? `sai42-wireframe2.review.${devScene}` : DEMO_MODE ? 'sai42-wireframe2' : 'sai42-wireframe2.server'

// 저장소가 막힌 환경(사생활 보호 창 등)에서도 화면은 그대로 동작해야 한다
function load(): State {
  try {
    const raw = localStorage.getItem(KEY)
    if (!raw) return isolated ? { ...INITIAL, user: devScene === 'first-visit' ? null : DEFAULT_USER, saved: [], preparing: devScene === 'preparation' ? ['n5'] : [], submitted: [], checks: {}, memos: {}, ...(devScene === 'narrow-interests' ? { fields: ['문서 인식·검색'] } : {}) } : INITIAL
    const parsed = JSON.parse(raw) as Partial<State>
    const stored = { ...INITIAL, ...parsed } as State
    // 예전 제안 코드표로 저장한 관심 분야는 코드표 v1 이름으로 옮긴다(계정별 기록도 같이)
    stored.fields = migrateFieldNames(stored.fields)
    stored.accounts = Object.fromEntries(Object.entries(stored.accounts).map(([email, account]) => [email, { ...account, fields: migrateFieldNames(account.fields ?? []) }]))
    // 예시 판이 바뀌었으면 저장한 공고와 체크를 새 예시로 한 번 채운다(로그인·답변 등은 그대로)
    if (parsed.seed !== INITIAL.seed)
      return {
        ...stored,
        // 기존 작업과 신규/분리 시나리오에는 예시 진행 상태를 끼워 넣지 않는다.
        saved: parsed.saved ?? stored.saved,
        preparing: parsed.preparing ?? stored.preparing,
        submitted: parsed.submitted ?? stored.submitted,
        checks: parsed.checks ?? stored.checks,
        // 예전엔 팀원마다 준비 자료를 따로 비워 두었다. 그때 빈 채로 남은 예시 회사 계정에는 시연용 진행 상태를 다시 채운다
        ...(!isolated && stored.user?.example !== false && !parsed.preparing?.length && !parsed.saved?.length ? { saved: INITIAL.saved, preparing: INITIAL.preparing, submitted: INITIAL.submitted, checks: INITIAL.checks, memos: INITIAL.memos } : {}),
        // 지난 대화가 비어 있는 예시 계정에는 시연용 대화를 넣는다
        ...(stored.user?.example !== false && !parsed.searches?.length && !Object.keys(parsed.conversations ?? {}).length ? { conversations: EXAMPLE_CONVERSATIONS, searches: EXAMPLE_SEARCHES } : {}),
        seen: parsed.seen ?? (isolated || stored.user?.example === false ? [] : INITIAL.seen),
        seed: INITIAL.seed,
      }
    return stored
  } catch {
    return INITIAL
  }
}

interface Store extends State {
  notices: Notice[]
  login: (user?: Partial<User>) => void
  logout: () => void
  updateCompany: (patch: { company: string; description: string }) => void
  /** 관리자 후보가 운영자 확인용 서류를 낸다(조회 전용이어도 이것만은 할 수 있다) */
  submitProof: (documents: string[]) => void
  /** 알림 메일 수신 동의를 바꾸고 바꾼 날짜를 남긴다 */
  setMailConsent: (agreed: boolean) => void
  /** 검색 탭 대화 기록: 맡긴 문장을 맨 앞에 남긴다(같은 문장은 앞으로 옮김, 최근 30개) / 지운다 */
  rememberSearch: (q: string) => void
  forgetSearch: (q: string) => void
  /** 체크리스트 할 일의 담당자를 정한다(null이면 담당자 없음) */
  assign: (noticeId: string, itemId: string, email: string | null) => void
  /** 운영자 확인: 서류를 확인하거나 반려한다(null이면 처리 전으로 되돌림) */
  review: (key: string, result: Review['result'] | null, reason?: string, documents?: string[]) => void
  /** 운영자 로그인 · 로그아웃(null) */
  setOperator: (email: string | null) => void
  answer: (id: TaskId, value: Answer | 'unknown' | null, text?: string) => void
  appendMessages: (scope: string, messages: Message[]) => void
  setDraft: (scope: string, draft: string) => void
  addReviewNote: (noticeId: string, text: string) => void
  recordReceipt: (noticeId: string, receipt: Receipt | null) => void
  /** 저장 · 해제(사람마다 따로). 준비 중인 공고를 해제하면 준비는 그대로라고 알려 준다 */
  toggleSave: (id: string) => void
  /** 준비 시작(저장 안 한 공고는 함께 저장). 중단한 준비는 저절로 재개하지 않는다 */
  togglePrepare: (id: string) => void
  /** 준비 중단(시작한 사람 · 관리자만) · 재개. 재개하면 원문 대조를 다시 받는다 */
  stopPrepare: (id: string) => void
  resumePrepare: (id: string) => void
  /** 제출 항목 확인: 원문과 대조했다고(또는 필수 제출 항목이 없다고) 남긴다. key는 그때의 항목 구성 */
  verifyChecklist: (noticeId: string, key: string, noRequired: boolean) => void
  /** 정정으로 바뀐 항목을 다시 확인했다고 남긴다 */
  reconfirmItem: (noticeId: string, itemId: string) => void
  /** 준비 항목 직접 추가 · 삭제(직접 추가한 항목만) */
  addPrepItem: (noticeId: string, label: string, optional: boolean) => void
  removePrepItem: (noticeId: string, itemId: string) => void
  /** 준비 항목에 자료함 자료를 연결(on) · 해제 */
  linkDocument: (noticeId: string, itemId: string, documentId: string, on: boolean) => void
  /** 자료를 지우면 모든 준비 항목에서 연결을 뗀다 */
  forgetDocument: (documentId: string) => void
  /** on이면 제출 완료로 옮기고(준비 중에서 빠짐), 아니면 다시 준비 중으로 */
  submit: (id: string, on: boolean) => void
  hide: (id: string, reason: string | null) => void
  /** 서버에서 받은 숨긴 공고 ID를 그대로 넣는다(서버 계정, 11-06) */
  loadHidden: (ids: string[]) => void
  toggleCheck: (noticeId: string, itemId: string) => void
  setFields: (fields: string[]) => void
  /** 서버에서 받은 관심 분야를 그대로 넣는다(조회 전용 계정도 막지 않는다. 바꾸는 일이 아니라 받아 오는 일이라서) */
  loadFields: (fields: string[], meta: { at: string; by: string | null } | null) => void
  addMemo: (noticeId: string, text: string) => void
  /** 시연 메모 고치기 · 지우기(11-10). 서버 공고는 API 6.x 메모 PATCH · DELETE */
  editMemo: (noticeId: string, index: number, text: string) => void
  removeMemo: (noticeId: string, index: number) => void
  /** value가 null이면 고친 값을 지우고 공공 데이터 값으로 되돌린다 */
  editInfo: (key: string, value: string | null) => void
  /** 공고를 열어 봤다고 표시한다 */
  markSeen: (id: string) => void
  /** 판정을 본 공고로 남긴다(홈 · 검색에서 자동으로 판정했거나, 전체 공고에서 '자격 확인'을 누른 것) */
  markJudged: (ids: string[]) => void
  /** 문의 상태를 바꾼다(null이면 처음으로) */
  setInquiry: (id: string, v: 'sent' | 'yes' | 'no' | null) => void
}

// 방금 처음 열어 본 공고(한 번 꺼내 읽으면 비운다). 홈 카드 목록이 '안 읽음 → 읽음' 전환에 쓴다
let justOpened: string | null = null
export const takeJustOpened = () => {
  const v = justOpened
  justOpened = null
  return v
}

// Keep the context identity stable while Vite replaces consumers and providers.
const Ctx: Context<Store | null> = import.meta.hot?.data.storeContext ?? createContext<Store | null>(null)
if (import.meta.hot) import.meta.hot.data.storeContext = Ctx

export function StoreProvider({ children }: { children: ReactNode }) {
  const [state, setState] = useState<State>(load)

  // 입력 한 글자마다 전체 상태를 저장하지 않게, 잠깐 멈췄을 때 한 번 쓴다. 새로 고치거나 창을 닫을 때는 바로 쓴다
  useEffect(() => {
    const save = () => {
      try {
        localStorage.setItem(KEY, JSON.stringify(state))
      } catch {
        /* 저장하지 못해도 이번 화면에서는 그대로 쓴다 */
      }
    }
    const timer = window.setTimeout(save, 400)
    window.addEventListener('pagehide', save)
    return () => {
      window.clearTimeout(timer)
      window.removeEventListener('pagehide', save)
    }
  }, [state])

  // 판정한 공고 목록은 회사 답변 · 문의 답 · 회사 종류가 바뀔 때만 다시 만든다(다른 값이 바뀔 때마다 다시 계산하지 않게)
  const example = state.user?.example
  const server = state.user?.server
  const notices = useMemo(
    // 서버 회원(11-06): 시연 공고를 쓰지 않는다. 공고 · 추천 API를 붙이기 전까지 공고를 쓰는 화면은 빈 칸 + '연결 전' 표시(NotConnected)
    // 시연 'no-featured'(11-02): 자격이 된 공고를 모두 '확인 필요'로 바꿔 먼저 볼 공고가 하나도 없는 홈을 본다(개발 서버 ?dev=no-featured에서만)
    () => (server ? [] : noFeaturedScene(applyInquiries(applyAnswers(example === false ? withoutCompanyEvidence(NOTICES) : NOTICES, state.answers), state.inquiries))),
    [server, example, state.answers, state.inquiries],
  )

  const store = useMemo<Store>(() => {
    const base: Store = {
      ...state,
      // 판정 기준은 하나: 자격 · 과업에서 계산한 추천 그룹. 예전 상태값(status)도 그룹에서 다시 만들어 화면마다 결론이 같게 한다
      notices,
      login: (user) => setState((s) => {
        const previous = s.user ?? s.lastUser
        const key = (profile: User) => `${profile.bizNo}:${profile.id}:${profile.example === false ? 'new' : 'example'}`
        const matches = (profile: User | null) => profile?.id === (user?.id ?? DEFAULT_USER.id) && (!user?.bizNo || profile.bizNo === user.bizNo) && (user?.example === undefined || profile.example === user.example)
        const sameAccount = matches(previous)
        const savedAccount = Object.values(s.accounts).find(account => matches(account.user))
        const next = { ...(sameAccount ? previous : savedAccount?.user ?? DEFAULT_USER), ...user } as User
        if (sameAccount) return { ...s, user: next, lastUser: next }
        const { accounts: cached, ...current } = s
        const accounts = { ...cached, ...(previous ? { [key(previous)]: { ...current, user: previous } } : {}) }
        // 같은 회사의 다른 팀원으로 바꾸면 회사가 함께 쓰는 자료는 그대로 이어받고, 개인 것(본 공고 · 대화)만 따로 둔다
        const sameCompany = !!previous && previous.bizNo === next.bizNo && (previous.example === false) === (next.example === false)
        const shared = sameCompany ? Object.fromEntries(SHARED_KEYS.map((k) => [k, s[k]])) as Pick<State, SharedKey> : {}
        if (savedAccount) return { ...INITIAL, ...savedAccount, ...shared, accounts, user: next, lastUser: next }
        // 새 회사는 빈 상태로, 예시 회사의 처음 들어온 팀원은 시연용 진행 상태(INITIAL)를 그대로 본다
        const fresh: Partial<State> = next.example === false ? { conversations: {}, searches: [], saved: [], savedAt: {}, preparing: [], submitted: [], stopped: {}, startedBy: {}, verifications: {}, reconfirmed: {}, customItems: {}, itemDocs: {}, checks: {}, fields: [], memos: {}, seen: [] } : {}
        return { ...INITIAL, accounts, user: next, lastUser: next, ...fresh, ...shared }
      }),
      logout: () => setState((s) => ({ ...s, user: null })),
      updateCompany: patch => setState(s => s.user ? { ...s, user: { ...s.user, ...patch }, lastUser: { ...s.user, ...patch } } : s),
      submitProof: documents => setState(s => {
        if (!s.user) return s
        const user = { ...s.user, proof: { documents, at: dayIso(0) } }
        return { ...s, user, lastUser: user }
      }),
      rememberSearch: q => setState(s => ({ ...s, searches: [{ q, at: dayIso(0) }, ...(s.searches ?? []).filter(r => r.q !== q)].slice(0, 30) })),
      forgetSearch: q => setState(s => ({ ...s, searches: (s.searches ?? []).filter(r => r.q !== q) })),
      assign: (noticeId, itemId, email) => setState(s => {
        const forNotice = { ...(s.assignees?.[noticeId] ?? {}) }
        if (email) forNotice[itemId] = email
        else delete forNotice[itemId]
        return { ...s, assignees: { ...(s.assignees ?? {}), [noticeId]: forNotice } }
      }),
      setOperator: email => setState(s => ({ ...s, operator: email })),
      review: (key, result, reason, documents) => setState(s => {
        const reviews = { ...(s.reviews ?? {}) }
        if (result) reviews[key] = { result, at: dayIso(0), ...(reason ? { reason } : {}), ...(documents?.length ? { documents } : {}) }
        else delete reviews[key]
        return { ...s, reviews }
      }),
      setMailConsent: agreed => setState(s => {
        if (!s.user) return s
        const user = { ...s.user, mailConsent: { agreed, at: dayIso(0) } }
        return { ...s, user, lastUser: user }
      }),
      answer: (id, value, text) =>
        setState((s) => {
          const answers = { ...s.answers }
          const answerTexts = { ...s.answerTexts }
          if (value === 'yes' || value === 'no') answers[id] = value
          else delete answers[id]
          if (value) answerTexts[id] = text ?? (value === 'unknown' ? '아직 확인하지 못했습니다' : QUESTIONS.find(q => q.id === id)?.options.find(o => o.value === value)?.label ?? value)
          else delete answerTexts[id]
          return { ...s, answers, answerTexts, deferred: value === 'unknown' ? [...new Set([...s.deferred, id])] : s.deferred.filter(x => x !== id) }
        }),
      // 대화는 지우지 않는다(API 6.14: MVP에는 삭제가 없다). 마지막 메시지 시각으로 최근 대화 순을 정한다(날짜는 시연용 오늘)
      appendMessages: (scope, messages) => setState(s => ({ ...s, conversations: { ...s.conversations, [scope]: { draft: '', lastMessageAt: `${dayIso(0)}T${new Date().toTimeString().slice(0, 8)}`, messages: [...(s.conversations[scope]?.messages ?? []), ...messages].slice(-100) } } })),
      setDraft: (scope, draft) => setState(s => ({ ...s, conversations: { ...s.conversations, [scope]: { ...s.conversations[scope], messages: s.conversations[scope]?.messages ?? [], draft } } })),
      addReviewNote: (noticeId, text) => setState(s => ({ ...s, reviewNotes: { ...s.reviewNotes, [noticeId]: [...(s.reviewNotes[noticeId] ?? []), { id: crypto.randomUUID(), text, at: new Date().toISOString() }] } })),
      recordReceipt: (noticeId, receipt) => setState(s => {
        const receipts = { ...s.receipts }
        if (receipt) receipts[noticeId] = receipt
        else delete receipts[noticeId]
        return { ...s, receipts, submitted: receipt ? [...new Set([...s.submitted, noticeId])] : s.submitted.filter(id => id !== noticeId), preparing: receipt ? s.preparing.filter(id => id !== noticeId) : [...new Set([...s.preparing, noticeId])] }
      }),
      toggleSave: (id) => {
        // 저장은 사람마다 따로라 해제해도 회사의 준비는 계속된다(API 경고 PREPARATION_REMAINS_ACTIVE)
        if (state.saved.includes(id) && state.preparing.includes(id)) showToast(PREPARATION_REMAINS_TOAST)
        setState((s) => {
          const savedAt = { ...(s.savedAt ?? {}) }
          if (s.saved.includes(id)) delete savedAt[id]
          else savedAt[id] = dayIso(0)
          return { ...s, saved: s.saved.includes(id) ? s.saved.filter((x) => x !== id) : [...s.saved, id], savedAt, seen: s.seen.includes(id) ? s.seen : [...s.seen, id] }
        })
      },
      togglePrepare: (id) => {
        // 중단한 준비는 다시 시작을 눌러도 그대로 둔다(API 7.4). 재개는 참여 준비의 '재개'로만
        if (state.stopped?.[id]) { showToast('중단한 준비입니다. 참여 준비의 중단 탭에서 재개할 수 있습니다'); return }
        setState((s) => {
          if (s.preparing.includes(id)) return { ...s, preparing: s.preparing.filter((x) => x !== id) }
          // 준비를 시작하면 시작한 사람을 남기고, 저장하지 않은 공고는 내 저장에도 넣는다(API 7.4)
          const saved = s.saved.includes(id)
          return { ...s, preparing: [...s.preparing, id], startedBy: { ...(s.startedBy ?? {}), [id]: s.user?.email ?? '' }, saved: saved ? s.saved : [...s.saved, id], savedAt: saved ? s.savedAt : { ...(s.savedAt ?? {}), [id]: dayIso(0) }, seen: s.seen.includes(id) ? s.seen : [...s.seen, id] }
        })
      },
      stopPrepare: (id) => {
        if (!canStopPreparation(state.user, state.startedBy?.[id])) { showToast('준비를 시작한 사람이나 관리자만 중단할 수 있습니다'); return }
        setState((s) => ({ ...s, preparing: s.preparing.filter((x) => x !== id), stopped: { ...(s.stopped ?? {}), [id]: { by: s.user?.name ?? '나', at: dayIso(0) } } }))
      },
      resumePrepare: (id) => setState((s) => {
        const stopped = { ...(s.stopped ?? {}) }
        delete stopped[id]
        // 재개하면 지금 공고 버전으로 제출 항목을 다시 확인한다(체크는 그대로)
        const verifications = { ...(s.verifications ?? {}) }
        delete verifications[id]
        return { ...s, stopped, verifications, preparing: [...new Set([...s.preparing, id])] }
      }),
      verifyChecklist: (noticeId, key, noRequired) => setState((s) => ({ ...s, verifications: { ...(s.verifications ?? {}), [noticeId]: { key, noRequired, at: dayIso(0), by: s.user?.name ?? '나' } } })),
      reconfirmItem: (noticeId, itemId) => setState((s) => ({ ...s, reconfirmed: { ...(s.reconfirmed ?? {}), [noticeId]: [...new Set([...(s.reconfirmed?.[noticeId] ?? []), itemId])] } })),
      addPrepItem: (noticeId, label, optional) => setState((s) => ({ ...s, customItems: { ...(s.customItems ?? {}), [noticeId]: [...(s.customItems?.[noticeId] ?? []), { id: `u:${crypto.randomUUID()}`, label, optional, by: s.user?.name ?? '나' }] } })),
      removePrepItem: (noticeId, itemId) => setState((s) => ({ ...s, customItems: { ...(s.customItems ?? {}), [noticeId]: (s.customItems?.[noticeId] ?? []).filter((item) => item.id !== itemId) }, checks: { ...s.checks, [noticeId]: (s.checks[noticeId] ?? []).filter((x) => x !== itemId) } })),
      linkDocument: (noticeId, itemId, documentId, on) => setState((s) => {
        const forNotice = { ...(s.itemDocs?.[noticeId] ?? {}) }
        const list = forNotice[itemId] ?? []
        forNotice[itemId] = on ? [...new Set([...list, documentId])] : list.filter((x) => x !== documentId)
        return { ...s, itemDocs: { ...(s.itemDocs ?? {}), [noticeId]: forNotice } }
      }),
      forgetDocument: (documentId) => setState((s) => ({ ...s, itemDocs: Object.fromEntries(Object.entries(s.itemDocs ?? {}).map(([noticeId, items]) => [noticeId, Object.fromEntries(Object.entries(items).map(([itemId, ids]) => [itemId, ids.filter((x) => x !== documentId)]))])) })),
      submit: (id, on) =>
        setState((s) => ({
          ...s,
          submitted: on ? [...new Set([...s.submitted, id])] : s.submitted.filter((x) => x !== id),
          preparing: on ? s.preparing.filter((x) => x !== id) : [...new Set([...s.preparing, id])],
        })),
      // reason이 null이면 다시 보이게, 문자열이면 숨긴다(빈 문자열은 이유를 아직 고르지 않음)
      hide: (id, reason) => {
        const apply = (r: string | null) => setState((s) => {
          const hidden = { ...s.hidden }
          if (r === null) delete hidden[id]
          else hidden[id] = r
          return { ...s, hidden }
        })
        const before = state.hidden[id] ?? null
        apply(reason)
        // 서버 계정의 서버 공고(11-06): 숨김 · 해제를 서버에 보낸다(BE2 /users/me/hidden-notices). 실패하면 화면을 되돌린다
        if (state.user?.server && isServerNoticeId(id)) {
          void (reason === null ? unhideNotice(id) : hideNotice(id)).catch((error: unknown) => {
            apply(before)
            showToast(error instanceof ApiError ? error.message : '숨김을 저장하지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')
          })
        }
      },
      // 서버 목록으로 바꾼다. 시연 공고(n + 숫자)를 이 브라우저에서 숨긴 것은 그대로 둔다
      loadHidden: (ids) =>
        setState((s) => ({ ...s, hidden: { ...Object.fromEntries(Object.entries(s.hidden).filter(([k]) => !isServerNoticeId(k))), ...Object.fromEntries(ids.map((k) => [k, ''])) } })),
      toggleCheck: (noticeId, itemId) =>
        setState((s) => {
          const list = s.checks[noticeId] ?? []
          return { ...s, checks: { ...s.checks, [noticeId]: list.includes(itemId) ? list.filter((x) => x !== itemId) : [...list, itemId] } }
        }),
      setFields: (fields) => setState((s) => ({ ...s, fields })),
      loadFields: (fields, fieldsMeta) => setState((s) => ({ ...s, fields, fieldsMeta })),
      addMemo: (noticeId, text) =>
        setState((s) => ({
          ...s,
          memos: { ...s.memos, [noticeId]: [...(s.memos[noticeId] ?? []), { who: s.user?.name ?? '나', text, at: '방금' }] },
        })),
      editMemo: (noticeId, index, text) =>
        setState((s) => ({ ...s, memos: { ...s.memos, [noticeId]: (s.memos[noticeId] ?? []).map((m, i) => i === index ? { ...m, text } : m) } })),
      removeMemo: (noticeId, index) =>
        setState((s) => ({ ...s, memos: { ...s.memos, [noticeId]: (s.memos[noticeId] ?? []).filter((_, i) => i !== index) } })),
      setInquiry: (id, v) =>
        setState((s) => {
          const inquiries = { ...s.inquiries }
          if (v === null) delete inquiries[id]
          else inquiries[id] = v
          return { ...s, inquiries }
        }),
      markSeen: (id) => setState((s) => {
        // 처음 열어 본 공고만 적어 둔다: 카드 목록으로 돌아오면 그 카드가 '안 읽음 → 읽음'으로 천천히 바뀐다
        if (!s.seen.includes(id)) justOpened = id
        return s.lastReviewedId === id && s.seen.includes(id) ? s : { ...s, lastReviewedId: id, seen: s.seen.includes(id) ? s.seen : [...s.seen, id] }
      }),
      markJudged: (ids) => setState((s) => {
        const judged = s.judged ?? []
        const added = ids.filter((id) => !judged.includes(id))
        return added.length ? { ...s, judged: [...judged, ...added] } : s
      }),
      editInfo: (key, value) =>
        setState((s) => {
          const edits = { ...s.edits }
          if (value === null) delete edits[key]
          else edits[key] = value
          return { ...s, edits }
        }),
    }
    // 조회 전용이면 회사 자료를 바꾸는 일은 하지 않고 이유를 알려 준다(어느 화면에서 눌러도 같다). 메일 알림 설정은 개인 것이라 그대로
    const status = verificationOf(state.user, state.reviews ?? {})
    if (status === 'verified') return base
    // 관리자 후보는 회사 확인을 권하는 창(얻는 것 · 처리 시간)을, 승인 대기는 관리자 승인을 기다린다는 알림을 띄운다
    const deny = (k?: (typeof LOCKED_ACTIONS)[number] | 'editInfo') => (status === 'candidate' ? showVerifyPrompt(k ? LOCKED_ACTION_LABEL[k] : '') : showToast(LOCKED_TOAST[status]))
    return {
      ...base,
      ...(Object.fromEntries(LOCKED_ACTIONS.map((k) => [k, () => deny(k)])) as unknown as Pick<Store, (typeof LOCKED_ACTIONS)[number]>),
      editInfo: (key, value) => (key === 'notifications' ? base.editInfo(key, value) : deny('editInfo')),
      // 관리자 후보는 사이42에게 묻기(AI 대화)를 쓸 수 있다(11-05 사용자 결정, 명세 표와 다름)
      ...(status === 'candidate' ? { appendMessages: base.appendMessages } : {}),
      // 연결 없음은 예전에 저장한 공고를 해제만 할 수 있다(새로 저장은 못 한다, 11-05 명세 표)
      ...(status === 'detached' ? { toggleSave: (id: string) => (state.saved.includes(id) ? base.toggleSave(id) : deny('toggleSave')) } : {}),
    }
  }, [state, notices])

  latestStore = store
  return <Ctx.Provider value={store}>{children}</Ctx.Provider>
}

// 시연 가짜 서버(dev:demo)가 예시 저장소를 읽고 바꾸는 통로(11-11). 화면은 이 값을 쓰지 않는다
let latestStore: Store | null = null
export const demoStoreSnapshot = () => latestStore

export function useStore() {
  const s = useContext(Ctx)
  if (!s) throw new Error('StoreProvider 밖에서 useStore를 썼습니다')
  return s
}
