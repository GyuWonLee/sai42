import { QUESTIONS, type Notice, type TaskId } from '../../notices/data/notices'
import type { EvidenceAccess } from '../../notices/lib/evidenceAccess'

export type Answer = 'yes' | 'no'
export type Answers = Partial<Record<TaskId, Answer>>
/** 근거(API 6.15 evidence): 공고 문서 이름 · 쪽 · 원문 인용. 공고 대화에서만 붙는다 */
export type Evidence = { document: string; page?: number; section?: string; quote?: string; access?: EvidenceAccess }
/**
 * 화면 이동 링크(API 6.15 references): 공고면 공고 상세, 화면이면 그 화면으로. 한 답변에 여러 개.
 * 공고 추천은 공고명(label) · 마감일(due, null은 미확정) · 추천 이유 한 줄(why) · 공고 ID(to 경로)를 받는다(BE 결정 11-03 C24-B)
 */
export type Reference = { kind: 'notice' | 'screen'; to: string; label: string; due?: string | null; why?: string }
/** 추가 정보 요청(API 6.15 info.requested): 어느 공고의 어떤 회사 정보가 왜 필요한지 */
export type InfoRequest = { noticeId: string; task: TaskId; reason: string }
/** source · link는 예전에 저장한 대화를 그대로 보여 주기 위해 남겨 둔다(새 답변은 evidence · references) */
export type Message = { id?: string; clientMessageId?: string | null; status?: string; role: 'user' | 'ai'; text: string; references?: Reference[]; evidence?: Evidence[]; info?: InfoRequest; search?: { query: string; conditions: string[]; total: number }; source?: string; link?: { to: string; label: string } }
/**
 * AI 대화(API 4.11): 공고 대화(NOTICE)는 공고마다 하나(키 = 공고 id), 일반 대화(GENERAL)는 여러 개(키 = general…).
 * 지우지 않는다(MVP에는 삭제 API가 없다). lastMessageAt으로 최근 대화 순으로 늘어놓는다
 */
export type Conversation = { messages: Message[]; draft: string; lastMessageAt?: string }
export const isGeneralKey = (key: string) => key === 'general' || key.startsWith('general:')
export const newGeneralKey = () => `general:${crypto.randomUUID()}`
/** 일반 대화 제목: 첫 질문을 줄여 쓴다(API는 서버가 제목을 붙인다) */
export const conversationTitle = (c: Conversation) => {
  const first = c.messages.find(m => m.role === 'user')?.text.trim() ?? ''
  return first ? (first.length > 28 ? `${first.slice(0, 28)}…` : first) : '새 대화'
}
/** '제안요청서 p.12 · Ⅲ. 입찰 참가자격' 같은 근거 글을 문서 · 쪽 · 위치로 나눈다. 쓸 수 없는 근거면 문서 이름도 쪽 · 위치 · 인용도 담지 않고 상태만 남긴다(API 3.12) */
export function evidenceOf(source: string, quote?: string, access: EvidenceAccess = 'AVAILABLE'): Evidence | undefined {
  if (!source.trim()) return undefined
  if (access !== 'AVAILABLE') return { document: '공고 원문', access }
  const [head, ...rest] = source.split(' · ')
  const page = head.match(/^(.*?)\s*p\.(\d+)$/)
  return { document: page ? page[1] : head, ...(page ? { page: Number(page[2]) } : {}), ...(rest.length ? { section: rest.join(' · ') } : {}), ...(quote ? { quote } : {}) }
}

/*
 * 추가 정보 요청에 답하는 방법(API 6.16). 예 · 아니오 · 모르겠어요 대신 네 가지로 답한다.
 * 직접 입력(값 고르기) · 문서 제출(자료함으로) · 해당 정보 없음(보유하지 않음 · 보유하지만 증빙 없음 · 잘 모름) · 나중에
 */
export type NotAvailableReason = 'CONFIRMED_NOT_HELD' | 'EVIDENCE_UNAVAILABLE' | 'UNKNOWN'
export type InfoReply =
  | { type: 'DIRECT_INPUT'; value: Answer; label: string }
  | { type: 'DOCUMENT' }
  | { type: 'NOT_AVAILABLE'; reason: NotAvailableReason }
  | { type: 'LATER' }
