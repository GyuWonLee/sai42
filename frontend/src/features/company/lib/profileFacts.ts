import type { ProfileItem, RegistryEntry, SourceKey, StaffItem } from '../data/company'
import type { MissingReason, PerformanceView, ProfileItemView, ProfileView } from '../api/profileApi'
import { itemKey } from '../api/profileItemApi'

/*
 * 프로필 응답(API 6.9) → 회사 정보 화면 칸. 서버 계정의 실제 응답과 시연용 가짜 응답이 모두 여기를 지난다.
 * 서버는 항목 코드(field)와 항목마다 다른 모양의 값(글자 · 날짜 · {code, name} · 주소 묶음 · 목록)을 주고,
 * 화면은 한글 라벨 · 보이는 글자 · 출처 · 묶음으로 그린다. 묶음은 서버 섹션이 아니라 화면 탭 기준(11-03 정리)
 */

// 서버 출처(sourceType) → 화면 출처 키(data/company.ts SOURCE). 모르는 출처는 회사 제출 서류로 본다
export const SOURCE_KEY: Record<string, SourceKey> = {
  FSC_CORP_OUTLINE: 'fsc', NTS_BUSINESS_STATUS: 'nts', G2B_VENDOR: 'g2b', G2B_SANCTION: 'g2bBan', G2B_AWARD: 'g2bDeal', G2B_CONTRACT: 'g2bDeal',
  NPS_WORKPLACE: 'nps', NTIS_PROJECT: 'ntis', G2B_CONTRACT_AWARD: 'g2bDeal', KIPRIS_PATENT: 'kipris', USER_INPUT: 'input', USER_SUPPLEMENT: 'input', COMPANY_DOCUMENT: 'user',
}
// 회원이 넣은 값의 출처. 안내 문서는 USER_INPUT, 실제 서버(11-06)는 USER_SUPPLEMENT로 준다
const MEMBER_SOURCES = ['USER_INPUT', 'USER_SUPPLEMENT']
// 빈 칸 이유(missing.reason). 화면에는 쓰지 않지만(11-02: 빈 칸은 '입력하기'만) 데이터에는 남긴다
const MISSING_TEXT: Record<MissingReason, string> = {
  SOURCE_NOT_PROVIDED: '공공 자료에 값이 없습니다', NO_RECORD: '등록된 자료가 없습니다', NOT_COLLECTED: '아직 모으지 않았습니다',
  COLLECTION_FAILED: '자료를 모으지 못했습니다', NOT_ENTERED: '입력 전',
}
export const COMPANY_SIZE: Record<string, string> = { LARGE: '대기업', MIDDLE_STANDING: '중견기업', SMALL_MEDIUM: '중소기업', SMALL: '소기업', MICRO: '소상공인', UNKNOWN: '확인 불가' }
const BUSINESS_STATUS: Record<string, string> = { ACTIVE: '계속사업자', SUSPENDED: '휴업', CLOSED: '폐업', UNKNOWN: '확인 불가' }

