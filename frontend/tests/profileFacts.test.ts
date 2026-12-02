import assert from 'node:assert/strict'
import { test } from 'node:test'
import { EXAMPLE_PROFILE } from '../src/features/company/data/profilePreview'
import { basicFacts, legalNameOf, staffFacts } from '../src/features/company/lib/profileFacts'
import type { ProfileView } from '../src/features/company/api/profileApi'

test('시연용 가짜 응답도 서버 응답과 같은 변환을 거쳐 예전 예시 화면 값이 된다', () => {
  const basic = Object.fromEntries(basicFacts(EXAMPLE_PROFILE).map(b => [b.label, b.value]))
  assert.deepEqual(basic, {
    회사명: '주식회사 포티투마루', 영문명: '42Maru Inc.', 대표자: '김동환', 설립일: '2015년 10월 22일', 법인등록번호: '110111-5874816', '상장 구분': '비상장',
    '기업 규모': '중소기업', 본사: '서울특별시 서초구 신반포로 310', '본사 지역': '서울특별시', 지사: '', 홈페이지: 'www.42maru.ai', '사업자 상태': '계속사업자', '과세 유형': '일반과세자',
  })
  const [employees, sw] = staffFacts(EXAMPLE_PROFILE)
  assert.equal(employees.value, '70명')
  assert.equal(employees.srcLabel, '나라장터 등록 인원')
  assert.equal(sw.value, '')
  assert.equal(sw.unit, '명')
  assert.equal(legalNameOf(EXAMPLE_PROFILE), '주식회사 포티투마루')
})

test('직원 수는 출처나 충돌 값과 관계없이 employeeCount의 대표값과 basis를 따른다', () => {
  const section = EXAMPLE_PROFILE.sections[1]
  const [nps, representative] = section.items
  const workforce = (items: typeof section.items) => staffFacts({ ...EXAMPLE_PROFILE, sections: [{ ...section, items }] })[0]
  for (const [basis, label] of [['SELF_REPORTED', '회사 직접 입력'], ['NPS_SUBSCRIBER', '국민연금 가입자 수'], ['G2B_REGISTERED', '나라장터 등록 인원']]) {
    const employee = workforce([nps, { ...representative, value: { count: 0, basis }, conflict: { code: 'PUBLIC_REQUIRED', otherValue: { count: 99 }, otherSourceLabel: '다른 출처' } }])
    assert.equal(employee.userValue ?? employee.value, '0명')
    assert.equal(employee.srcLabel, label)
  }
  assert.equal(workforce([nps]).value, '')
  assert.equal(workforce([nps]).field, 'employeeCount')
})

test('국민연금 값이 없으면 나라장터 등록 인원, 모르는 출처 · 값 모양도 글자로 바꾼다', () => {
  const view: ProfileView = {
    ...EXAMPLE_PROFILE,
    sections: [
      { code: 'BASIC', items: [
        { ...EXAMPLE_PROFILE.sections[0].items[0], field: 'headquartersAddress', value: { address: '서울특별시 서초구 신반포로 310 (반포동)', detail: '3층', postalCode: '06533' } },
        { ...EXAMPLE_PROFILE.sections[0].items[0], field: 'listingStatus', value: { code: 'E', name: '기타' } },
      ], missing: [{ field: 'companySize', reason: 'SOURCE_NOT_PROVIDED' }], sources: [] },
      { code: 'WORKFORCE', items: [{ ...EXAMPLE_PROFILE.sections[1].items[1] }], missing: [], sources: [] },
    ],
  }
  const basic = basicFacts(view)
  assert.equal(basic.find(b => b.label === '본사')?.value, '서울특별시 서초구 신반포로 310 (반포동) 3층')
  assert.equal(basic.find(b => b.label === '상장 구분')?.value, '기타')
  assert.equal(basic.find(b => b.label === '기업 규모')?.value, '')
  assert.equal(staffFacts(view)[0].value, '70명')
  assert.equal(staffFacts(view)[0].src, 'g2b')
})
