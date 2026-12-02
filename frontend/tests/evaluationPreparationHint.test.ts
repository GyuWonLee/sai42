import assert from 'node:assert/strict'
import test from 'node:test'
import { preparationHint } from '../src/features/notices/lib/analysisEvidence'

test('준비 필요 평가 항목은 이름으로 준비물과 발급·작성 위치를 안내한다', () => {
  assert.match(preparationHint('경영상태')?.what ?? '', /신용평가등급 확인서/)
  assert.match(preparationHint('경영상태')?.where ?? '', /신용평가기관/)
  assert.match(preparationHint('가격 평가')?.what ?? '', /입찰 금액/)
  assert.match(preparationHint('가격 평가')?.where ?? '', /나라장터/)
  assert.match(preparationHint('유사 사업 수행 실적')?.what ?? '', /실적증명서/)
  assert.match(preparationHint('투입 인력의 적정성')?.where ?? '', /한국소프트웨어산업협회/)
  assert.equal(preparationHint('추가 제안'), null)
  // 낱말 하나에 걸려 다른 서류를 안내하지 않는다
  assert.doesNotMatch(preparationHint('장애 대응 계획')?.what ?? '', /기업 확인서/)
  assert.doesNotMatch(preparationHint('사용자 인증 구현')?.what ?? '', /인증서/)
  // 기업 유형마다 서류와 발급처가 맞아야 한다
  assert.match(preparationHint('장애인기업 우대')?.what ?? '', /장애인기업 확인서/)
  assert.match(preparationHint('장애인기업 우대')?.where ?? '', /SMPP에서 신청·출력/)
  assert.match(preparationHint('여성기업 가점')?.where ?? '', /SMPP에서 신청·출력/)
  assert.match(preparationHint('예비사회적기업 우대')?.what ?? '', /예비사회적기업 지정서/)
  // 실제 평가표 표현: 예비를 제외하면 인증서만, 둘 다 허용하면 둘 다 안내
  assert.equal(preparationHint('사회적 기업(* 예비 사회적기업 미인정)')?.what, '사회적기업 인증서')
  assert.equal(preparationHint('(예비)사회적기업 우대')?.what, '사회적기업 인증서 또는 예비사회적기업 지정서')
  // 제외 조건을 먼저 보고, 연결어 양쪽에 두 유형이 모두 있을 때만 두 서류를 안내한다
  assert.equal(preparationHint('사회적기업, 예비사회적기업 미인정')?.what, '사회적기업 인증서')
  assert.equal(preparationHint('예비사회적기업 또는 사회적협동조합')?.what, '예비사회적기업 지정서')
  assert.equal(preparationHint('사회적기업 또는 예비사회적기업 우대')?.what, '사회적기업 인증서 또는 예비사회적기업 지정서')
  assert.equal(preparationHint('사회적기업(예비사회적기업 포함)')?.what, '사회적기업 인증서 또는 예비사회적기업 지정서')
  assert.doesNotMatch(preparationHint('협력사 상생협력 추진 계획')?.what ?? '', /중소기업 확인서/)
  assert.match(preparationHint('사회적기업 우대')?.what ?? '', /사회적기업 인증서/)
  assert.match(preparationHint('중소기업 우대')?.where ?? '', /중소기업현황정보시스템/)
  // 인증·가격은 실제로 평가하는 표현만
  assert.match(preparationHint('ISO 인증 보유')?.what ?? '', /인증서/)
  assert.match(preparationHint('ISO 9001 인증')?.what ?? '', /인증서/)
  assert.doesNotMatch(preparationHint('공동인증서 로그인 구현')?.what ?? '', /인증서 사본/)
  assert.doesNotMatch(preparationHint('ISO 8601 날짜 형식 준수')?.what ?? '', /인증서 사본/)
  assert.doesNotMatch(preparationHint('비가격 평가')?.what ?? '', /입찰 금액/)
  assert.match(preparationHint('입찰 가격 평가')?.what ?? '', /입찰 금액/)
  assert.doesNotMatch(preparationHint('사업 관리 조직')?.what ?? '', /재직/)
  assert.equal(preparationHint(null), null)
})

test('예비사회적기업 제외 조건은 남은 평가 대상의 서류를 안내한다', () => {
  const certified = preparationHint('사회적기업(예비사회적기업은 제외)')
  assert.equal(certified?.what, '사회적기업 인증서')
  assert.match(certified?.where ?? '', /예비사회적기업은 인정되지 않습니다/)
  assert.deepEqual(preparationHint('중소기업 우대(예비사회적기업 제외)'), preparationHint('중소기업 우대'))
  assert.equal(preparationHint('중소기업(예비사회적기업 제외) 우대')?.what, '중소기업 확인서')
  assert.equal(preparationHint('사회적협동조합 우대(예비사회적기업 미인정)'), null)
  assert.equal(preparationHint('예비사회적기업을 인정하지 않음'), null)
  assert.equal(preparationHint('예비사회적기업 인정 안내')?.what, '예비사회적기업 지정서')
  assert.equal(preparationHint('(예비)사회적기업 우대(예비사회적기업은 불인정)')?.what, '사회적기업 인증서')
  assert.equal(preparationHint('사회적기업 또는 예비사회적기업(단, 예비사회적기업 제외)')?.what, '사회적기업 인증서')
})
