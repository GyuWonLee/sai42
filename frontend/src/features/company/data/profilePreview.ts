import type { PerformanceView, ProfileItemView, ProfileView } from '../api/profileApi'
import { CERTIFICATIONS, CONTRACTS, PATENTS } from './company'

/*
 * 시연용 기업 프로필(포티투마루): GET /companies/{companyId}/profile 응답과 같은 모양의 가짜 응답.
 * 서버 계정이 아닐 때(시연 계정 · 공유용 빌드) lib/profileApi.loadProfile이 이 값을 돌려주고, 화면은 실제 응답과 같은 변환을 거친다.
 * 값은 예전 화면 예시(data/company.ts)와 같게 두었다. 모양은 11-05 로컬 서버 실제 응답을 따랐다
 */
const CHECKED = '2026-10-21T00:00:00Z'
const SOURCE: Record<string, string> = {
  FSC_CORP_OUTLINE: '금융위원회 기업기본정보',
  NTS_BUSINESS_STATUS: '국세청 사업자등록 상태',
  G2B_VENDOR: '나라장터 조달업체 등록정보',
  G2B_SANCTION: '나라장터 부정당업자 제재정보',
  NPS_WORKPLACE: '국민연금 사업장 정보',
  COMPANY_DOCUMENT: '회사 제출 서류',
}
const item = (field: string, value: unknown, sourceType: keyof typeof SOURCE, scope: Record<string, unknown> = {}): ProfileItemView => ({
  itemId: `example-${field}`, field, scope, value, sourceType, sourceLabel: SOURCE[sourceType], effectiveDate: null, lastCheckedAt: CHECKED,
  verificationStatus: 'PUBLIC_SOURCE_CONFIRMED', resolutionStatus: 'RESOLVED', updatedBy: null, updatedAt: null, conflict: null,
})

