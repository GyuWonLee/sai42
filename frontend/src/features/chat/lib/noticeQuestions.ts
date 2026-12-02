import type { Notice } from '../../notices/data/notices'
import { dateKo, dday, qualificationLabel, taskMatchLabel, won } from '../../notices/lib/noticeFormat'
import { noticeDocuments } from '../../preparation/lib/documentRequirements'
import { contractLabel } from '../../company/data/company'
import { recommendationRecords } from '../../notices/lib/recommendations'
import { evidenceOf, type Evidence } from '../model/conversation'
import { canShowEvidence, evidenceAccessOf, type EvidenceAccess } from '../../notices/lib/evidenceAccess'
import { reasonText } from '../../notices/lib/reasonCodes'

export const QA_EXAMPLES = ['추천 이유는 무엇입니까?', '제출 서류는 무엇입니까?', '실적 요건을 다시 설명해 주십시오']

/**
 * 시연용 응답: 실제 서비스에서는 언어 모델이 공고 원문에서 답을 찾고 근거 위치를 붙인다.
 * 여기서는 질문의 낱말로 미리 써 둔 답을 고른다. 근거는 문서 · 쪽 · 인용으로 나눠 붙인다(API 6.15 evidence)
 */
export function answerFor(n: Notice, q: string): { text: string; source: string; evidence: Evidence[] } {
  const { quote, access, ...answer } = pick(n, q)
  const evidence = evidenceOf(answer.source, quote, access)
  return { ...answer, evidence: evidence ? [evidence] : [] }
}

function pick(n: Notice, q: string): { text: string; source: string; quote?: string; access?: EvidenceAccess } {
  const task = n.tasks[0] as Notice['tasks'][number] | undefined
  const taskLine = task ? `핵심 과업: ${task.task} · ${taskMatchLabel(task.result, task.strength)}` : `핵심 과업: ${reasonText('NOTICE_CORE_TASKS_EMPTY')}`
  const record = n.quals.find((x) => x.name.startsWith('최근'))
  const records = recommendationRecords(n, true)
  const recordSummary = records.length ? `유사 실적 ${records.length}건입니다.\n${records.map((it, i) => `${i + 1}. ${contractLabel(it)}`).join('\n')}` : '확인된 유사 실적은 없습니다. 회사소개서의 기술 설명은 수행 실적으로 세지 않습니다.'

  if (/왜|추천|이유/.test(q)) {
    const head = n.status === 'no' ? '이 공고는 추천하지 않았습니다.' : n.status === 'check' ? '참여 자격을 확인할 정보가 더 필요합니다.' : '이 공고를 추천했습니다.'
    return {
      text: `${head} ${n.why}\n\n${recordSummary}\n${taskLine}`,
      source: `${n.doc} · 나라장터 계약 이력`,
    }
  }
  if (/서류|제출|준비물/.test(q)) {
    const documents = noticeDocuments(n).map(document => `${document.label}${document.optional ? ' (선택)' : ''}`).join(', ')
    return {
      text: n.stage === '사전규격' ? `지금은 사전규격 단계입니다. ${documents}를 준비할 수 있습니다. 본공고가 나오면 제출 서류를 다시 확인해야 합니다.` : `이 공고에서 준비할 서류는 ${documents}입니다. 자료함에서 보유 자료를 연결하고 공고별 서류를 준비할 수 있습니다.`,
      source: `공고별 준비 목록 · ${n.stage}`,
    }
  }
  // 공고에서 실적 조건을 찾지 못했으면 실적 건수만 알리고 원문 확인으로(FE-02)
  if (/실적/.test(q) && !record) return { text: `${recordSummary}\n\n실적 요건은 공고에서 찾지 못했습니다. 공고 원문에서 확인해 주십시오.`, source: '' }
  // 쓸 수 없는 근거면 원문 조항을 답에도 옮기지 않는다(판정 상태는 그대로 알린다)
  if (/실적/.test(q) && record)
    return {
      text: `${recordSummary}\n\n${canShowEvidence(record) ? `실적 요건: ${record.clause}\n` : ''}현재 상태: ${qualificationLabel(record.state)}. ${taskLine}`,
      source: `${n.doc} · ${record.source}`,
      quote: record.clause,
      access: evidenceAccessOf(record),
    }
  // 조건 0건은 '모두 충족'이 아니라 원문 확인(FE-02)
  if (/요건|자격/.test(q) && !n.quals.some(qual => qual.state !== '해당 없음'))
    return { text: n.conditionsVerifiedNone ? '공고에 따로 정한 참가 조건이 없습니다. 참여 자격 검토를 마쳤습니다.' : reasonText('ELIGIBILITY_ZERO_CONDITIONS_UNVERIFIED'), source: '' }
  if (/요건|자격/.test(q)) {
    const unresolved = n.quals.filter(qual => qual.state !== '충족' && qual.state !== '해당 없음')
    return { text: unresolved.length ? `확인할 조건 ${unresolved.length}개입니다.\n${unresolved.map(qual => `· ${qual.name}: ${qualificationLabel(qual.state)} — ${qual.evidence}`).join('\n')}` : `참여 자격 ${n.quals.filter(qual => qual.state === '충족').length}개를 충족합니다. 제출 서류는 별도로 준비해야 합니다.`, source: n.doc, quote: unresolved[0]?.clause, access: unresolved[0] ? evidenceAccessOf(unresolved[0]) : undefined }
  }
  if (/마감|일정|언제/.test(q) && !n.deadline)
    return {
      text: `${n.stage === '사전규격' ? '사전규격 의견 마감일' : '입찰 마감일'}이 공고 원문에 서로 다르게 적혀 있어 아직 정해지지 않았습니다.${n.deadlineIssue ? ` ${n.deadlineIssue.candidates.map(c => `${c.where}에는 ${dateKo(c.date)}`).join(', ')}로 적혀 있습니다.` : ''} 나라장터 원문이나 발주기관에서 확인해 주십시오.`,
      source: '',
    }
  if (/마감|일정|언제/.test(q))
    return {
      text: `${n.stage === '사전규격' ? '사전규격 의견 마감' : '입찰 마감'}은 ${dateKo(n.deadline)}(${dday(n.deadline)})입니다.`,
      source: n.stage === '사전규격' ? '사전규격서 p.1 · 공개 기간' : '입찰공고문 p.1 · 입찰 일정',
    }
  if (/예산|금액|얼마/.test(q))
    return { text: `사업예산은 ${won(n.budget)}이고, 부가가치세가 포함된 금액입니다.`, source: '입찰공고문 p.1 · 사업 개요' }

  return { text: '이 공고 문서에서 답을 찾지 못했습니다. 질문을 바꾸시거나, 원문·첨부에서 확인된 내용을 살펴볼 수 있습니다.', source: '' }
}
