import { changeName, changePassword, listMembers, listRemovedMembers, removeMember, restoreMember, transferAdmin, withdraw, type MemberView, type RemovedMemberView } from '../../auth/api/memberApi'
import { decideJoinRequest, listPendingJoinRequests, toTeamRequest } from '../../auth/api/joinRequestApi'
import { isCompanyAdmin, joinRequestsOf, teamOf, type JoinRequest, type TeamUser } from './team'
import { DEMO_MODE } from '../../../shared/api/httpClient'

/*
 * 설정 > 팀원(11-11): 화면은 하나, 데이터 통로만 둘. 서버 회원은 API 6.5 · 6.7 · 6.8 · 6.19,
 * 시연은 같은 응답 모양을 이 브라우저 메모리에 둔다(새로고침하면 처음 예시로).
 */
export type TeamGateway = {
  members: () => Promise<MemberView[]>
  removed: () => Promise<RemovedMemberView[]>
  remove: (memberId: string, version: number) => Promise<unknown>
  restore: (memberId: string) => Promise<unknown>
  transfer: (body: { targetMemberId: string; reason?: string; version: number }) => Promise<{ transferredAt: string }>
  withdraw: (password: string) => Promise<unknown>
  /** 계정 설정(API 6.19A): 이름 · 비밀번호 변경 */
  rename: (name: string) => Promise<unknown>
  changePassword: (current: string, next: string) => Promise<unknown>
  requests: () => Promise<JoinRequest[]>
  decide: (requestId: string, body: { decision: 'APPROVE' | 'REJECT'; reason?: string; version: number }) => Promise<unknown>
}

export function serverTeam(companyId: string): TeamGateway {
  return {
    members: () => listMembers(companyId),
    removed: () => listRemovedMembers(companyId),
    remove: (memberId, version) => removeMember(companyId, memberId, version),
    restore: memberId => restoreMember(companyId, memberId),
    transfer: body => transferAdmin(companyId, body).then(({ data }) => data),
    withdraw: password => withdraw(password),
    rename: name => changeName(name),
    changePassword: (current, next) => changePassword(current, next),
    requests: () => listPendingJoinRequests(companyId).then(({ data }) => data.items.map(toTeamRequest)),
    decide: (requestId, body) => decideJoinRequest(companyId, requestId, body),
  }
}

type DemoTeam = { members: MemberView[]; removed: RemovedMemberView[]; requests: JoinRequest[] }
const demoTeams = new Map<string, DemoTeam>()
const at = (day: string) => `${day}T00:00:00+09:00`

export function demoTeam(user: TeamUser): TeamGateway {
  const key = `${user?.email ?? ''}:${user?.example === false ? 'new' : 'example'}`
  const team = () => {
    let state = demoTeams.get(key)
    if (!state) {
      const me = user?.email
      state = {
        members: teamOf(user).map(m => ({ memberId: m.email, name: m.name, email: m.email, companyRole: (m.email === me ? isCompanyAdmin(user) : m.role === '관리자') ? 'ADMIN' : 'MEMBER', joinedAt: at(m.joined), domainVerified: true, version: 0 })),
        removed: [],
        requests: joinRequestsOf(user).map((r, i) => ({ ...r, requestId: r.requestId ?? `demo-request-${i}`, version: r.version ?? 0 })),
      }
      demoTeams.set(key, state)
    }
    return state
  }
  return {
    members: async () => team().members,
    removed: async () => team().removed,
    remove: async memberId => {
      const t = team(), m = t.members.find(x => x.memberId === memberId)
      if (!m) return
      const now = new Date()
      t.members = t.members.filter(x => x !== m)
      t.removed = [...t.removed, { memberId, name: m.name, email: m.email, removedAt: now.toISOString(), restorableUntil: new Date(now.getTime() + 7 * 864e5).toISOString(), restorable: true }]
      demoTeams.set(key, t)
    },
    restore: async memberId => {
      const t = team(), r = t.removed.find(x => x.memberId === memberId)
      if (!r) return
      t.removed = t.removed.filter(x => x !== r)
      t.members = [...t.members, { memberId, name: r.name, email: r.email, companyRole: 'MEMBER', joinedAt: new Date().toISOString(), domainVerified: true, version: 0 }]
    },
    transfer: async ({ targetMemberId }) => {
      const t = team()
      t.members = t.members.map(m => ({ ...m, companyRole: m.memberId === targetMemberId ? 'ADMIN' : m.email === user?.email ? 'MEMBER' : m.companyRole, version: m.version + 1 }))
      return { transferredAt: new Date().toISOString() }
    },
    withdraw: async () => { demoTeams.delete(key) },
    // 시연: 이름은 화면 계정에만 바꾸고(store), 비밀번호는 저장하지 않는다
    rename: async () => undefined,
    changePassword: async () => undefined,
    requests: async () => team().requests,
    decide: async (requestId, { decision }) => {
      const t = team(), r = t.requests.find(x => x.requestId === requestId)
      t.requests = t.requests.filter(x => x !== r)
      if (r && decision === 'APPROVE') t.members = [...t.members, { memberId: r.email, name: r.name, email: r.email, companyRole: 'MEMBER', joinedAt: new Date().toISOString(), domainVerified: r.domainVerified, version: 0 }]
    },
  }
}

const none = () => Promise.reject(new Error('회사 연결 뒤에 쓸 수 있습니다'))
const noCompanyTeam: TeamGateway = { members: async () => [], removed: async () => [], requests: async () => [], remove: none, restore: none, transfer: none, withdraw: password => withdraw(password), rename: name => changeName(name), changePassword: (current, next) => changePassword(current, next), decide: none }

/** 팀원 데이터 통로 고르기(11-11): 화면은 이 함수만 부른다. server: 서버 API를 쓰는지(바뀐 뒤 계정 정보를 다시 받을지) */
export function teamGatewayFor(user: TeamUser, companyId: string | null | undefined): TeamGateway & { server: boolean } {
  if (!DEMO_MODE && companyId) return { ...serverTeam(companyId), server: true }
  // 서버 회원인데 아직 회사가 없으면 예시 팀원을 섞지 않고 빈 목록
  if (!DEMO_MODE) return { ...noCompanyTeam, server: true }
  return { ...demoTeam(user), server: false }
}
