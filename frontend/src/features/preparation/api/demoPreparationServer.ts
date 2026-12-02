import { NOTICES, type Notice } from '../../notices/data/notices'
import { demoNoticeDetail } from '../../notices/lib/demoNoticeAdapter'
import { nowMs } from '../../notices/lib/noticeFormat'
import { noticeDocuments, requirementItemId } from '../lib/documentRequirements'
import type { PreparationDetail, PreparationItem, PreparationSummary, PreparationStatus } from './preparationApi'
import type { SavedNotice } from '../../notices/api/savedNoticeApi'
import { API_BASE, ApiError } from '../../../shared/api/httpClient'
import { handleAuthDemo } from '../../auth/api/demoAuthServer'
import { DEMO_COMPANY_ID } from '../../../shared/api/companyScope'
import { demoNoticeOf, handleNoticeDemo } from '../../notices/api/demoNoticeServer'
import { handlePreNoticeDemo, isDemoPreSpecNotice } from '../../notices/api/demoPreNoticeServer'
import { handleOperatorDemo } from '../../admin/api/demoOperatorServer'
import { handleCompanyDemo } from '../../company/api/demoCompanyServer'
import { demoStoreSnapshot } from '../../../app/store'
import type { MemberDirectoryEntry } from '../../auth/api/memberDirectoryApi'

/*
 * 시연(dev:demo) 가짜 서버(11-11): 참여 준비 · 저장 공고 API와 같은 응답을 이 브라우저 메모리에서 돌려준다.
 * 화면은 서버 회원과 같은 코드(ServerPreparationPage · ServerPreparationDialog · ServerNoticeActions)를 쓰고, 데이터 통로만 이것으로 바꾼다.
 * 처음 값은 예시 저장소(저장 · 준비 중 · 접수)에서 가져온다. 새로고침하면 예시 저장소 기준으로 다시 시작한다
 */
const COMPANY = DEMO_COMPANY_ID
const now = () => new Date().toISOString()
const scheduleNow = () => new Date(nowMs()).toISOString()
type Prep = { summary: PreparationSummary; items: PreparationItem[] }
type State = { saved: Map<string, string>; preps: Map<string, Prep> }
let state: State | null = null

function storeSeed() {
  try {
    const raw = JSON.parse(localStorage.getItem('sai42-wireframe2') ?? '{}')
    const s = raw.state ?? raw
    return { saved: (s.saved ?? ['n1', 'n9', 'n10']) as string[], preparing: (s.preparing ?? ['n1', 'n2', 'n7', 'n5']) as string[], submitted: (s.submitted ?? []) as string[] }
  } catch { return { saved: ['n1', 'n9', 'n10'], preparing: ['n1', 'n2', 'n7', 'n5'], submitted: [] } }
}
const noticeOf = (id: string) => demoNoticeOf(id)

function demoDirectory(): MemberDirectoryEntry[] {
  const user = demoStoreSnapshot()?.user
  if (!user) return []
  const members: MemberDirectoryEntry[] = [
    { userId: user.id, name: user.name, companyRole: user.role === '관리자' ? 'ADMIN' : 'MEMBER', me: true },
    { userId: 'demo-team-member', name: '예시 팀원', companyRole: 'MEMBER', me: false },
  ]
  return members.sort((a, b) => Number(b.companyRole === 'ADMIN') - Number(a.companyRole === 'ADMIN') || a.name.localeCompare(b.name))
}

