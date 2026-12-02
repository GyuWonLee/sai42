import assert from 'node:assert/strict'
import test from 'node:test'
import { CONSENT_VERSION, hasRequiredConsents, signupConsentRecord } from '../src/features/auth/lib/signupConsent'

test('선택 동의가 있어도 필수 동의가 빠지면 가입 동의 기록을 만들지 않는다', () => {
  for (const value of [
    { service: false, privacy: false, updates: true },
    { service: true, privacy: false, updates: true },
    { service: false, privacy: true, updates: true },
  ]) {
    assert.equal(hasRequiredConsents(value), false)
    assert.equal(signupConsentRecord(value), null)
  }
})

test('선택 수신에 동의하지 않아도 가입할 수 있고 거부한 선택과 버전을 보존한다', () => {
  const value = { service: true, privacy: true, updates: false }
  const at = '2026-10-23T01:00:00.000Z'
  const record = signupConsentRecord(value, at)
  assert.deepEqual(record, { ...value, acceptedAt: at, version: CONSENT_VERSION })
  value.service = false
  assert.equal(record?.service, true, '가입 이후 화면 값을 바꿔도 당시 동의 기록은 유지한다')
})
