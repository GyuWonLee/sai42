import { demoStoreSnapshot } from '../../../app/store'
import { fieldCode, fieldName } from '../data/businessFields'

/*
 * 시연(dev:demo) 가짜 서버 · 회사 쪽(11-12). 관심 분야 조회 · 저장(API 6.x /companies/{id}/interests)을 예시 저장소로 답한다.
 * 화면(관심 분야 고르기)은 서버와 같은 저장 함수를 부른다
 */
const store = () => demoStoreSnapshot()
const view = (fields: string[]) => ({
  items: fields.map(name => ({ code: fieldCode(name) ?? name, name })),
  updatedAt: new Date().toISOString(), updatedBy: { name: store()?.user?.name ?? '' },
})

export function handleCompanyDemo(method: string, path: string, body: Record<string, unknown>): unknown {
  if (!/^\/companies\/[^/]+\/interests$/.test(path)) return undefined
  const s = store()
  const current = s?.fields ?? []
  if (method === 'GET') return view(current)
  if (method === 'PUT') {
    const names = ((body.interestIndustries ?? []) as string[]).map(fieldName)
    // 코드표에 없는 분야(실적 분야 등 예시 회사 값)는 고르는 칸에 없으니 그대로 둔다
    const kept = current.filter(name => !fieldCode(name))
    const next = [...kept, ...names.filter(name => !kept.includes(name))]
    const changed = next.length !== current.length || next.some(name => !current.includes(name))
    s?.setFields(next)
    return { ...view(next), changed, dispatchRequestId: null }
  }
  return undefined
}
