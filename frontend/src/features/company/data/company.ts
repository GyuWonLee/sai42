// 시연용 예시 기업 정보. 실제 포티투마루의 계약·인증 내역이 아니다.
import type { Strength } from '../../notices/data/notices'
import { won } from '../../notices/lib/noticeFormat'

export const EXAMPLE = { company: '포티투마루', bizNo: '123-45-67890' }

/**
 * 시연용 회사 홈페이지 도메인(금융위 기업개황 → 없으면 나라장터 업체 정보의 홈페이지 주소에서 얻는다고 가정). 가입 중 자동 확인이 이메일 도메인과 맞춰 본다.
 * DART는 쓰지 않는다(10-28 BE1 실측: 금융위에 없고 DART에만 있는 홈페이지 0%)
 * hasAdmin: 이미 기업 관리자가 있는 회사 — 자동 확인을 통과해도 관리자 승인을 기다린다
 */
export const COMPANY_DOMAINS: Record<string, { domain: string; source: string; hasAdmin: boolean }> = {
  '1234567890': { domain: '42maru.ai', source: '금융위원회 기업기본정보', hasAdmin: true },
  '2148611234': { domain: 'hanbitdata.co.kr', source: '나라장터 조달업체 등록정보', hasAdmin: false },
  '3058124680': { domain: 'saebyeok.io', source: '금융위원회 기업기본정보', hasAdmin: false },
}
/** 시연용 새 회사(가입 화면 '예시 값 채우기'): 자동 확인을 통과해 바로 기업 관리자가 되는 경우 */
export const SIGNUP_EXAMPLE = { company: '새벽소프트', bizNo: '305-81-24680', name: '한지우', email: 'sample-ef5db0bd@example.invalid', description: '공공 민원 데이터 분석 AI' }

/** 시연용 비밀번호: 가입·로그인 화면의 '자동 채우기'가 넣는 예시 값(시연 전용) */
export const DEMO_PASSWORD = 'sai42-demo'

export const DEFAULT_USER = {
  name: '김싸피',
  id: 'ssafy.kim',
  email: 'sample-b063f5d2@example.invalid',
  company: EXAMPLE.company,
  bizNo: EXAMPLE.bizNo,
}

export type ContractId = 'nhis-consultation' | 'seoul-chatbot' | 'klri-search' | 'moj-qa' | 'nia-data'
export interface CompanyContract {
  id: ContractId; year: number; title: string; /** 홈 카드처럼 좁은 곳에 쓰는 짧은 이름 */ short: string; agency: string
  /** 전체 계약금. 공동수급이면 우리 몫이 아니다 */
  amount: number; field: string; strength: Strength; note?: string
  /**
   * 공동수급 실적의 우리 몫(BE1 수행 이력 shareRate 0~100 · 귀속 금액). null은 아직 모름(0%와 다르다).
   * 우리 몫이 확인된 금액만 우리 실적 금액으로 보이고, 전체 계약금을 우리 것처럼 보이지 않는다
   */
  share?: { rate: number | null; attributed: number | null }
  /** 사업 기간(API 6.9 startDate · endDate, 'YYYY-MM'까지만 씀)과 참여 형태(partyRole). year는 종료 연도와 같다(11-04) */
  start?: string; end?: string; role?: 'SOLE' | 'JOINT_LEAD' | 'JOINT_MEMBER' | 'SUBCONTRACT'
}
export const CONTRACTS: CompanyContract[] = [
  { id: 'nhis-consultation', year: 2025, title: '지능형 상담 시스템 구축', short: '건보공단 지능형 상담', agency: '국민건강보험공단', amount: 410_000_000, field: 'AI 챗봇·상담', strength: '공공 기록', start: '2025-02', end: '2025-09', role: 'SOLE' },
  { id: 'seoul-chatbot', year: 2024, title: 'AI 민원 상담 챗봇 고도화', short: '서울시 민원 상담 챗봇', agency: '서울특별시', amount: 320_000_000, field: 'AI 챗봇·상담', strength: '공공 기록', start: '2024-03', end: '2024-11', role: 'SOLE' },
  { id: 'klri-search', year: 2024, title: '공공 문서 지능형 검색 구축', short: '한국법제연구원 문서 검색', agency: '한국법제연구원', amount: 560_000_000, field: '문서 인식·검색', strength: '공공 기록', start: '2024-01', end: '2024-08', role: 'SOLE' },
  { id: 'moj-qa', year: 2023, title: '법령 질의응답 서비스 시범 구축', short: '법무부 법령 질의응답', agency: '법무부', amount: 180_000_000, field: '문서 인식·검색', strength: '공공 기록', start: '2023-05', end: '2023-10', role: 'SOLE' },
  { id: 'nia-data', year: 2023, title: '학습데이터 구축 사업', short: 'NIA 학습데이터 구축', agency: '한국지능정보사회진흥원', amount: 900_000_000, field: '데이터 구축·라벨링', strength: '공공 기록', note: '공동수급 대표사', share: { rate: 40, attributed: 360_000_000 }, start: '2023-04', end: '2023-12', role: 'JOINT_LEAD' },
]