const obj = (v: unknown): Record<string, unknown> => (v && typeof v === 'object' && !Array.isArray(v) ? v as Record<string, unknown> : {})
const str = (v: unknown) => (typeof v === 'string' ? v : typeof v === 'number' ? String(v) : '')
/** 'YYYY-MM-DD' → '2015년 10월 22일'(설립일 옆 업력 계산이 이 모양을 읽는다) */
const koDate = (iso: string) => { const m = iso.match(/^(\d{4})-(\d{2})-(\d{2})/); return m ? `${m[1]}년 ${Number(m[2])}월 ${Number(m[3])}일` : iso }
/** 서버 일시 → 'n월 n일'(한국 시간) */
const koDay = (iso: string | null) => (iso ? new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', month: 'long', day: 'numeric' }).format(new Date(iso)) : undefined)

/** 항목마다 보이는 글자. 모르는 항목은 글자면 그대로, 객체면 name · 목록이면 name을 쉼표로 */
export function text(field: string, value: unknown): string {
  const o = obj(value)
  switch (field) {
    case 'establishedDate': return koDate(str(value))
    case 'corporateRegistrationNo': return str(value).replace(/^(\d{6})(\d{7})$/, '$1-$2')
    case 'companySize': return COMPANY_SIZE[str(value)] ?? str(value)
    case 'businessStatus': return BUSINESS_STATUS[str(value)] ?? str(value)
    case 'headquartersAddress': return [str(o.address), str(o.detail)].filter(Boolean).join(' ')
    case 'headquartersRegion': return str(o.sidoName)
    // 지사(11-06 코드 검토): 회원 입력은 { address }로 저장하고(toServerValue), 공공 자료는 { name }일 수 있어 둘 다 읽는다. 하나든 목록이든
    case 'branchRegions': {
      const one = (v: unknown) => { const b = obj(v); return [str(b.address) || str(b.name) || str(b.sidoName), str(b.detail)].filter(Boolean).join(' ') || str(v) }
      return (Array.isArray(value) ? value : value === null || value === undefined ? [] : [value]).map(one).filter(Boolean).join(', ')
    }
    case 'npsSubscriberCount': return value === null || value === undefined ? '' : `${str(value)}명`
    case 'employeeCount': return o.count == null ? '' : `${str(o.count)}명`
  }
  if (typeof value === 'string' || typeof value === 'number') return String(value)
  if (Array.isArray(value)) return value.map(v => str(obj(v).name) || str(v)).filter(Boolean).join(', ')
  return str(o.name)
}

/** 출처 줄 앞에 붙는 설명(자세히 보기). 문서에서 읽은 값은 유효기간, 국민연금은 기준 월 */
function detail(view: ProfileItemView): string | undefined {
  if (view.field === 'npsSubscriberCount') { const month = str(view.scope.month); return `가입자 수${month ? ` · ${month.replace('-', '.')} 기준` : ''}` }
  if (view.sourceType === 'COMPANY_DOCUMENT') return `제출한 서류로 확인${view.effectiveDate ? ` · ${koDate(view.effectiveDate)}까지` : ''}`
  return undefined
}

type Spec = { label: string; group: string }
// 기본 정보 탭 칸(명세 순서). 나라장터 사업 · 제조 구분은 '등록·인증' 탭으로 옮겨 여기 없다(11-03)
const BASIC_SPEC: Record<string, Spec> = {
  companyName: { label: '회사명', group: '사업자 정보' },
  englishName: { label: '영문명', group: '사업자 정보' },
  representativeName: { label: '대표자', group: '사업자 정보' },
  establishedDate: { label: '설립일', group: '사업자 정보' },
  corporateRegistrationNo: { label: '법인등록번호', group: '사업자 정보' },
  listingStatus: { label: '상장 구분', group: '사업자 정보' },
  companySize: { label: '기업 규모', group: '규모 · 소재지' },
  headquartersAddress: { label: '본사', group: '규모 · 소재지' },
  headquartersRegion: { label: '본사 지역', group: '규모 · 소재지' },
  branchRegions: { label: '지사', group: '규모 · 소재지' },
  homepageUrl: { label: '홈페이지', group: '사업자 정보' },
  businessStatus: { label: '사업자 상태', group: '사업자 정보' },
  taxType: { label: '과세 유형', group: '사업자 정보' },
}

// 재무 항목은 섹션의 fiscalYears[].items에 따로 온다(11-06)
const allItems = (view: ProfileView) => view.sections.flatMap(s => [...s.items, ...(s.fiscalYears ?? []).flatMap(y => y.items)])
const allMissing = (view: ProfileView) => view.sections.flatMap(s => s.missing)

/**
 * 칸 하나. 대표값이 회원 입력(USER_INPUT)이면 그 값을 userValue로, 공공 값은 충돌(otherValue)에서 찾아 value로 둔다.
 * 대표값이 공공 값이고 회원 값이 다르면(PUBLIC_REQUIRED) 회원 값은 conflict.otherValue에 있다.
 * 화면은 회원 값을 위에 크게, 공공 값을 아래에 줄 그어 보인다(EditableValue)
 */
function toItem(view: ProfileItemView, spec: Spec): ProfileItem {
  const member = MEMBER_SOURCES.includes(view.sourceType)
  const other = view.conflict ? text(view.field, view.conflict.otherValue) : ''
  const shown = text(view.field, view.value)
  return {
    label: spec.label, group: spec.group, field: view.field, detail: detail(view), at: koDay(view.lastCheckedAt),
    value: member ? other : shown,
    ...(member ? { userValue: shown } : other ? { userValue: other } : {}),
    // 출처: 공공 값의 출처(대표값이 회원 값이면 충돌의 다른 쪽 출처 이름)
    src: member && !view.conflict ? 'input' : SOURCE_KEY[view.sourceType] ?? 'user',
    srcLabel: member ? view.conflict?.otherSourceLabel ?? undefined : view.sourceLabel,
  }
}
function toEmpty(field: string, reason: MissingReason, spec: Spec): ProfileItem {
  return { label: spec.label, group: spec.group, value: '', empty: MISSING_TEXT[reason], src: reason === 'NOT_ENTERED' ? 'input' : 'g2b', field }
}

/** 기본 정보 탭 칸: 값이 있는 항목과 빈 항목(missing)을 명세 순서로 */
export function basicFacts(view: ProfileView): ProfileItem[] {
  const items = allItems(view), missing = allMissing(view)
  return Object.entries(BASIC_SPEC).flatMap(([field, spec]) => {
    const found = items.find(i => i.field === field)
    if (found) return [toItem(found, spec)]
    const gap = missing.find(m => m.field === field)
    return gap ? [toEmpty(field, gap.reason, spec)] : []
  })
}

const EMPLOYEE_SOURCES = {
  SELF_REPORTED: { src: 'input', srcLabel: '회사 직접 입력' },
  NPS_SUBSCRIBER: { src: 'nps', srcLabel: '국민연금 가입자 수' },
  G2B_REGISTERED: { src: 'g2b', srcLabel: '나라장터 등록 인원' },
} as const

function employeeFact(item?: ProfileItemView): StaffItem {
  const field = { label: '직원 수', group: '인력', field: 'employeeCount', unit: '명' }
  if (!item) return { ...field, value: '', src: 'input', empty: MISSING_TEXT.SOURCE_NOT_PROVIDED }

  const basis = str(obj(item.value).basis)
  const source = Object.hasOwn(EMPLOYEE_SOURCES, basis)
    ? EMPLOYEE_SOURCES[basis as keyof typeof EMPLOYEE_SOURCES]
    : { src: SOURCE_KEY[item.sourceType] ?? 'user', srcLabel: item.sourceLabel }
  const count = text(field.field, item.value)
  return {
    ...field, ...source, at: koDay(item.lastCheckedAt),
    detail: item.effectiveDate ? `${koDate(item.effectiveDate)} 기준` : undefined,
    ...(source.src === 'input' ? { userValue: count, value: '' } : { value: count }),
  }
}

export function staffFacts(view: ProfileView): StaffItem[] {
  const items = allItems(view)
  const entered = (field: string, label: string, extra: Partial<StaffItem>): StaffItem => {
    const found = items.find(i => i.field === field)
    return { ...(found ? toItem(found, { label, group: '인력' }) : { label, group: '인력', value: '', empty: MISSING_TEXT.NOT_ENTERED, src: 'input' as const, field }), ...extra }
  }
  return [
    employeeFact(items.find(item => item.field === 'employeeCount')),
    entered('swEngineerCount', 'SW 기술자', { placeholder: '예: 12', unit: '명' }),
    entered('qualifiedStaffCount', '자격 보유 인력', { placeholder: '예: 기술사 1명, 정보처리기사 5명' }),
  ]
}

/*
 * 화면 입력(글자) → 서버 값 모양(API 6.11 항목 사전, backend SupplementFields 11-06 기준). 기본 정보 탭에서 회원이 고칠 수 있는 칸만.
 * 못 바꾸면 error(화면에 그대로 보이는 문장)
 */
const SIZE_CODE: Record<string, string> = Object.fromEntries(Object.entries(COMPANY_SIZE).map(([code, name]) => [name, code]))
const STATUS_CODE: Record<string, string> = Object.fromEntries(Object.entries(BUSINESS_STATUS).map(([code, name]) => [name, code]))
export const EDITABLE_FIELDS = ['companyName', 'englishName', 'representativeName', 'homepageUrl', 'establishedDate', 'corporateRegistrationNo', 'listingStatus', 'taxType', 'companySize', 'headquartersAddress', 'branchRegions', 'businessStatus', 'employeeCount', 'npsSubscriberCount'] as const
export function toServerValue(field: string, input: string): { value: unknown; scope?: Record<string, unknown>; asField?: string } | { error: string } {
  const t = input.trim()
  if (!t) return { error: '값을 입력해 주십시오.' }
  switch (field) {
    case 'establishedDate': {
      const m = t.match(/(\d{4})\D+(\d{1,2})\D+(\d{1,2})/)
      return m ? { value: `${m[1]}-${m[2].padStart(2, '0')}-${m[3].padStart(2, '0')}` } : { error: '날짜는 2015년 10월 22일이나 2015-10-22처럼 입력해 주십시오.' }
    }
    case 'corporateRegistrationNo': { const d = t.replace(/\D/g, ''); return d.length === 13 ? { value: d } : { error: '법인등록번호는 숫자 13자리입니다.' } }
    case 'listingStatus': case 'taxType': return { value: { name: t } }
    case 'companySize': return SIZE_CODE[t] ? { value: SIZE_CODE[t] } : { error: `기업 규모는 ${Object.keys(SIZE_CODE).join(' · ')} 중 하나로 입력해 주십시오.` }
    case 'businessStatus': return STATUS_CODE[t] ? { value: STATUS_CODE[t] } : { error: `사업자 상태는 ${Object.keys(STATUS_CODE).join(' · ')} 중 하나로 입력해 주십시오.` }
    case 'headquartersAddress': case 'branchRegions': return { value: { address: t } }
    // 직원 수: 회원이 넣는 값은 '등록 인원'(employeeCount, 서버가 기준을 SELF_REPORTED로 둔다). 국민연금 칸에서 고쳐도 같은 칸에 넣는다
    case 'employeeCount': case 'npsSubscriberCount': { const n = Number(t.replace(/\D/g, '')); return Number.isInteger(n) && /\d/.test(t) ? { value: { count: n }, asField: 'employeeCount' } : { error: '인원은 숫자로 입력해 주십시오.' } }
    case 'swEngineerCount': case 'qualifiedStaffCount': { const n = Number(t.replace(/\D/g, '')); return /\d/.test(t) ? { value: n } : { error: '인원은 숫자로 입력해 주십시오.' } }
    case 'creditRating': return { value: { grade: t } }
  }
  // 재무 금액: 원 단위 정수 + 통화(범위 fiscalYear · consolidation은 부르는 쪽이 준다)
  if ((Object.values(FINANCE_FIELD) as string[]).includes(field)) {
    const n = Number(t.replace(/,/g, ''))
    return Number.isSafeInteger(n) ? { value: { amount: n, currency: 'KRW' } } : { error: '금액은 원 단위 숫자로 입력해 주십시오.' }
  }
  return { value: t }
}

/** 재무 탭 칸 → 서버 항목(API 6.11 FINANCIAL, 범위 fiscalYear · consolidation) */
export const FINANCE_FIELD: Record<string, string> = { revenue: 'annualRevenue', op: 'operatingIncome', net: 'netIncome', assets: 'totalAssets', debt: 'totalLiabilities', equity: 'totalEquity', capital: 'capitalAmount' }
/** 프로필의 재무 항목 → 재무 탭 값(해마다 칸 → 쉼표 넣은 원 단위 금액, 신용평가는 평가한 곳 + 등급) */
export function financeFacts(view: ProfileView): { years: Record<string, Record<string, string>>; credit: { agency?: string; grade?: string } } {
  const years: Record<string, Record<string, string>> = {}
  let credit: { agency?: string; grade?: string } = {}
  for (const i of allItems(view)) {
    const key = Object.entries(FINANCE_FIELD).find(([, f]) => f === i.field)?.[0]
    const year = str(i.scope.fiscalYear), amount = Number(obj(i.value).amount)
    if (key && year && Number.isFinite(amount)) (years[year] ??= {})[key] = amount.toLocaleString('en-US')
    if (i.field === 'creditRating') credit = { agency: str(i.scope.agency) || undefined, grade: str(obj(i.value).grade) || undefined }
  }
  return { years, credit }
}

/** SW 기술자 등급별 인원(swEngineerCount, 범위 grade). 회원이 넣은 항목만 */
export function swEngineerCounts(view: ProfileView): Record<string, number> {
  return Object.fromEntries(allItems(view).filter(i => i.field === 'swEngineerCount').map(i => [str(i.scope.grade) || 'UNKNOWN', Number(i.value) || 0]))
}

/** 자격 보유 인력 자격별 인원(qualifiedStaffCount, 범위 qualification = 자격 이름). 회원이 넣은 항목만. 자격끼리 더하지 않는다(한 사람이 여러 자격) */
export function qualifiedStaffCounts(view: ProfileView): Record<string, number> {
  return Object.fromEntries(allItems(view).filter(i => i.field === 'qualifiedStaffCount' && str(i.scope.qualification)).map(i => [str(i.scope.qualification), Number(i.value) || 0]))
}

/*
 * 등록·인증 탭(11-06): 나라장터 등록 · 제재는 공공 값(보기만), 면허 · 인증은 회원이 넣는 목록(API 6.11 licenses · certifications).
 */
// industries: 등록 업종 한 줄에 하나(11-06). 쉼표로 이어 붙이면 길어서 잘리고, 공고 업종 조건과 맞대 보는 값이라 숨기지 않는다
type ProcRow = ProfileItem & { list?: string[]; industries?: { name: string; code: string; lead: boolean }[] }
const PROC_SPEC: Record<string, Spec> = {
  procurementRegistration: { label: '조달업체 등록', group: '나라장터 등록' },
  industryCodes: { label: '등록 업종', group: '나라장터 등록' },
  supplyProducts: { label: '공급 품목', group: '나라장터 등록' },
  manufacturingDivision: { label: '제조 구분', group: '나라장터 등록' },
  sanctionStatus: { label: '부정당업자 제재', group: '제재' },
}
export function procurementFacts(view: ProfileView): { rows: ProcRow[]; sanctioned: boolean; swRegistered: boolean } {
  const items = allItems(view), missing = allMissing(view)
  const find = (field: string) => items.find(i => i.field === field)
  const division = text('businessDivision', find('businessDivision')?.value).split(',').map(s => s.trim()).filter(Boolean).join(' · ')
  const rows = Object.entries(PROC_SPEC).flatMap(([field, spec]): ProcRow[] => {
    const found = find(field)
    if (!found) { const gap = missing.find(m => m.field === field); return gap ? [toEmpty(field, gap.reason, spec)] : [] }
    const base = toItem(found, spec)
    const o = obj(found.value)
    if (field === 'procurementRegistration') {
      const at = str(o.registeredAt).match(/^(\d{4})-(\d{2})/)
      return [{ ...base, value: o.registered === false ? '등록 안 됨' : division || '등록됨', detail: at ? `${at[1]}년 ${Number(at[2])}월 등록` : undefined }]
    }
    if (field === 'industryCodes' && Array.isArray(found.value)) {
      const codes = found.value.map(obj)
      const lead = codes.find(c => c.isRepresentative)
      // 대표 업종을 맨 위에
      const industries = [...codes].sort((a, b) => Number(!!b.isRepresentative) - Number(!!a.isRepresentative)).map(c => ({ name: str(c.name), code: str(c.code), lead: !!c.isRepresentative }))
      return [{ ...base, value: codes.map(c => `${str(c.name)} (${str(c.code)})`).join(', '), detail: lead ? `대표 업종 ${str(lead.name)}` : undefined, industries }]
    }
    if (field === 'supplyProducts' && Array.isArray(found.value)) {
      const names = found.value.map(v => str(obj(v).name)).filter(Boolean)
      return [{ ...base, value: `${names.length}개`, list: names }]
    }
    if (field === 'sanctionStatus') return [{ ...base, value: o.sanctioned ? '제재 중' : '현재 제재 없음' }]
    return [base]
  })
  const industries = find('industryCodes')?.value
  return {
    rows,
    sanctioned: obj(find('sanctionStatus')?.value).sanctioned === true,
    swRegistered: Array.isArray(industries) && industries.some(c => str(obj(c).code) === '1468'),
  }
}

/**
 * 회원 항목을 고치고 지울 때 쓰는 직접 보완 항목 ID. 조회 응답의 itemId는 프로필 값 ID라 이 ID가 아니다(11-06 backend 확인).
 * 번호 없이 한 건씩인 항목(특허 · 번호 없는 면허 · 인증)은 범위의 itemKey가 곧 항목 ID이고,
 * 번호가 범위인 면허 · 인증은 'ref:필드|범위'로 넘겨 이 브라우저가 저장할 때 기억한 ID를 찾는다
 */
const supplementRef = (i: ProfileItemView) => str(i.scope.itemKey) || `ref:${itemKey(i.field, i.scope)}`
/** 면허 · 인증 목록: 한 건 = 항목 하나(범위에 종류 · 번호, 값에 유효기간 · 기타 이름) */
const registryKeys = (field: 'licenses' | 'certifications') => (field === 'licenses' ? ['licenseType', 'registrationNo'] : ['certType', 'certNo'])
export function registryFacts(view: ProfileView, field: 'licenses' | 'certifications'): RegistryEntry[] {
  const [typeKey, noKey] = registryKeys(field)
  return allItems(view).filter(i => i.field === field).map(i => {
    const o = obj(i.value)
    return {
      type: str(i.scope[typeKey]) || 'OTHER', no: str(i.scope[noKey]) || undefined, until: str(o.validUntil) || undefined, noExpiry: o.noExpiry === true || undefined, name: str(o.name) || undefined,
      src: MEMBER_SOURCES.includes(i.sourceType) ? 'input' as const : 'user' as const, itemId: supplementRef(i),
    }
  })
}
/** 면허 · 인증 한 건 → 서버 범위 · 값 */
export function registryItem(field: 'licenses' | 'certifications', entry: RegistryEntry) {
  const [typeKey, noKey] = registryKeys(field)
  return {
    scope: { [typeKey]: entry.type, ...(entry.no ? { [noKey]: entry.no } : {}) },
    value: { ...(field === 'certifications' && entry.noExpiry ? { noExpiry: true } : entry.until ? { validUntil: entry.until } : {}), ...(entry.type === 'OTHER' && entry.name ? { name: entry.name } : {}) },
  }
}

/*
 * 실적 탭(11-06): 나라장터(procurement) · NTIS(rnd) · 그 밖(other). 회원이 넣은 실적(USER_SUPPLEMENT)은 '직접 입력' 묶음으로 따로 모은다
 */
export type RecordView = PerformanceView & { member: boolean }
export function performanceFacts(view: ProfileView) {
  const all: RecordView[] = [...view.performance.procurement, ...view.performance.rnd, ...view.performance.other].map(r => ({ ...r, member: MEMBER_SOURCES.includes(r.sourceType) }))
  return {
    procurement: all.filter(r => !r.member && r.type === 'PROCUREMENT_CONTRACT'),
    rnd: all.filter(r => !r.member && r.type === 'RND_PROJECT'),
    other: all.filter(r => !r.member && r.type === 'OTHER_PROJECT'),
    manual: all.filter(r => r.member),
  }
}

/*
 * 특허 탭(11-06, backend ProfileFields v5): 빈 범위 patents = KIPRIS에서 특허고객번호로 받은 등록 특허 목록(회원 확인 없이 근거로 쓴다),
 * 범위 {itemKey}인 patents = 회원이 출원번호로 더한 특허(한 건 = 항목 하나). 예전 patentCandidates는 더 쓰지 않아 읽지 않는다
 */
export type PatentFact = { no: string; title: string; status: string; date: string; applicant: string }
/** 서버 등록 특허 한 건: 등록번호 · 등록일 · 등록 연도(묶음 기준, 모르면 0)까지 */
export type RegisteredPatent = PatentFact & { applicationNo: string; regNo: string; regDate: string; regYear: number }
/** 등록번호 13자리(1030378830000) → '10-3037883'(뒤 4자리는 늘 0000이라 뺀다) */
export const patentRegNo = (raw: string) => { const d = raw.replace(/\D/g, ''); return d.length === 13 ? `${d.slice(0, 2)}-${d.slice(2, 9)}` : raw }
/** 출원번호 13자리 → '10-2019-0084121'. 이미 끊겨 있거나 자리가 다르면 그대로 */
export const patentNo = (raw: string) => { const d = raw.replace(/\D/g, ''); return d.length === 13 ? `${d.slice(0, 2)}-${d.slice(2, 6)}-${d.slice(6)}` : raw }
const koMonth = (iso: string) => { const m = iso.match(/^(\d{4})-?(\d{2})/); return m ? `${m[1]}년 ${Number(m[2])}월` : iso }
/** 회원이 직접 더한 특허 한 건(11-11 BE1: 출원번호 필수, 나머지는 회원이 넣은 그대로) */
export type ManualPatentFact = { itemId: string; no: string; title?: string; status?: string; applicationDate?: string; registrationNo?: string; registrationDate?: string; applicants?: string[] }
export function patentFacts(view: ProfileView): { registered: RegisteredPatent[]; manual: ManualPatentFact[] } {
  const items = allItems(view).filter(i => i.field === 'patents')
  const list = (v: unknown) => (Array.isArray(v) ? v.map(obj) : [])
  return {
    registered: items.filter(i => !Object.keys(i.scope).length).flatMap(i => list(i.value)).sort((x, y) => str(y.registrationDate).localeCompare(str(x.registrationDate))).map(p => ({
      applicationNo: str(p.applicationNo),
      no: patentNo(str(p.applicationNo)),
      title: str(p.title) || '이름 없는 특허',
      status: str(p.status),
      date: str(p.applicationDate) ? koMonth(str(p.applicationDate)) : '',
      applicant: Array.isArray(p.applicants) ? p.applicants.map(a => str(a) || str(obj(a).name)).filter(Boolean).join(', ') : str(p.applicants),
      regNo: patentRegNo(str(p.registrationNo)),
      regDate: str(p.registrationDate) ? koDate(str(p.registrationDate)) : '',
      regYear: Number(str(p.registrationDate).slice(0, 4)) || 0,
    })),
    manual: items.filter(i => Object.keys(i.scope).length > 0).flatMap(i => list(i.value).map(p => ({
      itemId: supplementRef(i), no: patentNo(str(p.applicationNo)),
      title: str(p.title) || undefined, status: str(p.status) || undefined, applicationDate: str(p.applicationDate) || undefined,
      registrationNo: str(p.registrationNo) || undefined, registrationDate: str(p.registrationDate) || undefined,
      applicants: Array.isArray(p.applicants) ? p.applicants.map(a => str(a) || str(obj(a).name)).filter(Boolean) : str(p.applicants) ? [str(p.applicants)] : undefined,
    }))),
  }
}

/** 화면 머리의 회사명(공공 자료 이름) */
export const legalNameOf = (view: ProfileView) => text('companyName', allItems(view).find(i => i.field === 'companyName')?.value)
