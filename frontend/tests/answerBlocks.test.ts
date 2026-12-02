import assert from 'node:assert/strict'
import test from 'node:test'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { AnswerText } from '../src/features/chat/components/AnswerText'
import { answerBlocks, cleanAnswerText } from '../src/features/chat/lib/answerBlocks'

test('answer text becomes conclusion, labelled list and next step without evidence IDs', () => {
  const text = [
    '보완의 핵심은 수행계획과 과업 적합성 근거를 구체화하는 것입니다.',
    '',
    '• 보안: 저장·전송 암호화를 구체화하세요. [evidence: notice-section:c76691f0deb3bc790eb79e0593bd8a86e992cc7a]',
    '• 확인 필요: 평가 불가 항목 1개(10점)가 있습니다. [evidence: analysis-summary:01a1db3e-5781-7005-a573-9617f220042a]',
    '- 일정은 착수 후 30일 이내 제출',
    '',
    '다음 할 일: 요구사항별 담당자·일정을 정리하세요.',
  ].join('\n')
  assert.deepEqual(answerBlocks(text), [
    { kind: 'paragraph', text: '보완의 핵심은 수행계획과 과업 적합성 근거를 구체화하는 것입니다.' },
    { kind: 'list', items: [
      { label: '보안', text: '저장·전송 암호화를 구체화하세요.' },
      { label: '확인 필요', text: '평가 불가 항목 1개(10점)가 있습니다.' },
      { text: '일정은 착수 후 30일 이내 제출' },
    ] },
    { kind: 'next', text: '요구사항별 담당자·일정을 정리하세요.' },
  ])
})

test('비교표와 번호 목록은 원래 열과 번호를 보존하고 일반 문장의 수직선은 텍스트로 남긴다', () => {
  const body = [
    '다음 두 서류를 확인하세요.', '2. 사업자등록증', '4) 제안서', '- 사본 가능',
    '서류 | 부수', ':--- | ---:', '제안서 | 2부', '원본 \\| 사본 | 1부',
    '제출 | 2026. 11. 17. | 17시', '다음 할 일: 담당자에게 전달',
  ].join('\n')
  const html = renderToStaticMarkup(createElement(AnswerText, { text: body }))
  assert.match(html, /<ol[^>]*><li value="2">사업자등록증<\/li><li value="4">제안서/)
  assert.match(html, /<ul[^>]*><li>사본 가능/)
  assert.match(html, /<th scope="col">서류<\/th><th scope="col">부수/)
  assert.match(html, /<td>원본 \| 사본<\/td><td>1부/)
  assert.match(html, /<p>제출 \| 2026. 11. 17. \| 17시<\/p>/)
  assert.doesNotMatch(renderToStaticMarkup(createElement(AnswerText, { text: 'A | B\nC | D' })), /<table/)
})

test('내부 ID와 출력 필드는 숨기되 사람이 읽을 문서 인용과 답변은 남긴다', () => {
  const id = 'analysis-condition:01a1db3e-5781-7005-a573-9617f220042a:2'
  const lines = [
    '제안서 2부를 제출하세요. [evidence_ids: ["' + id + '"]]',
    '• 확인할 일 (근거: 입찰공고문 4쪽)', 'evidence: ' + id,
    'evidenceIds: ["abc"]', 'toolOutcomes: {"status":"OK"}', '업무용 Evidence.pdf를 참고하세요.',
    '제출 방법 [evidence: ' + id, '다음 할 일: 방문 제출',
  ]
  const expected = ['제안서 2부를 제출하세요.', '• 확인할 일 (근거: 입찰공고문 4쪽)', '업무용 Evidence.pdf를 참고하세요.', '제출 방법', '다음 할 일: 방문 제출']
  assert.deepEqual(cleanAnswerText(lines.join('\n')).split('\n').filter(Boolean), expected)
  assert.deepEqual(answerBlocks(JSON.stringify({ text: '제안서 2부', evidenceIds: [id], screens: [] })), [{ kind: 'paragraph', text: '제안서 2부' }])
  assert.deepEqual(answerBlocks('{"toolOutcomes":{"status":"OK"}}'), [])
  assert.equal(cleanAnswerText('요청 서류\nevidence: [\n  {"title":"내부용 [코드]","id":"원시 값"}\n]\n접수는 12:30까지입니다.'), '요청 서류\n접수는 12:30까지입니다.')
  assert.deepEqual(answerBlocks('1) 12:30까지 제출'), [{ kind: 'list', items: [{ number: 1, text: '12:30까지 제출' }] }])
})

test('plain answers stay as paragraphs and bare internal IDs are removed', () => {
  assert.deepEqual(answerBlocks('맞춤 공고에서 확인하세요.'), [{ kind: 'paragraph', text: '맞춤 공고에서 확인하세요.' }])
  assert.equal(cleanAnswerText('근거는 analysis-summary:01a1db3e-5781-7005-a573-9617f220042a 입니다.'), '근거는 입니다.')
  // 문장 중간의 긴 콜론 앞부분은 항목명으로 자르지 않는다
  assert.deepEqual(answerBlocks('• 제안요청서 19쪽은 클라우드 인프라를 범위에서 제외한다고 적었지만 20쪽: 임차 구성이 있음'),
    [{ kind: 'list', items: [{ text: '제안요청서 19쪽은 클라우드 인프라를 범위에서 제외한다고 적었지만 20쪽: 임차 구성이 있음' }] }])
})
