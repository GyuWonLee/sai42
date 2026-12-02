import test from 'node:test'
import assert from 'node:assert/strict'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { createMemberDirectoryApi, type MemberDirectoryEntry } from '../src/features/auth/api/memberDirectoryApi'
import { preparationAssignee, type AssigneeItem } from '../src/features/preparation/lib/preparationAssignee'
import PreparationAssignee from '../src/features/preparation/components/PreparationAssignee'
import type { MemberDirectory } from '../src/features/preparation/model/useMemberDirectory'
import { ApiError } from '../src/shared/api/httpClient'

const members: MemberDirectoryEntry[] = [
  { userId: 'admin-user', name: '홍관리', companyRole: 'ADMIN', me: false },
  { userId: 'my-user', name: '가회원', companyRole: 'MEMBER', me: true },
  { userId: 'other-user', name: '나회원', companyRole: 'MEMBER', me: false },
]
const directory: MemberDirectory = { members, loaded: true, loading: false, error: null, reload: () => undefined }
const item: AssigneeItem = { assigneeUserId: 'other-user', assigneeName: '옛 표시 이름', assigneeConnected: true, version: 7 }
const render = (entry: AssigneeItem, state = directory) => renderToStaticMarkup(createElement(PreparationAssignee, { item: entry, userId: 'my-user', directory: state, disabled: false, update: async () => true }))

test('회원 선택 목록은 관리자용 /members 대신 6.8B 배열을 한 번 받아 서버 순서를 유지한다', async () => {
  const calls: { path: string; signal: AbortSignal | null | undefined }[] = []
  const controller = new AbortController()
  const client = createMemberDirectoryApi(async (url, init) => { calls.push({ path: String(url), signal: init?.signal }); return new Response(JSON.stringify({ success: true, data: members, warnings: [] })) })
  assert.deepEqual(await client.list('company/a', controller.signal), members)
  assert.deepEqual(calls, [{ path: '/api/v1/companies/company%2Fa/member-directory', signal: controller.signal }])
  const html = render(item)
  assert.match(html, /담당자 선택: 나회원/)
  assert.match(render({ ...item, assigneeUserId: 'admin-user' }), /홍관리 · 관리자/)
  assert.match(render({ ...item, assigneeUserId: 'my-user' }), /가회원 \(나\)/)
  assert.doesNotMatch(html, /value="memberId"|email|내가 담당|다른 팀원 담당/)
})

test('현재 회원은 목록 이름·나 표시, 목록에 없는 담당자는 assigneeName으로 표시한다', () => {
  assert.equal(preparationAssignee(item, members, 'my-user').label, '나회원')
  assert.equal(preparationAssignee({ ...item, assigneeUserId: 'my-user' }, members, 'my-user').label, '가회원 (나)')
  assert.equal(preparationAssignee(item, [], 'my-user').label, '옛 표시 이름')
  assert.equal(preparationAssignee({ ...item, assigneeName: null }, [], 'my-user').label, '이름 확인 필요')
  assert.equal(preparationAssignee({ ...item, assigneeUserId: null }, members, 'my-user').label, '담당자 없음')
})

test('떠난·탈퇴 담당자의 이력 이름은 보존하되 현재 담당자로 선택하지 않는다', () => {
  for (const name of ['이전 회원', '탈퇴한 회원']) {
    const former = { ...item, assigneeConnected: false, assigneeName: name }
    assert.deepEqual(preparationAssignee(former, members, 'my-user'), { departed: true, name, label: '담당자 없음', currentId: '' })
    const html = render(former)
    assert.match(html, new RegExp(`이전 담당자: ${name}`))
    assert.match(html, /담당자 지정/)
    assert.doesNotMatch(html, /담당 해제/)
    assert.equal(former.assigneeUserId, 'other-user')
  }
})

test('목록 로딩·403·빈 목록에서는 임의의 내 계정을 선택하거나 담당자를 변경하지 않는다', async () => {
  const error = new ApiError(403, 'COMPANY_ACCESS_DENIED', 'denied')
  const client = createMemberDirectoryApi(async () => new Response(JSON.stringify({ success: false, error: { code: error.code, message: error.message } }), { status: 403 }))
  await assert.rejects(client.list('other-company'), cause => cause instanceof ApiError && cause.status === 403)
  for (const state of [{ ...directory, members: [], loaded: false, loading: true }, { ...directory, members: [], loaded: false, error }, { ...directory, members: [] }]) {
    const html = render({ ...item, assigneeUserId: null }, state)
    assert.match(html, /role="combobox"[^>]*disabled=""|disabled=""[^>]*role="combobox"/)
    assert.match(html, /<button[^>]*disabled=""[^>]*>담당자 지정/)
    assert.doesNotMatch(html, /value="my-user"/)
  }
})

test('이름은 HTML로 해석하지 않고 텍스트로 표시한다', () => {
  const html = render({ ...item, assigneeConnected: false, assigneeName: '<script>이전 회원</script>' })
  assert.doesNotMatch(html, /<script>/)
  assert.match(html, /&lt;script&gt;/)
})