function items(n: Notice): PreparationItem[] {
  return noticeDocuments(n).map((r, i) => ({
    itemId: `${n.id}-${requirementItemId(r)}`, itemKey: requirementItemId(r), itemType: r.type === 'CERTIFICATE' ? 'ELIGIBILITY_EVIDENCE' : 'SUBMISSION_DOCUMENT',
    title: r.label, description: null, required: !r.optional, requiredness: r.optional ? 'OPTIONAL' : 'MANDATORY', requirednessUnconfirmed: false, requiredCondition: null,
    dueAt: n.deadline ? `${n.deadline}T18:00:00+09:00` : null, status: 'UNCHECKED', checked: false, creationSource: 'NOTICE', submissionRequirementId: null,
    assigneeUserId: null, notApplicable: false, displayOrder: i, version: 0, documents: [],
  }))
}
function summarize(p: Prep): PreparationSummary {
  const required = p.items.filter(i => i.required && !i.notApplicable)
  return { ...p.summary, requiredCount: required.length, completedRequiredCount: required.filter(i => i.checked).length, version: p.summary.version + 1 }
}
function newPrep(n: Notice, status: PreparationStatus = 'IN_PROGRESS'): Prep {
  const detail = demoNoticeDetail(n)
  const prep: Prep = {
    summary: {
      preparationId: `prep-${n.id}`, noticeId: n.id, announcementId: n.id, noticeNo: n.bidNoticeNumber, title: n.title, organization: detail.organization, noticeCancelled: !!n.cancelled,
      currentNoticeVersionId: detail.currentVersionId, status, checklistVerificationStatus: 'NOT_VERIFIED', requiredCount: 0, completedRequiredCount: 0,
      reconfirmationCount: 0, startedAt: scheduleNow(), startedByUserId: null, closedAt: status === 'IN_PROGRESS' ? null : scheduleNow(), lifecycleSeq: 1, version: 0,
      noticeStatus: detail.status, noticeStatusReason: null, representativeDeadline: detail.representativeDeadline, corrected: !!detail.corrected,
    },
    items: items(n),
  }
  prep.summary = summarize(prep)
  return prep
}
function db(): State {
  if (state) return state
  const seed = storeSeed()
  state = { saved: new Map(), preps: new Map() }
  for (const id of seed.saved) if (noticeOf(id)) state.saved.set(id, scheduleNow())
  for (const id of seed.preparing) { const n = noticeOf(id); if (n) state.preps.set(`prep-${id}`, newPrep(n)) }
  for (const id of seed.submitted) { const n = noticeOf(id); if (n) state.preps.set(`prep-${id}`, newPrep(n, 'COMPLETED')) }
  return state
}
const refs = (noticeId: string) => [...db().preps.values()].filter(p => p.summary.noticeId === noticeId)
  .map(p => ({ preparationId: p.summary.preparationId, opportunityId: noticeId, status: p.summary.status, active: p.summary.status === 'IN_PROGRESS' }))
function savedView(noticeId: string, savedAt: string): SavedNotice {
  const d = demoNoticeDetail(noticeOf(noticeId)!)
  return { savedNoticeId: `saved-${noticeId}`, noticeId, savedAt, currentCompany: true, companyId: COMPANY, accessible: true,
    notice: { bidNoticeNumber: d.bidNoticeNumber, currentVersionId: d.currentVersionId, title: d.title, organization: d.organization, cancelled: d.status === 'CANCELLED', status: d.status, statusReason: null, representativeDeadline: d.representativeDeadline, corrected: !!d.corrected },
    preparations: refs(noticeId) }
}
const changed = (p: Prep, itemId?: string) => { p.summary = summarize(p); const item = itemId ? p.items.find(i => i.itemId === itemId) : undefined; return item ? { item, preparation: p.summary } : p.summary }