export const EXAMPLE_PROFILE: ProfileView = {
  businessRegistrationNo: '1234567890',
  dataBasis: 'COMPANY_SHARED',
  profileVersion: 2,
  basisAt: CHECKED,
  lastSyncAt: CHECKED,
  sections: [
    {
      code: 'BASIC',
      items: [
        item('companyName', '주식회사 포티투마루', 'FSC_CORP_OUTLINE'),
        item('englishName', '42Maru Inc.', 'FSC_CORP_OUTLINE'),
        item('representativeName', '김동환', 'FSC_CORP_OUTLINE'),
        item('establishedDate', '2015-10-22', 'FSC_CORP_OUTLINE'),
        item('corporateRegistrationNo', '1101115874816', 'FSC_CORP_OUTLINE'),
        item('listingStatus', { code: 'N', name: '비상장' }, 'FSC_CORP_OUTLINE'),
        // 금융위원회 정보에 값이 없어 회사가 낸 중소기업 확인서에서 읽은 값
        { ...item('companySize', 'SMALL_MEDIUM', 'COMPANY_DOCUMENT'), effectiveDate: '2027-03-31', verificationStatus: 'DOCUMENT_CONFIRMED' },
        item('headquartersAddress', { address: '서울특별시 서초구 신반포로 310', detail: null, postalCode: '06533' }, 'G2B_VENDOR'),
        item('headquartersRegion', { sidoCode: '11', sidoName: '서울특별시', sigunguCode: '11650', sigunguName: '서초구', validFrom: null }, 'G2B_VENDOR'),
        item('homepageUrl', 'www.42maru.ai', 'FSC_CORP_OUTLINE'),
        item('businessStatus', 'ACTIVE', 'NTS_BUSINESS_STATUS'),
        item('taxType', { code: '01', name: '일반과세자' }, 'NTS_BUSINESS_STATUS'),
        item('businessDivision', { code: '01,03,05', name: '물품,일반용역,용역' }, 'G2B_VENDOR'),
        item('manufacturingDivision', { code: '02', name: '공급(비제조)' }, 'G2B_VENDOR'),
      ],
      missing: [{ field: 'branchRegions', reason: 'NO_RECORD' }],
      sources: [{ source: 'NTS_BUSINESS_STATUS', state: 'SUCCEEDED' }, { source: 'FSC_CORP_OUTLINE', state: 'SUCCEEDED' }, { source: 'G2B_VENDOR', state: 'SUCCEEDED' }],
    },
    {
      code: 'WORKFORCE',
      items: [
        item('npsSubscriberCount', 68, 'NPS_WORKPLACE', { month: '2026-08' }),
        item('employeeCount', { basis: 'G2B_REGISTERED', count: 70 }, 'G2B_VENDOR'),
      ],
      missing: [{ field: 'swEngineerCount', reason: 'NOT_ENTERED' }, { field: 'qualifiedStaffCount', reason: 'NOT_ENTERED' }],
      sources: [{ source: 'NPS_WORKPLACE', state: 'SUCCEEDED' }, { source: 'G2B_VENDOR', state: 'SUCCEEDED' }],
    },
    {
      code: 'PROCUREMENT',
      items: [
        item('procurementRegistration', { registered: true, registeredAt: '2020-09-09' }, 'G2B_VENDOR'),
        item('industryCodes', [{ code: '1468', name: '소프트웨어사업자', validUntil: null, isRepresentative: true }], 'G2B_VENDOR'),
        item('supplyProducts', ['인공지능소프트웨어', '정보시스템개발서비스', '패키지소프트웨어', '데이터베이스소프트웨어', '소프트웨어유지및지원서비스', '정보시스템유지관리서비스', '데이터처리서비스', '시스템관리소프트웨어', '개발용소프트웨어'].map(name => ({ name, productNo: null, isManufacturer: false })), 'G2B_VENDOR'),
        item('sanctionStatus', { records: [], sanctioned: false }, 'G2B_SANCTION'),
        ...CERTIFICATIONS.map((c, i) => ({ ...item('certifications', { validUntil: c.until ?? null, name: c.name ?? null }, 'COMPANY_DOCUMENT', { certType: c.type }), itemId: `example-cert-${i}` })),
      ],
      // 11-11: 시연도 서버와 같은 화면이라, 예전 예시 인증(CERTIFICATIONS)을 같은 응답 모양으로 넣는다
      missing: [{ field: 'licenses', reason: 'NOT_ENTERED' }],
      sources: [{ source: 'G2B_VENDOR', state: 'SUCCEEDED' }, { source: 'G2B_SANCTION', state: 'SUCCEEDED' }],
    },
    {
      code: 'FINANCE',
      items: [],
      missing: ['annualRevenue', 'operatingIncome', 'netIncome', 'totalAssets', 'totalLiabilities', 'totalEquity', 'capitalAmount', 'creditRating'].map(field => ({ field, reason: 'NOT_ENTERED' as const })),
      sources: [],
    },
    { code: 'PATENTS', items: [{ ...item('patents', PATENTS.filter(p => p.status === '등록').map(p => ({ applicationNo: p.no.replace(/-/g, ''), title: p.title, status: p.status, applicationDate: p.appDate ?? null, registrationDate: p.regDate ?? null, registrationNo: p.regNo ?? null, applicants: [p.applicant] })), 'COMPANY_DOCUMENT'), sourceLabel: '특허청 KIPRIS' }], missing: [], sources: [] },
  ],
  // 나라장터 실적: 예전 예시 계약(CONTRACTS)을 같은 응답 모양으로
  performance: { procurement: CONTRACTS.map((c): PerformanceView => ({
    recordId: `example-${c.id}`, type: 'PROCUREMENT_CONTRACT', title: c.title, agencyName: c.agency, amount: c.share?.attributed ?? c.amount,
    startDate: c.start ? `${c.start}-01` : null, endDate: c.end ? `${c.end}-01` : null, sourceType: 'G2B_CONTRACT', verificationStatus: 'PUBLIC_SOURCE_CONFIRMED',
    partyRole: c.role ?? null, shareRate: c.share?.rate ?? null, amountScope: c.share ? 'COMPANY_SHARE' : 'TOTAL_CONTRACT', totalAmount: c.amount, memberItem: null,
  })), rnd: [], other: [], sources: [] },
}

/** 예시 회사가 아닌 시연 계정(새로 가입한 회사): 같은 모양, 값만 비었다 */
export const EMPTY_PROFILE: ProfileView = {
  ...EXAMPLE_PROFILE,
  sections: EXAMPLE_PROFILE.sections.map(section => ({ ...section, items: [], missing: [] })),
  performance: { procurement: [], rnd: [], other: [], sources: [] },
}