export const NOT_AVAILABLE_LABEL: Record<NotAvailableReason, string> = { CONFIRMED_NOT_HELD: '보유하지 않음', EVIDENCE_UNAVAILABLE: '보유하지만 증빙 없음', UNKNOWN: '잘 모름' }
export const EVIDENCE_UNAVAILABLE_TEXT = '보유하고 있지만 증빙이 없습니다'

type Question = (typeof QUESTIONS)[number]
/** '보유하지 않음' 확인 문장에 쓰는 항목 이름(API statementScope.field) */
export const INFO_SUBJECT: Record<TaskId, string> = { registration: '경쟁입찰참가자격 등록', software: '소프트웨어사업자 신고', isms: 'ISMS 인증', small: '기업 규모' }
/** 질문마다 고를 수 있는 답. 기업 규모는 두 값 모두 직접 입력이고 '보유하지 않음'이 없다 */
export function infoChoices(question: Question) {
  const size = question.id === 'small'
  return {
    direct: size ? question.options : question.options.filter(option => option.value === 'yes'),
    notAvailable: (size ? ['UNKNOWN'] : ['CONFIRMED_NOT_HELD', 'EVIDENCE_UNAVAILABLE', 'UNKNOWN']) as NotAvailableReason[],
  }
}

/**
 * 답이 회사 정보에 남기는 것. null이면 바꾸지 않는다(문서 제출은 자료함에서, 나중에는 입력 필요 유지).
 * 보유 · 미보유는 예전 answer() 그대로 판정을 바꾸고, 증빙 없음 · 잘 모름은 정보 부족으로 남긴다
 */
export function replyEffect(question: Question, reply: InfoReply): { value: Answer | 'unknown'; text: string } | null {
  if (reply.type === 'DIRECT_INPUT') return { value: reply.value, text: reply.label }
  if (reply.type !== 'NOT_AVAILABLE') return null
  if (reply.reason === 'CONFIRMED_NOT_HELD') return { value: 'no', text: question.options.find(option => option.value === 'no')?.label ?? '보유하지 않습니다' }
  if (reply.reason === 'EVIDENCE_UNAVAILABLE') return { value: 'unknown', text: EVIDENCE_UNAVAILABLE_TEXT }
  return { value: 'unknown', text: '아직 확인하지 못했습니다' }
}
/** 답을 고른 사람의 말(대화에 남는 문장) */
export function replyText(reply: InfoReply) {
  if (reply.type === 'DIRECT_INPUT') return reply.label
  if (reply.type === 'DOCUMENT') return '문서로 제출하겠습니다'
  if (reply.type === 'LATER') return '나중에 확인하겠습니다'
  return reply.reason === 'CONFIRMED_NOT_HELD' ? '보유하지 않습니다' : reply.reason === 'EVIDENCE_UNAVAILABLE' ? EVIDENCE_UNAVAILABLE_TEXT : '잘 모르겠습니다'
}
/** 사이42의 받음 확인. 자격 판정은 하지 않는다(판정은 분석 쪽이 다시 한다) */
export function replyAck(reply: InfoReply) {
  if (reply.type === 'DIRECT_INPUT') return '회사 정보에 저장했습니다. 관련 공고를 다시 검토하고, 증빙 확인은 별도로 남겨 두겠습니다.'
  if (reply.type === 'DOCUMENT') return '자료함에서 문서를 올리면 읽어 낸 값을 확인한 뒤 회사 정보에 반영합니다.'
  if (reply.type === 'LATER') return '바꾼 내용은 없습니다. 입력이 필요한 정보로 남겨 두겠습니다.'
  if (reply.reason === 'CONFIRMED_NOT_HELD') return '이 항목을 오늘 기준 보유하지 않음으로 저장했습니다. 회사 전체의 역량이 없다는 뜻으로 쓰지 않습니다.'
  if (reply.reason === 'EVIDENCE_UNAVAILABLE') return '보유 여부는 바꾸지 않고, 증빙을 낼 수 없다는 점만 남겼습니다.'
  return '저장하지 않고 정보 부족으로 남겨 두었습니다. 확인되면 언제든 답할 수 있습니다.'
}
export type ReviewNote = { id: string; text: string; at: string }
export type Receipt = { date: string; number: string; note: string }