/** 요청 하나를 처리한다. 없는 주소면 undefined(진짜 서버로 보내지 않는다) */
function handle(method: string, path: string, body: Record<string, unknown>, query: URLSearchParams): unknown {
  // 공고 상세 · 분석 · 메모 · 읽음은 공고 쪽 가짜 서버가 처리한다
  // 사전규격 · 발주계획(11-12)
  const preNotice = handlePreNoticeDemo(method, path, query)
  if (preNotice !== undefined) return preNotice
  const notice = handleNoticeDemo(method, path, body)
  if (notice !== undefined) return notice
  // 운영자 API는 운영자 쪽 가짜 서버가 처리한다
  const operator = handleOperatorDemo(method, path, body, query)
  if (operator !== undefined) return operator
  const auth = handleAuthDemo(method, path, body)
  if (auth !== undefined) return auth
  const company = handleCompanyDemo(method, path, body)
  if (company !== undefined) return company
  const s = db()
  let m: RegExpMatchArray | null
  // 비밀번호 바꾸기(6.19A): 시연 계정 · 운영자 모두 같은 길. 시연에는 저장할 비밀번호가 없어 성공만 돌려준다(서버도 본문 없음)
  if (method === 'PUT' && path === '/users/me/password') return null
  // 내 약관 동의 기록(6.23): 이 브라우저에서 가입할 때 남긴 동의로 만든다. 예시 계정은 정해 둔 날짜
  if (method === 'GET' && path === '/users/me/consents') {
    const consent = demoStoreSnapshot()?.user?.consent
    const at = consent?.acceptedAt ?? '2026-10-14T10:20:00+09:00', version = consent?.version ?? '2026-10-23'
    const event = (policyType: string, title: string) => ({ policyDocumentVersionId: `demo-${policyType}`, policyType, version, title, decision: 'AGREED', occurredAt: at })
    return [event('TERMS', '서비스 이용약관'), event('PRIVACY', '개인정보 수집 · 이용 동의'), ...(!consent || consent.updates ? [event('EMAIL_NOTIFICATION', '알림 메일 수신 동의')] : [])]
  }
  // 회사 단위 필요 정보(BE3 §14): 시연은 예시 회사 질문(답하기 단추)이 같은 일을 해서 빈 묶음. 예시 질문을 서버 모양으로 옮기는 건 FE 계산 빼기 때
  if (method === 'GET' && /^\/companies\/[^/]+\/required-information$/.test(path)) return { profileVersion: null, items: [], unclassified: [] }
  if (method === 'GET' && path === `/companies/${COMPANY}/member-directory`) return demoDirectory()
  // 숨긴 공고(11-11): 시연에도 같은 길. 없으면 숨기기 단추가 '항목을 찾을 수 없습니다'를 띄웠음
  if (method === 'GET' && /^\/users\/me\/hidden-notices/.test(path) && !/hidden-notices\/[^/?]/.test(path)) return { items: [], nextCursor: null, hasNext: false }
  if ((m = path.match(/^\/users\/me\/hidden-notices\/([^/?]+)/))) {
    const id = decodeURIComponent(m[1])
    if (method === 'PUT') return { noticeId: id, companyId: COMPANY, hidden: true, hiddenAt: now(), created: true }
    if (method === 'DELETE') return { noticeId: id, companyId: COMPANY, hidden: false, released: true }
  }
  if (method === 'GET' && /^\/users\/me\/saved-notices/.test(path)) return { items: [...s.saved].filter(([id]) => noticeOf(id)).map(([id, at]) => savedView(id, at)), nextCursor: null, hasNext: false }
  if ((m = path.match(/^\/users\/me\/saved-notices\/([^/?]+)/))) {
    const id = decodeURIComponent(m[1])
    if (method === 'PUT') { s.saved.set(id, scheduleNow()); return { noticeId: id, saved: true, savedNoticeId: `saved-${id}`, companyId: COMPANY, created: true } }
    if (method === 'DELETE') { s.saved.delete(id); return { noticeId: id, saved: false, released: true } }
  }
  if (method === 'GET' && (m = path.match(/^\/notices\/([^/]+)\/user-state$/))) {
    const id = decodeURIComponent(m[1]), at = s.saved.get(id)
    return { noticeId: id, saved: !!at, savedNoticeId: at ? `saved-${id}` : null, savedAt: at ?? null, canSave: true, preparations: refs(id) }
  }
  // 사전규격 단계 예시 공고는 사전규격 탭(/pre-notices)으로 보낸다(11-12)
  if (method === 'GET' && path === '/notices') return { items: NOTICES.filter(n => !isDemoPreSpecNotice(n.stage)).filter(n => !query.get('keyword') || n.title.includes(query.get('keyword')!) || n.agency.includes(query.get('keyword')!)).map(n => ({ ...demoNoticeDetail(n), publishedAt: n.posted ? `${n.posted}T09:00:00+09:00` : null, unread: !demoStoreSnapshot()?.seen.includes(n.id), saved: s.saved.has(n.id) })), nextCursor: null, hasNext: false }
  if (method === 'GET' && /^\/companies\/[^/]+\/documents/.test(path)) return { items: [], nextCursor: null, hasNext: false }
  if ((m = path.match(/^\/companies\/[^/]+\/preparations(?:\/([^/]+))?(\/.*)?$/))) {
    const id = m[1] && decodeURIComponent(m[1]), rest = m[2] ?? ''
    // 내가 맡은 항목: 이 브라우저 계정이 담당인 항목을 진행 중인 준비에서 모은다
    if (id === 'assigned-items' && method === 'GET') {
      const user = demoStoreSnapshot()?.user, me = user?.id ?? user?.email
      return [...s.preps.values()].filter(p => p.summary.status === 'IN_PROGRESS').flatMap(p => p.items.filter(i => !!me && i.assigneeUserId === me).map(item => ({ preparationId: p.summary.preparationId, preparationStatus: p.summary.status, noticeTitle: p.summary.title, item })))
    }
    if (!id) {
      if (method === 'GET') return [...s.preps.values()].map(p => p.summary)
      if (method === 'POST') {
        const noticeId = String(body.noticeId), n = noticeOf(noticeId)
        if (!n) return undefined
        const existing = [...s.preps.values()].find(prep => prep.summary.noticeId === noticeId)
        const p = existing ?? newPrep(n)
        if (!existing) {
          p.summary.preparationId = crypto.randomUUID()
          p.summary.startedByUserId = demoStoreSnapshot()?.user?.id ?? null
          s.preps.set(p.summary.preparationId, p)
          if (!s.saved.has(noticeId)) s.saved.set(noticeId, scheduleNow())
        }
        return { ...p.summary, created: !existing, analyzedNoticeVersionId: p.summary.currentNoticeVersionId }
      }
    }
    const p = id ? s.preps.get(id) : undefined
    if (id && !rest && method === 'DELETE') {
      if (!p) throw new ApiError(404, 'RESOURCE_NOT_FOUND', '참여 준비를 찾을 수 없습니다.')
      const user = demoStoreSnapshot()?.user
      if (!user || (user.role !== '관리자' && user.id !== p.summary.startedByUserId)) {
        throw new ApiError(403, 'ROLE_NOT_ALLOWED', '준비를 시작한 사람이나 기업 관리자만 삭제할 수 있습니다.')
      }
      s.preps.delete(id)
      return { preparationId: id, noticeId: p.summary.noticeId }
    }
    if (!p) return undefined
    if (method === 'GET' && !rest) return { preparation: p.summary, items: p.items, latestVerification: null, requirementSource: 'EXTRACTED' } satisfies PreparationDetail
    if (method === 'POST' && rest === '/stop') { p.summary = { ...p.summary, status: 'STOPPED', closedAt: now() }; return changed(p) }
    if (method === 'POST' && rest === '/resume') { p.summary = { ...p.summary, status: 'IN_PROGRESS', closedAt: null }; return changed(p) }
    if (method === 'POST' && rest === '/document-suggestions') return []
    if (method === 'POST' && rest === '/submission-verifications') {
      p.summary = { ...p.summary, checklistVerificationStatus: 'VERIFIED', status: 'COMPLETED', closedAt: now() }
      const preparation = changed(p) as PreparationSummary
      return { verification: { verificationId: `ver-${p.summary.preparationId}`, noticeVersionId: p.summary.currentNoticeVersionId, verifiedAt: now(), verifiedByUserId: 'demo', noRequiredItemsConfirmed: !!body.noRequiredItemsConfirmed, requiredItemCount: preparation.requiredCount, hashSchemaVersion: 'demo', current: true }, reused: false, preparation }
    }
    if (method === 'POST' && rest === '/items') {
      const item: PreparationItem = { itemId: `${p.summary.preparationId}-user-${Date.now()}`, itemKey: 'user', itemType: (body.itemType as PreparationItem['itemType']) ?? 'OTHER', title: String(body.title ?? ''), description: (body.description as string) ?? null,
        required: !!body.required, requiredness: body.required ? 'MANDATORY' : 'OPTIONAL', requirednessUnconfirmed: false, requiredCondition: null, dueAt: (body.dueAt as string) ?? null, status: 'UNCHECKED', checked: false,
        creationSource: 'USER', submissionRequirementId: null, assigneeUserId: null, notApplicable: false, displayOrder: p.items.length, version: 0, documents: [] }
      p.items = [...p.items, item]
      return changed(p, item.itemId)
    }
    if ((m = rest.match(/^\/items\/([^/]+)(\/.*)?$/))) {
      const itemId = decodeURIComponent(m[1]), sub = m[2] ?? ''
      const item = p.items.find(i => i.itemId === itemId)
      if (!item) return undefined
      const set = (patch: Partial<PreparationItem>) => { p.items = p.items.map(i => i.itemId === itemId ? { ...i, ...patch, version: i.version + 1 } : i) }
      if (method === 'DELETE' && !sub) { p.items = p.items.filter(i => i.itemId !== itemId); p.summary = summarize(p); return p.summary }
      if (method === 'PATCH' && !sub) {
        const { version: _v, unassign, ...patch } = body as Record<string, unknown>
        void _v
        const assignee = patch.assigneeUserId ? demoDirectory().find(member => member.userId === patch.assigneeUserId) : null
        if (patch.assigneeUserId && !assignee) throw new ApiError(422, 'VALIDATION_ERROR', '같은 기업의 회원을 선택합니다.', { fieldErrors: [{ field: 'assigneeUserId', reason: '연결된 회원이 아닙니다.' }] })
        set({ ...(patch as Partial<PreparationItem>), ...(typeof patch.checked === 'boolean' ? { status: patch.checked ? 'CHECKED' : 'UNCHECKED' } : {}), ...(assignee ? { assigneeName: assignee.name, assigneeConnected: true } : {}), ...(unassign ? { assigneeUserId: null, assigneeName: null, assigneeConnected: null } : {}) })
        return changed(p, itemId)
      }
      if (method === 'POST' && sub === '/reconfirmation') { set({ checked: !!body.checked, status: body.checked ? 'CHECKED' : 'UNCHECKED' }); return changed(p, itemId) }
      if ((m = sub.match(/^\/documents\/([^/]+)$/))) {
        const documentId = decodeURIComponent(m[1])
        set({ documents: method === 'PUT' ? [...item.documents.filter(d => d.documentId !== documentId), { documentId, linkStatus: 'CONFIRMED', linkedAt: now() }] : item.documents.filter(d => d.documentId !== documentId) })
        return changed(p, itemId)
      }
    }
  }
  return undefined
}