/** 공고 검토에서 연결한 계약만 반환한다. 같은 분야라는 이유로 건수를 늘리지 않는다. */
export function contractsById(ids: readonly ContractId[]): CompanyContract[] {
  return [...new Set(ids)].flatMap(id => CONTRACTS.find(record => record.id === id) ?? [])
}
/** 실적 금액: 단독은 계약금 그대로, 공동수급은 우리 몫(모르면 '우리 몫 미확인')을 앞에 두고 전체 계약금은 작게 */
export function contractAmount(record: CompanyContract): { main: string; total?: string } {
  if (!record.share) return { main: won(record.amount) }
  const total = `전체 ${won(record.amount)}${record.share.rate !== null ? ` · 지분 ${record.share.rate}%` : ''}`
  return { main: record.share.attributed !== null ? `우리 몫 ${won(record.share.attributed)}` : '우리 몫 미확인', total }
}
export const contractLabel = (record: CompanyContract) => `${record.year}년 ${record.agency} · ${record.title}${record.note ? ` (${record.note})` : ''}`

/** 분야별로 공고 원문과 계약명에서 같이 찾는 낱말. 화면에서 양쪽의 같은 낱말을 함께 칠한다 */
const FIELD_WORDS: Record<string, string[]> = {
  'AI 챗봇·상담': ['상담'],
  '문서 인식·검색': ['검색', '질의응답'],
  '데이터 구축·라벨링': ['데이터'],
}

export const contractWordsFor = (tags: string[]) => tags.flatMap(t => FIELD_WORDS[t] ?? [])

/*
 * 회사 정보는 공공 API에서 자동으로 모은다. 값마다 어느 API에서 왔는지 함께 둔다.
 * 재무 정보는 공공 자료에서 가져오지 않고 회사가 직접 넣는다(입력 또는 재무제표를 올려 값 읽기).
 * DART는 쓰지 않는다(10-28 BE1 실측: 표본 기업의 DART 재무 조회 3~6%, 기본 정보는 금융위 기업개황과 같음)
 */
export const COLLECTED_AT = '10월 21일'

export const SOURCE = {
  nts: '국세청 사업자등록 상태',
  fsc: '금융위원회 기업기본정보',
  g2b: '나라장터 조달업체 등록정보',
  g2bDeal: '나라장터 계약·낙찰 정보',
  g2bBan: '나라장터 부정당업자 제재정보',
  nps: '국민연금 사업장 정보',
  kipris: 'KIPRIS 특허',
  ntis: 'NTIS 국가R&D 과제',
  user: '회사 제출 서류',
  input: '회사 직접 입력',
} as const
export type SourceKey = keyof typeof SOURCE

/**
 * 회사 정보 항목(API 6.9 기업 프로필 조회의 섹션 항목, 11-02 명세 기준).
 * value가 빈 문자열이면 값 없음이고, empty에 그 이유를 쓴다(API missing.reason: 출처 미제공 · 자료 없음 · 미수집 · 수집 실패 · 미입력)
 */
// field: 서버 항목 이름(API 6.9 items.field) · at: 출처에서 확인한 날짜(lastCheckedAt, 한국 날짜 'n월 n일') ·
// userValue: 회원이 직접 넣은 값(USER_INPUT). 서버 모양에서 바꾼 칸에만 있다(lib/profileFacts)
export type ProfileItem = { label: string; value: string; detail?: string; src: SourceKey; empty?: string; /** 탭 안 묶음 이름(11-02 A안) */ group?: string; field?: string; at?: string; userValue?: string; /** 서버가 준 출처 이름(있으면 SOURCE[src] 대신) */ srcLabel?: string }

// 기본 정보(BASIC) · 인력(WORKFORCE) 칸은 11-05부터 코드에 적어 두지 않고 프로필 응답(API 6.9)에서 만든다:
// 서버 계정은 실제 응답, 시연은 같은 모양의 가짜 응답(data/profilePreview.ts) → lib/profileFacts.ts가 칸으로 바꾼다

