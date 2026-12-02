import assert from 'node:assert/strict'
import test from 'node:test'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import NoticeRestrictions from '../src/features/notices/components/NoticeRestrictions'
import { createNoticeApi, type NoticeApiDetail, type NoticeRestriction, type NoticeRestrictionItem } from '../src/features/notices/api/noticeApi'
import { createNoticePreview } from '../src/features/notices/data/noticeApiPreview'

const item = (name: string, code: string | null = null): NoticeRestrictionItem => ({
  limitNo: '1', name, code, raw: code ? `${name}/${code}` : name, parseStatus: 'SUCCEEDED',
})
const license = (groupId: string, items: NoticeRestrictionItem[]): NoticeRestriction => ({
  type: 'LICENSE', groupId, operatorWithinGroup: 'OR', reviewRequired: false, apiOperation: 'getBidPblancListInfoLicenseLimit', items,
})
const region: NoticeRestriction = { type: 'REGION', groupId: 'region', operatorWithinGroup: 'OR', reviewRequired: false,
  apiOperation: 'getBidPblancListInfoPrtcptPsblRgn', items: [item('광주광역시'), item('전라남도')] }
const render = (restrictions: NoticeRestriction[], originalUrl: string | null = null) => renderToStaticMarkup(createElement(NoticeRestrictions, { restrictions, originalUrl }))

test('7.2의 면허 그룹을 합치지 않고 그룹 안은 OR, 그룹끼리는 AND로 읽을 수 있다', () => {
  const html = render([license('license/1', [item('판매사업', '4617'), item('충전사업', '4615')]), license('license/2', [item('추가 업종', '0001')]), region])
  assert.equal((html.match(/role="group"/g) ?? []).length, 3)
  assert.equal((html.match(/>또는</g) ?? []).length, 2)
  assert.equal((html.match(/>그리고</g) ?? []).length, 2)
  assert.match(html, /면허·업종 제한 1/)
  assert.match(html, /면허·업종 제한 2/)
  assert.match(html, /코드 4617/)
  assert.doesNotMatch(html, /충족|적합도|100%/)
})

test('미해석 원문을 보존하고 불명확한 그룹의 결합을 확정하지 않는다', () => {
  const ambiguous = { ...license('license/UNKNOWN', [item('기록된 업종'), { limitNo: '2', name: null, code: null, raw: '원문 첫 줄\n<추가 조건> 및 예외 확인', parseStatus: 'FAILED' as const }]), reviewRequired: true }
  const html = render([ambiguous, { ...region, items: [item('광주광역시')] }])
  assert.match(html, /원문 확인 필요/)
  assert.match(html, /원문 첫 줄\n&lt;추가 조건&gt; 및 예외 확인/)
  assert.match(html, /결합 확인 필요/)
  assert.doesNotMatch(html, />또는<|>그리고<|FAILED|<추가 조건>/)
})

test('reviewRequired 또는 미해석 항목이 있으면 정상 이름이 있어도 확인 표시를 유지한다', () => {
  for (const group of [
    { ...license('license/UNKNOWN', [item('업종 A'), item('업종 B')]), reviewRequired: true },
    { ...license('license/1', [item('업종 A'), item('업종 B')]), operatorWithinGroup: null },
    license('license/1', [{ ...item('사용하지 않을 이름'), raw: '미해석 원문', parseStatus: 'FAILED' }]),
  ]) {
    const html = render([group])
    assert.match(html, /원문 확인 필요/)
    assert.doesNotMatch(html, />또는<|사용하지 않을 이름/)
  }
})

test('빈 배열·빈 그룹·한 종류만 제공된 경우를 제한 없음이나 전국으로 표시하지 않는다', () => {
  for (const groups of [[], [license('license/1', [])], [license('license/1', [item('업종 A')])]]) {
    const html = render(groups)
    assert.match(html, /면허·업종 제한/)
    assert.match(html, /참가 가능 지역/)
    assert.match(html, /확인 필요/)
    assert.doesNotMatch(html, /제한 없음|전국|충족|>그리고</)
  }
})

test('원문은 유효한 http(s) 링크가 있는 경우만 제공한다', () => {
  assert.match(render([region], 'https://www.g2b.go.kr/'), /href="https:\/\/www.g2b.go.kr\/"/)
  assert.doesNotMatch(render([region], null), /href=/)
  assert.doesNotMatch(render([region], 'javascript:alert(1)'), /href=/)
})

test('상세 API의 그룹·원문·검토 여부를 그대로 전달하고 예시에도 세 상태를 구분한다', async () => {
  const id = '00000000-0000-4000-8000-000000000001'
  const fixture: NoticeApiDetail = await createNoticePreview('restrictions-review').detail(id)
  const api = createNoticeApi({ fetcher: async () => new Response(JSON.stringify({ success: true, data: fixture })) })
  const detail = await api.detail(id)
  assert.deepEqual(detail.restrictions, fixture.restrictions)
  assert.equal(detail.restrictions[1].reviewRequired, true)
  assert.equal((await createNoticePreview('restrictions').detail(id)).restrictions.length, 2)
  assert.deepEqual((await createNoticePreview().detail(id)).restrictions, [])
})