/** api()가 쓰는 fetch 자리에 넣는다. 성공 응답 모양({ success, data })까지 서버와 같다 */
export const demoFetch: typeof fetch = async (input, init) => {
  // 서버 fetch처럼 취소된 요청은 AbortError로 끝낸다
  if (init?.signal?.aborted) throw new DOMException('Aborted', 'AbortError')
  const url = new URL(typeof input === 'string' ? input : input instanceof URL ? input.href : input.url, location.origin)
  const base = new URL(API_BASE, location.origin).pathname.replace(/\/$/, '')
  const path = url.pathname.startsWith(base) ? url.pathname.slice(base.length) : url.pathname
  let body: Record<string, unknown> = {}
  try { body = typeof init?.body === 'string' ? JSON.parse(init.body) : {} } catch { /* 본문 없음 */ }
  let data: unknown
  // 시연 처리기가 서버와 같은 오류(ApiError)를 던지면 서버 오류 응답 모양으로 돌려준다
  try { data = await handle((init?.method ?? 'GET').toUpperCase(), path, body, url.searchParams) } catch (error) {
    if (!(error instanceof ApiError)) throw error
    return new Response(JSON.stringify({ success: false, error: { code: error.code, message: error.message } }), { status: error.status, headers: { 'Content-Type': 'application/json' } })
  }
  // 첨부 파일 보기(11-12): 파일은 JSON 봉투 없이 그대로
  if (data instanceof Blob) return new Response(data, { status: 200, headers: { 'Content-Type': data.type } })
  if (data === undefined) return new Response(JSON.stringify({ success: false, error: { code: 'NOT_FOUND', message: '시연 데이터에 없는 항목입니다.' } }), { status: 404, headers: { 'Content-Type': 'application/json' } })
  return new Response(JSON.stringify({ success: true, data, warnings: [] }), { status: 200, headers: { 'Content-Type': 'application/json' } })
}