/**
 * 자격·인증(PROCUREMENT): 공고의 참가자격과 바로 맞춰 보는 정보. 면허 · 인증은 공공 자료에 없어 회사가 넣는다.
 * 11-03: 자격을 가르는 값(등록 구분 · 품목 이름 · 유효기간)은 '자세히 보기' 안이 아니라 값 자리에 둔다
 * wide: 두 칸 배치에서 줄 전체를 쓴다(값이 길어서)
 */
export const PROCUREMENT: (ProfileItem & { placeholder?: string; wide?: boolean; list?: string[] })[] = [
  // 조달업체 등록 값은 나라장터 사업 구분(businessDivision)이다. 기본 정보에 따로 있던 '사업 구분'은 같은 말이라 여기 하나로 모았다(11-03)
  { label: '조달업체 등록', value: '물품 · 일반용역 · 용역', detail: '2020년 9월 등록', src: 'g2b', group: '나라장터 등록' },
  // 업종은 명세상 목록(industryCodes)이다. 여러 개면 모두 보이고 대표 업종에 '대표'를 붙인다. 예시는 하나라 붙이지 않는다(두 줄로 꺾여서)
  { label: '등록 업종', value: '소프트웨어사업자 (1468)', detail: '컴퓨터관련서비스사업 · 대표 업종', src: 'g2b', group: '나라장터 등록' },
  // 품목 이름은 길어서 개수만 보이고, 밑줄 친 개수에 마우스를 올리면 이름 목록이 뜬다(11-03 사용자 요청). list: 그 목록(예시 값)
  { label: '공급 품목', value: '9개', src: 'g2b', group: '나라장터 등록', list: ['인공지능소프트웨어', '정보시스템개발서비스', '패키지소프트웨어', '데이터베이스소프트웨어', '소프트웨어유지및지원서비스', '정보시스템유지관리서비스', '데이터처리서비스', '시스템관리소프트웨어', '개발용소프트웨어'] },
  // 제조 구분(manufacturingDivision): 물품 공고에만 쓰여 평소엔 숨기고 '자세히 보기' · '정보 수정' 때만(11-03). 예시 값
  { label: '제조 구분', value: '공급(비제조)', src: 'g2b', group: '나라장터 등록' },
  // 백엔드는 지금 유효한 제재만 준다(API-TBD-016). 끝난 제재는 오지 않아 '이력 없음'이라 하지 않는다
  { label: '부정당업자 제재', value: '현재 제재 없음', src: 'g2bBan', group: '제재' },
  // 면허 · 인증은 목록(API 6.11 licenses · certifications)이라 줄 전체를 쓴다. 화면은 Company.tsx RegistryField, 처음 값은 아래 LICENSES · CERTIFICATIONS
  // 11-04: 인증을 위, 면허를 아래로(인증이 늘 채워져 있고 공고가 묻는 인증도 여기라 먼저 보이게. 면허는 SW 회사엔 대부분 비어 있음)
  { label: '인증', value: '', empty: '입력 전', src: 'input', group: '인증 · 면허' },
  { label: '면허', value: '', empty: '입력 전', src: 'input', group: '인증 · 면허' },
]

/**
 * 면허 · 인증 종류(API 6.11 항목별 형식, 11-03): 글이 아니라 종류 코드로 받아야 공고 조건과 맞춰 볼 수 있다.
 * 목록에 없으면 OTHER + 이름. 번호(registrationNo · certNo)와 유효기간(validFrom · validUntil)은 선택
 */
export const LICENSE_TYPES = [
  { code: 'SW_BUSINESS', name: '소프트웨어사업자' },
  { code: 'INFO_COMM_CONSTRUCTION', name: '정보통신공사업' },
  { code: 'ENGINEERING', name: '엔지니어링사업자' },
  { code: 'OTHER', name: '기타' },
] as const
export const CERT_TYPES = [
  { code: 'SME_CONFIRMATION', name: '중소기업 확인서' },
  { code: 'DIRECT_PRODUCTION', name: '직접생산확인' },
  { code: 'VENTURE', name: '벤처기업 확인' },
  { code: 'INNOBIZ', name: '이노비즈' },
  { code: 'MAINBIZ', name: '메인비즈' },
  { code: 'WOMEN_OWNED', name: '여성기업 확인' },
  { code: 'DISABLED_OWNED', name: '장애인기업 확인' },
  { code: 'SOCIAL_ENTERPRISE', name: '사회적기업 인증' },
  { code: 'RESEARCH_INSTITUTE', name: '기업부설연구소' },
  { code: 'ISO_9001', name: 'ISO 9001' },
  { code: 'ISO_27001', name: 'ISO 27001' },
  { code: 'ISMS', name: 'ISMS' },
  { code: 'ISMS_P', name: 'ISMS-P' },
  { code: 'GS', name: 'GS 인증' },
  { code: 'CC', name: 'CC 인증' },
  { code: 'OTHER', name: '기타' },
] as const
/**
 * 면허 · 인증 한 건. name은 기타(OTHER)일 때 이름, until은 YYYY-MM-DD. src: 회사가 직접 넣음 · 올린 서류에서 읽음.
 * doc: 이 건의 근거 파일(공고는 인증서 사본을 내라고 해서, 파일이 있는지 보여 준다. 11-03, 서버 연결 방식은 BE 확인 필요)
 */
