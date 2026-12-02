/*
 * 관심 분야 코드표 v1(백엔드 마이그레이션 V202611031500_02, 11-03 BE2 확정). GET /interest-fields 응답과 같은 모양이다.
 * 기술(TECH) 그룹 4 · 세부 19는 추천 필터, 산업(INDUSTRY) 그룹 5는 선택 항목이고, 저장할 때는 기술 분야가 1개 이상 있어야 한다.
 * 서버에 붙이면 이 표 대신 GET /interest-fields로 받아 그린다(코드표는 서버가 관리)
 */
export type FieldKind = 'TECH' | 'INDUSTRY'
export type InterestFieldNode = { code: string; name: string; description: string | null; kind: FieldKind; children: { code: string; name: string; description: string | null }[] }

export const INTEREST_FIELD_CATALOG: InterestFieldNode[] = [
  { code: 'AI', name: 'AI', description: null, kind: 'TECH', children: [
    { code: 'AI_CHATBOT', name: 'AI 챗봇·상담', description: '민원·고객센터 상담 챗봇, 질의응답 서비스' },
    { code: 'AI_GENERATIVE', name: '생성형 AI·LLM', description: '생성형 AI 도입, 요약·초안 작성, LLM·RAG 구축' },
    { code: 'AI_DOCUMENT', name: '문서 인식·검색', description: '문서 OCR, 의미 검색, 법령·규정 질의응답' },
    { code: 'AI_SPEECH_TRANSLATION', name: '음성·번역', description: '음성 인식·합성, 회의록 자동 작성, 자동 번역·다국어 안내' },
    { code: 'AI_VISION', name: '영상 분석', description: 'CCTV 이상행동 탐지, 영상 판독, 객체 인식' },
    { code: 'AI_PREDICTION', name: '예측·추천 분석', description: '수요·위험 예측, 맞춤 추천 모델' },
  ] },
  { code: 'DATA', name: '데이터·공간정보', description: null, kind: 'TECH', children: [
    { code: 'DATA_BUILD', name: '데이터 구축·라벨링', description: '학습데이터 구축, 데이터 수집·가공·품질 관리' },
    { code: 'DATA_ANALYTICS', name: '데이터 플랫폼·분석', description: '빅데이터 플랫폼, 행정·산업 데이터 분석, 대시보드' },
    { code: 'DATA_OPEN', name: '공공데이터 개방·연계', description: '공공데이터 개방·연계, 오픈 API' },
    { code: 'DATA_GIS_TWIN', name: 'GIS·디지털 트윈', description: '지도·공간정보 시스템, 측량 데이터, 도시·시설 디지털 트윈' },
  ] },
  { code: 'SW_SYSTEM', name: 'SW 개발·시스템', description: null, kind: 'TECH', children: [
    { code: 'SW_SI', name: '정보시스템 구축(SI)', description: '신규 정보시스템 구축' },
    { code: 'SW_MAINTENANCE', name: '운영·유지보수', description: '정보시스템 운영·유지관리' },
    { code: 'SW_UPGRADE', name: '시스템 고도화', description: '기존 시스템 기능 개선·고도화·재구축' },
    { code: 'SW_WEB_MOBILE', name: '웹·모바일 서비스', description: '누리집·앱 구축, 웹 접근성' },
    { code: 'SW_RPA', name: '업무 자동화(RPA)', description: '행정 업무 자동화, RPA 도입' },
  ] },
  { code: 'INFRA', name: '인프라·보안', description: null, kind: 'TECH', children: [
    { code: 'INFRA_CLOUD', name: '클라우드 전환·운영', description: '행정 시스템 클라우드 전환·운영' },
    { code: 'INFRA_SECURITY_OPS', name: '정보보호', description: '보안 관제, 취약점 진단, 보안 시스템, 개인정보 비식별화' },
    { code: 'INFRA_NETWORK', name: '네트워크·통신', description: '네트워크·무선 장비, 통신 인프라' },
    { code: 'INFRA_IOT', name: 'IoT·센서 플랫폼', description: '센서·장비 데이터 수집·연계, IoT 플랫폼 구축' },
  ] },
  { code: 'IND_SMART_CITY', name: '스마트시티', description: '스마트시티 통합 플랫폼, 도시 서비스', kind: 'INDUSTRY', children: [] },
  { code: 'IND_EDUCATION', name: '교육', description: '교육 플랫폼, 학습 지원', kind: 'INDUSTRY', children: [] },
  { code: 'IND_HEALTHCARE', name: '의료·헬스케어', description: '의료 데이터, 건강관리 서비스', kind: 'INDUSTRY', children: [] },
  { code: 'IND_MANUFACTURING', name: '제조', description: '제조업 대상 사업(제조 현장 정보화, 스마트 공장 보급 등)', kind: 'INDUSTRY', children: [] },
  { code: 'IND_PUBLIC_ADMIN', name: '공공행정', description: '행정 업무·민원 서비스', kind: 'INDUSTRY', children: [] },
]

