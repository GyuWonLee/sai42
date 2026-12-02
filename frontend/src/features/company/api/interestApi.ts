import { api, DEMO_MODE } from '../../../shared/api/httpClient'
import { watchReanalysis } from './reanalysisApi'
import { fieldCode, fieldName, INTEREST_FIELD_CATALOG, setCatalog, type InterestFieldNode } from '../data/businessFields'

/** 관심 분야 코드표(GET /interest-fields). 시연은 서버가 없으므로 앱에 든 코드표 v1(같은 모양)을 응답으로 준다 */
export function fetchInterestFieldTree(signal?: AbortSignal): Promise<InterestFieldNode[]> {
  if (DEMO_MODE) return Promise.resolve(INTEREST_FIELD_CATALOG)
  return api<{ items: InterestFieldNode[] }>('GET', '/interest-fields', { signal }).then(({ data }) => data.items)
}

/*
 * 관심 분야(API 6.10A). 코드표는 로그인 없이, 회사 관심 분야 조회는 연결 회원 · 관리자 후보, 변경은 연결 회원(11-05 BE 연락:
 * 일반 회원도 변경. backend 병합 전에는 서버가 관리자만 받아 403 ROLE_NOT_ALLOWED가 올 수 있다).
 * 화면은 분야 이름으로 다루고, 서버와는 코드로 주고받는다. 변경은 목록 전체를 보낸다(추가 · 삭제가 아니라 최종 목록)
 */

let catalogLoaded: Promise<void> | null = null
/** 서버 코드표를 한 번 받아 화면 칩을 맞춘다. 실패하면 앱에 든 코드표 v1을 그대로 쓴다 */
export function loadInterestCatalog() {
  catalogLoaded ??= api<{ items: InterestFieldNode[] }>('GET', '/interest-fields')
    .then(({ data }) => setCatalog(data.items))
    .catch(() => { catalogLoaded = null })
  return catalogLoaded
}

export type InterestsMeta = { at: string; by: string | null }
type InterestsView = { items: { code: string; name: string }[]; updatedAt: string | null; updatedBy: { name: string } | null }
const toNames = (view: InterestsView) => ({
  // 서버 이름을 그대로 쓴다(코드표를 서버 것으로 맞춰 두어 저장할 때 같은 이름으로 코드를 찾는다)
  fields: view.items.map(i => i.name || fieldName(i.code)),
  meta: view.updatedAt ? { at: view.updatedAt, by: view.updatedBy?.name ?? null } : null,
})

export async function getCompanyInterests(companyId: string) {
  await loadInterestCatalog()
  const { data } = await api<InterestsView>('GET', `/companies/${companyId}/interests`)
  return toNames(data)
}

/** 변경: changed false면 같은 목록이라 아무것도 바뀌지 않은 것(성공). true면 재분석 요청이 나갔다 */
export async function putCompanyInterests(companyId: string, names: string[]) {
  const codes = names.map(fieldCode).filter((code): code is string => !!code)
  const { data } = await api<InterestsView & { changed: boolean; dispatchRequestId: string | null }>('PUT', `/companies/${companyId}/interests`, { body: { interestIndustries: codes } })
  // 바뀌었으면 재분석 요청이 잘 갔는지 뒤에서 본다(11-06)
  watchReanalysis(companyId, data.dispatchRequestId)
  return { ...toNames(data), changed: data.changed }
}
