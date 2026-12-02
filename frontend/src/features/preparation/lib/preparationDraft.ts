import { QUESTIONS, type Notice } from '../../notices/data/notices'
import type { Answers, ReviewNote } from '../../chat/model/conversation'
import { noticeDocuments } from './documentRequirements'
import { qualificationLabel } from '../../notices/lib/noticeFormat'
import { canShowEvidence } from '../../notices/lib/evidenceAccess'

export function preparationDraft(notice: Notice, company: { company: string; bizNo: string; description?: string }, answers: Answers, notes: ReviewNote[], answerTexts: Record<string, string> = {}) {
  const responses = QUESTIONS.filter(q => notice.quals.some(qual => qual.pending === q.id)).map(q => `- ${q.question}\n  ${answerTexts[q.id] ?? (answers[q.id] ? q.options.find(o => o.value === answers[q.id])?.label : '[확인 필요]')} · 회사 답변, 증빙 확인 필요`)
  return `# ${notice.title} 공고 준비 메모\n\n회사 정보와 답변을 정리한 준비 메모입니다. 제출 시에는 공고의 공식 제출 양식에 맞춰 작성해야 합니다.\n\n## 회사\n${company.company}\n사업자등록번호: ${company.bizNo}${company.description?.trim() ? `\n사업 내용: ${company.description.trim()} · 회사 입력 정보` : ''}\n\n## 공고 개요\n발주기관: ${notice.agency}\n단계: ${notice.stage}\n${notice.summary}\n\n## 요구 과업\n${notice.outline.scope.map(task => `- ${task}`).join('\n')}\n\n## 회사가 답한 내용\n${responses.length ? responses.join('\n') : '[추가 답변 없음]'}\n\n## 이번 사업을 위한 설명\n${notes.length ? notes.map(note => `- ${note.text}`).join('\n') : '[적용할 경험, 투입 인력, 수행 계획 작성 필요]'}\n\n## 준비할 서류\n${noticeDocuments(notice).map(item => `- [ ] ${item.label}${item.optional ? ' (선택)' : ''}`).join('\n')}\n\n## 아직 확인할 조건\n${notice.quals.filter(q => !['충족', '해당 없음'].includes(q.state)).map(q => `- ${q.name}: ${qualificationLabel(q.state)}${canShowEvidence(q) ? `\n  원문: ${q.clause}` : ''}`).join('\n') || '[추가 확인 조건 없음. 제출 전 증빙 확인 필요]'}\n`
}