// itemId: 서버 계정의 항목 ID(API 6.11 licenses · certifications 한 건). 수정 · 삭제에 쓴다
// noExpiry: 무기한 인증(11-11 BE1, 인증만 — 마지막 날과 함께 보내면 422)
export type RegistryEntry = { type: string; name?: string; no?: string; until?: string; noExpiry?: boolean; src: 'input' | 'user'; doc?: string; itemId?: string }
export const LICENSES: RegistryEntry[] = []
// 올린 서류(UPLOADS)에서 읽은 인증. 직접생산확인 품목(소프트웨어 개발)은 명세에 담을 칸이 없어 뺐다(BE 확인 필요)
export const CERTIFICATIONS: RegistryEntry[] = [
  { type: 'SME_CONFIRMATION', until: '2027-03-31', src: 'user', doc: '중소기업확인서_2026.pdf' },
  { type: 'DIRECT_PRODUCTION', until: '2027-02-28', src: 'user', doc: '직접생산확인증명서.pdf' },
  // 유효기간이 지난 예시('기간 지남' 확인용). 회사가 직접 넣어서 파일이 없는 예시이기도 하다
  { type: 'VENTURE', until: '2026-09-30', src: 'input' },
]

/**
 * 나라장터 등록 업종에 소프트웨어사업자(1468)가 있는지(11-03). 이 업종은 소프트웨어사업자 신고를 해야 등록할 수 있어서,
 * 있으면 '소프트웨어사업자 신고' 질문을 묻지 않고 면허에 따로 넣지 않아도 된다고 알린다(판정 근거는 BE 확인 필요)
 */
/** 지금 제재 중인지(API sanctionStatus {sanctioned}). 시연 값은 제재 없음 */
export const SANCTIONED = false

export const SW_INDUSTRY_REGISTERED = PROCUREMENT.some((p) => p.label === '등록 업종' && p.value.includes('1468'))

/**
 * 인력(WORKFORCE): 직원 수는 국민연금 가입자 하나만 보여 준다(11-03 BE 회신: 공단 집계 · 매월 갱신 · 대부분 기업에 있음).
 * 나라장터 등록 인원은 국민연금 값이 없을 때만 대신 보여 준다. 둘 다 회사 규모 참고용이고 인원 조건 판정에는 쓰지 않는다.
 * 국민연금 월별 입사 · 퇴사는 판정에 쓰지 않아 백엔드가 주지 않는다(117번). SW 기술자 · 자격 보유 인력은 회사가 넣는다
 */
// placeholder: 입력 칸 안의 예시. 무엇을 세는지는 입력할 때만 필요해서 평소 화면에는 두지 않는다(11-02)
// unit: 숫자만 받는 칸의 단위(11-02: SW 기술자를 글 대신 '숫자 + 명'으로). 칸은 lib/profileFacts.ts가 프로필 응답에서 만든다
export type StaffItem = ProfileItem & { caption?: string; placeholder?: string; unit?: string }

/**
 * 특허(CMP-005): 11-03부터 백엔드가 후보가 아니라 우리 회사 특허만 정확히 가져온다(사용자 전달). 그래서 처음부터 모두 '우리 회사 특허'(mine true).
 * 잘못 들어온 것은 회사가 '수정'으로 제외할 수 있다. mine: null 확인 필요(지금은 없음) · true 우리 회사 특허 · false 제외
 */
