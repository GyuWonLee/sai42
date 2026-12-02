import { contractAmount } from '../../company/data/company'
import { canOpenSource, canShowEvidence } from './evidenceAccess'
import type { Notice } from '../data/notices'
import { dateKo, won } from './noticeFormat'
import { recommendationRecords } from './recommendations'

export type NoticeEvidence = {
  id: string
  document: string
  section: string
  title: string
  text: string
  page?: number
  url?: string
}

/** The current notice repository contains demo excerpts, not attached PDF pages.
 * Keep references tied to existing fields; never infer page numbers from a topic.
 */
export function noticeEvidence(notice: Notice, hasCompanyEvidence = false): NoticeEvidence[] {
  if (!canShowEvidence({})) return []
  const main = notice.stage === '사전규격' ? '사전규격서' : '입찰공고문'
  const qualification = notice.doc.match(/^(.+?)\s+p\.(\d+)\s*·\s*(.+)$/)
  const document = qualification?.[1] ?? notice.doc
  const page = qualification ? Number(qualification[2]) : undefined
  const section = qualification?.[3] ?? '참가자격'
  const refs: NoticeEvidence[] = [
    { id: 'purpose', document: '제안요청서', section: '사업 목적', title: '사업 목적', text: notice.outline.purpose || notice.summary },
    { id: 'posted', document: main, section: '공고 일정', title: '공고 게시일', text: dateKo(notice.posted) },
    { id: 'budget', document: main, section: '사업 개요', title: '사업예산', text: `사업예산: ${won(notice.budget)}` },
    { id: 'deadline', document: main, section: '공고 일정', title: notice.stage === '사전규격' ? '의견등록 마감' : '입찰 마감', text: `${notice.stage === '사전규격' ? '의견등록 마감' : '입찰 마감일'}: ${dateKo(notice.deadline)}` },
    { id: 'period', document: main, section: '사업 개요', title: '사업 기간', text: notice.period },
    { id: 'contract', document: main, section: '낙찰자 결정', title: '낙찰자 결정', text: notice.contract },
    { id: 'joint', document: main, section: '공동수급', title: '공동수급', text: notice.joint },
    ...(notice.evals.length ? [{ id: 'evaluation', document: '기술평가표', section: '평가 배점', title: '평가 기준', text: notice.evals.map(item => `${item.item}: ${item.points}점`).join('\n') }] : []),
    ...notice.evals.map((item, index) => ({ id: `evaluation-${index}`, document: '기술평가표', section: '세부 평가항목', title: item.item, text: `${item.kind} · ${item.points}점\n${item.meaning}` })),
    ...notice.outline.scope.map((text, index) => ({ id: `scope-${index}`, document: '과업지시서', section: '수행 범위', title: `주요 과업 ${index + 1}`, text })),
    ...notice.outline.skills.map((text, index) => ({ id: `skill-${index}`, document: '과업지시서', section: '요구 역량', title: '수행 조건', text })),
    ...notice.quals.flatMap((qual, index) => canShowEvidence(qual) ? [{ id: `qual-${index}`, document, page, section, title: qual.name, text: qual.clause }] : []),
    ...(hasCompanyEvidence ? notice.quals.flatMap((qual, index) => canShowEvidence(qual) ? [{ id: `company-qual-${index}`, document: '회사 자격 자료', section: qual.source, title: qual.name, text: `${qual.state}\n${qual.evidence}` }] : []) : []),
    ...(hasCompanyEvidence ? notice.tasks.map((task, index) => ({ id: `task-evidence-${index}`, document: '과업 검토 근거', section: task.strength, title: task.task, text: task.evidence })) : []),
    ...recommendationRecords(notice, hasCompanyEvidence).map(record => ({ id: `record-${record.id}`, document: '나라장터 계약 이력', section: `${record.year}년 · ${record.agency}`, title: record.title, text: `${record.field}${record.note ? ` · ${record.note}` : ''}\n계약 규모: ${Object.values(contractAmount(record)).join(' · ')}` })),
    ...(notice.files.find(file => file.name === '제출 서식')?.points ?? []).map((text, index) => ({ id: `form-${index}`, document: '제출 서식', section: '서식 목록', title: text, text })),
  ]
  return refs.map(ref => ({ ...ref, url: canOpenSource(notice) ? notice.files.find(file => file.name === ref.document)?.url : undefined }))
}

export function evidenceLocation(ref: NoticeEvidence): string {
  return [ref.page ? `p.${ref.page}` : '', ref.section].filter(Boolean).join(' · ')
}

export function evidenceUrl(ref: NoticeEvidence): string | undefined {
  if (!ref.url) return undefined
  try {
    const url = new URL(ref.url)
    if (!['https:', 'http:'].includes(url.protocol)) return undefined
    if (ref.page) url.hash = `page=${ref.page}`
    return url.href
  } catch {
    return undefined
  }
}

