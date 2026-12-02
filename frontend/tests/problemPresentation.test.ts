import test from 'node:test'
import assert from 'node:assert/strict'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { ApiError } from '../src/shared/api/httpClient'
import { problemPresentation, UserFacingError } from '../src/shared/api/problemPresentation'
import ApiProblem from '../src/shared/ui/ApiProblem'

const fallback = '준비 내용을 불러오지 못했습니다. 다시 시도해 주세요.'

test('서버 오류와 알 수 없는 오류는 내부 메시지 대신 작업 안내만 노출한다', () => {
  for (const error of [new ApiError(500, 'INTERNAL', 'SQL connection failed /internal/path'), new Error('TypeError: fetch failed')]) {
    assert.deepEqual(problemPresentation(error, fallback), { message: fallback, details: [] })
    const html = renderToStaticMarkup(createElement(ApiProblem, { error, fallbackMessage: fallback, retry: () => {} }))
    assert.match(html, /role="alert"/)
    assert.match(html, /다시 불러오기/)
    assert.doesNotMatch(html, /SQL|internal|TypeError|fetch failed/)
  }
})

test('권한·만료·충돌·갱신 제한은 실제 필요한 안내로 남긴다', () => {
  for (const [status, text] of [[0, '연결이 원활하지'], [401, '다시 로그인'], [403, '권한이 없습니다'], [409, '현재 상태'], [412, '다른 변경 사항'], [429, '잠시 기다려야']] as const) {
    assert.ok(problemPresentation(new ApiError(status, '', 'raw'), fallback).message.includes(text))
  }
  assert.match(problemPresentation(new ApiError(403, 'COMPANY_ACCESS_DENIED', 'raw'), fallback).message, /회사 연결/)
  assert.match(problemPresentation(new ApiError(412, 'NOTICE_VERSION_CHANGED', 'raw'), fallback).message, /최신 공고/)
})

test('입력 오류는 고칠 수 있는 필드 안내만 중복 없이 제공한다', () => {
  const error = new ApiError(422, 'VALIDATION', 'bean validation failed', { fieldErrors: [
    { field: 'title', reason: 'NotBlank on preparationItem.title' },
    { field: 'title', reason: 'Size exceeded' },
    { field: 'dueAt', reason: 'DateTimeParseException' },
    { field: 'internalKey', reason: 'Do not expose raw details' },
  ] })
  const copy = problemPresentation(error, fallback)
  assert.equal(copy.message, '입력 내용을 확인해 주세요.')
  assert.equal(copy.details.length, 2)
  assert.ok(copy.details.some(detail => detail.includes('항목 이름')))
  assert.ok(copy.details.some(detail => detail.includes('항목 기한')))
  assert.doesNotMatch(JSON.stringify(copy), /NotBlank|internalKey|ParseException|raw details/)
})

test('프론트에서 작성한 파일 조작 안내는 그대로 보존한다', () => {
  const message = '화면에서 볼 수 없는 형식입니다. 원본을 다운로드해 확인해 주세요.'
  assert.equal(problemPresentation(new UserFacingError(message), fallback).message, message)
  assert.equal(problemPresentation(new Error(message), fallback).message, fallback)
})

test('공고·준비 외 화면은 명시적으로 적용하기 전까지 기존 출력 계약을 유지한다', () => {
  const error = new ApiError(422, 'VALIDATION', '기존 화면 안내', { fieldErrors: [{ field: 'companyName', reason: '회사 이름을 입력해 주세요.' }] })
  const html = renderToStaticMarkup(createElement(ApiProblem, { error }))
  assert.match(html, /기존 화면 안내/)
  assert.match(html, /회사 이름을 입력해 주세요/)
})