/** 화면에서 고르는 분야: 기술은 세부, 산업은 그룹(세부가 없다). group은 화면 묶음 이름 */
export type BusinessField = { code: string; name: string; group: string; kind: FieldKind; description: string; order: number }

const leaves = (catalog: InterestFieldNode[]): BusinessField[] => catalog
  .flatMap(g => (g.children.length ? g.children.map(c => ({ ...c, group: g.name, kind: g.kind })) : [{ ...g, group: '산업' }]))
  .map((f, i) => ({ code: f.code, name: f.name, group: f.group, kind: f.kind, description: f.description ?? '', order: i + 1 }))
// 이름 ↔ 코드 찾기는 그룹(예: AI)까지 포함한다. 서버에서는 그룹 자체를 고른 회사도 있어서 저장할 때 빠지지 않게
const allNodes = (catalog: InterestFieldNode[]) => catalog.flatMap(g => [{ code: g.code, name: g.name, kind: g.kind }, ...g.children.map(c => ({ code: c.code, name: c.name, kind: g.kind }))])

/** 화면 칩으로 고르는 분야. 서버 코드표를 받으면 같은 배열을 그 내용으로 바꾼다(setCatalog) */
export const BUSINESS_FIELDS: BusinessField[] = leaves(INTEREST_FIELD_CATALOG)
let nodes = allNodes(INTEREST_FIELD_CATALOG)

/** 서버 코드표(GET /interest-fields)로 바꾼다. 코드 키는 바뀌지 않지만 이름 · 새 코드는 서버를 따른다 */
export function setCatalog(catalog: InterestFieldNode[]) {
  if (!catalog.length) return
  BUSINESS_FIELDS.splice(0, BUSINESS_FIELDS.length, ...leaves(catalog))
  nodes = allNodes(catalog)
}

/** 화면 이름 → 코드(가입 · 관심 분야 저장 때 API로 보내는 값) */
export const fieldCode = (name: string) => nodes.find(f => f.name === name)?.code ?? null
/** 코드 → 화면 이름(API에서 받은 관심 분야를 화면에 보일 때) */
export const fieldName = (code: string) => nodes.find(f => f.code === code)?.name ?? code
/** 기술(TECH) 분야를 하나 이상 골랐는지. 서버는 기술 분야 없이 저장하지 않는다(422) */
export const hasTechField = (names: string[]) => names.some(name => nodes.find(f => f.name === name)?.kind === 'TECH')

/** 화면 묶음(칩 그룹). 서버 코드표로 바뀔 수 있어 그릴 때마다 만든다. exclude: 칩에서 뺄 분야(예시 회사의 실적 분야) */
export const interestGroups = (exclude: string[] = []) => [...new Set(BUSINESS_FIELDS.map(f => f.group))]
  .map(group => ({ group, fields: BUSINESS_FIELDS.filter(f => f.group === group && !exclude.includes(f.name)).map(f => f.name) }))
  .filter(g => g.fields.length > 0)

/** 예전 제안 코드표의 분야 이름 → v1 이름. 이 브라우저에 저장된 관심 분야를 한 번 옮길 때 쓴다 */
const LEGACY_NAMES: Record<string, string> = {
  '음성 인식·합성': '음성·번역', '번역·다국어': '음성·번역', '데이터 플랫폼': '데이터 구축·라벨링', '빅데이터 분석': '데이터 플랫폼·분석',
  '공공데이터 개방': '공공데이터 개방·연계', '디지털 트윈': 'GIS·디지털 트윈', 'GIS·공간정보': 'GIS·디지털 트윈', '공공 클라우드 전환': '클라우드 전환·운영',
  '개인정보 비식별화': '정보보호', '에듀테크': '교육', '스마트 팩토리·IoT': 'IoT·센서 플랫폼',
}
export const migrateFieldNames = (names: string[]) => [...new Set(names.map(name => LEGACY_NAMES[name] ?? name))].filter(name => !!fieldCode(name))