export const LEGAL_NAME = '주식회사 포티투마루'
// appDate · regNo · regDate(11-11): 시연 프로필이 서버 응답과 같은 모양(출원일 · 등록번호 13자리 · 등록일)으로 보이게. 등록 특허만 있다
export const PATENTS: { title: string; no: string; date: string; appDate?: string; regNo?: string; regDate?: string; /** KIPRIS 등록 상태 원문(등록 · 공개 · 거절 · 소멸 등) */ status: string; applicant: string; mine: boolean | null }[] = [
  { title: '질의응답 문서 검색 방법 및 장치', no: '10-2019-0084121', date: '2019년 7월', appDate: '2019-07-11', regNo: '1021843210000', regDate: '2020-11-24', status: '등록', applicant: '주식회사 포티투마루', mine: true },
  { title: '기계독해 기반 답변 생성 방법', no: '10-2020-0031577', date: '2020년 3월', appDate: '2020-03-13', regNo: '1023569010000', regDate: '2021-12-08', status: '등록', applicant: '주식회사 포티투마루', mine: true },
  { title: '패러프레이저 모델을 이용한 질의 응답 검색 방법 및 검색 장치', no: '10-2023-0055240', date: '2023년 4월', status: '공개', applicant: '주식회사 포티투마루', mine: true },
  { title: '행정 문서 요약 장치 및 방법', no: '10-2024-0102318', date: '2024년 8월', status: '공개', applicant: '주식회사 포티투마루', mine: true },
]

/**
 * 추가 확인 정보(BE1 11-02 제안): 항목 사전에 없는 공고 조건을 물어 받은 답. field: other + otherKey(같은 조건이면 늘 같은 값) + title.
 * 다른 공고가 같은 otherKey로 물으면 이 답을 다시 쓴다. 예시 값이다
 */
// cert · label: EXTRA_PENDING과 같다(인증 답은 자격·인증 묶음에, 11-03). 인증 답을 고치면 edits['other:{otherKey}']에 남는다
export const EXTRA_INFO: { otherKey: string; title: string; label?: string; cert?: boolean; certType?: string; answer: string; options: string[]; notice: string }[] = [
  { otherKey: 'iso37001', title: 'ISO 37001 부패방지경영시스템 인증', label: 'ISO 37001 인증', cert: true, certType: 'OTHER', answer: '보유', options: ['보유', '미보유'], notice: '서울시 업무 지침 문장 검색 서비스 구축' },
  { otherKey: 'onsite-seoul', title: '서울 소재 상주 개발 인력 배치', answer: '가능', options: ['가능', '불가능'], notice: '대국민 교육 질의응답 지식베이스 구축' },
]

/**
 * 아직 답하지 않은 기타 질문(11-02): 항목 사전에 없는 조건이라 답할 질문의 '기타' 묶음에 나온다. noticeIds는 이 답이 필요한 공고.
 * 답은 회사 정보 수정 값(edits['other:{otherKey}'])에 남겨 답한 정보의 '기타'로 옮겨 간다. 예시 값이다
 */
// cert: 인증을 묻는 질문(11-03). 기타가 아니라 자격·인증 묶음에 모은다(먼저 채울 정보 · 채운 정보 · 자격·인증 탭). label은 자격·인증 탭의 짧은 칸 이름
// certType: 인증 종류 코드(CERT_TYPES). GS는 목록에 있고 CSAP · ISO 37001은 목록에 없어 OTHER
export const EXTRA_PENDING: { otherKey: string; question: string; title: string; label?: string; cert?: boolean; certType?: string; options: string[]; noticeIds: string[] }[] = [
  { otherKey: 'gs-cert', question: 'GS 인증(소프트웨어 품질 인증)을 받은 제품이 있습니까?', title: 'GS 인증 제품', label: 'GS 인증', cert: true, certType: 'GS', options: ['있음', '없음'], noticeIds: ['n4', 'n9'] },
  { otherKey: 'cloud-csap', question: '클라우드 보안 인증(CSAP)을 받은 서비스가 있습니까?', title: '클라우드 보안 인증(CSAP)', label: 'CSAP 인증', cert: true, certType: 'OTHER', options: ['있음', '없음'], noticeIds: ['n12'] },
]

/** 회사가 올린 자료와 확인 상태 */
// 올린 서류의 확인 상태: 서류에서 읽은 값을 회사가 직접 확인한다(ERD 079)
export const UPLOADS: { name: string; kind: string; state: '추출값 확인' | '서류 제출' | '근거 약함' }[] = [
  { name: '중소기업확인서_2026.pdf', kind: '중소기업 확인서', state: '추출값 확인' },
  { name: '직접생산확인증명서.pdf', kind: '직접생산확인 증명서', state: '추출값 확인' },
  { name: '포티투마루_회사소개서.pdf', kind: '회사 소개서', state: '근거 약함' },
]

export const MEMBERS = [
  { name: '김싸피', role: '관리자', email: 'sample-b063f5d2@example.invalid', joined: '2026-10-21' },
  { name: '이영희', role: '멤버', email: 'sample-0df6bd8f@example.invalid', joined: '2026-10-21' },
]

export const JOIN_REQUESTS = [{ name: '박지훈', email: 'sample-97c9823f@example.invalid', requested: '2026-10-21' }]