export function nextQuestion(notice: Notice, answers: Answers, deferred: TaskId[] = []) {
  if (notice.status === 'no') return undefined
  const qual = notice.quals.find(qual => qual.pending && !answers[qual.pending] && !deferred.includes(qual.pending) && qual.state === '정보 부족')
  return QUESTIONS.find(question => question.id === qual?.pending)
}

// Only an explicit declaration changes a fact. Questions and uncertainty remain unknown.
export function parseDeclaration(text: string, task?: TaskId): Answer | 'unknown' | undefined {
  const value = text.trim().replace(/[.!。]+$/g, '')
  if (value.length > 100 || (task === 'small' && /인증|ISMS/i.test(value)) || (task === 'isms' && /소기업|중기업/.test(value))) return undefined
  if ((task === 'registration' || task === 'software') && /인증|ISMS|소기업|중기업/.test(value)) return undefined
  if (/모르|미확인|확인\s*(전|중|필요)|아직.*확인/.test(value)) return 'unknown'
  if (/[?？]|인가요|일까요|어떻게|무엇|뭐야|알려|설명|보여/.test(value)) return undefined
  if (task === 'registration' || task === 'software') {
    if (/^(아직\s*)?등록\s*(전이에요|전입니다|안 했어요|안 되어 있어요)$/.test(value)) return 'no'
    if (/^등록(되어|돼|이 되어)\s*(있어요|있습니다)$/.test(value)) return 'yes'
  }
  if (/^(아니요?|없어요|없습니다|미보유|보유하지 않아요|보유하지 않습니다|중기업이에요|중기업입니다)$/.test(value) || /^(ISMS\s*)?인증[은이을]?\s*(없어요|없습니다|미보유|보유하지 않아요|보유하지 않습니다)$/i.test(value) || /^소기업[은이]?\s*아니/.test(value)) return 'no'
  if (/^(네|예|있어요|있습니다|보유|보유하고 (있어요|있습니다)|소기업이에요|소기업입니다)$/.test(value) || /^(ISMS\s*)?인증[은이을]?\s*(보유|보유하고 (있어요|있습니다)|있어요|있습니다)$/i.test(value)) return 'yes'
  return undefined
}

export function navigationFor(text: string, noticeId?: string): string | undefined {
  if (/보여주지|열지|안\s*볼/.test(text) || !/보여|열어|이동|볼래|확인해/.test(text)) return undefined
  if (/자료함|서류함/.test(text)) return `/documents${noticeId ? `?notice=${noticeId}&from=review` : ''}`
  if (/저장한\s*공고|스크랩/.test(text)) return '/prepare?tab=scrap'
  if (/진행|참여\s*준비|지원\s*준비|준비\s*(현황|상황)|체크리스트/.test(text)) return `/prepare${noticeId ? `?notice=${noticeId}` : ''}`
  if (/회사\s*정보|마이페이지/.test(text)) return '/company'
  if (/전체\s*공고/.test(text)) return '/notices'
  // 메뉴 이름은 '맞춤 공고'. API 용어대로 '추천 공고'라고 물어도 같은 곳으로
  if (/(추천|맞춤)\s*공고/.test(text)) return '/home'
  // 공고 검색은 화면을 이동하지 않고 같은 채팅에서 결과를 보여 준다.
  return undefined
}

export function validateReceipt(receipt: Receipt, today: string) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(receipt.date) || !Number.isFinite(Date.parse(receipt.date)) || new Date(receipt.date).toISOString().slice(0, 10) !== receipt.date) return '실제 접수한 날짜를 입력해 주십시오.'
  if (receipt.date > today) return '접수일은 오늘 이후로 입력할 수 없습니다.'
  return ''
}
