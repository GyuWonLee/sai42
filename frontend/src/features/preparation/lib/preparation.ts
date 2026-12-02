import type { Notice } from '../../notices/data/notices'
import { noticeDocuments, requirementItemId } from './documentRequirements'
import { evaluationDocumentAction } from '../../notices/lib/evaluationGuide'
import { isCompanyAdmin } from '../../settings/lib/team'

/*
 * 준비 체크리스트: 공고 하나를 내려면 무엇을 확인하고 무엇을 내야 하는지.
 * 참여 자격은 판정에서 자동으로 체크되고(직접 누를 수 없음), 제출 서류와 평가 근거는 회사가 직접 체크한다.
 * 공고에서 만든 항목 뒤에 회사가 직접 추가한 항목(custom)이 붙는다. 직접 추가한 항목만 지울 수 있다(API 7.7)
 */
export type PrepGroup = '참여 자격' | '제출 서류' | '평가 근거' | '직접 추가'
export type PrepItem = { id: string; group: PrepGroup; label: string; optional?: boolean; auto?: boolean; done?: boolean; custom?: boolean; note?: string; action?: { to: string; label: string } }
/** 회사가 직접 추가한 준비 항목(공고에서 뽑지 못했지만 내야 하는 것) */
export type CustomPrepItem = { id: string; label: string; optional: boolean; by: string }
/** 제출 항목 확인(원문과 대조): 확인할 때의 항목 구성(key)과 지금이 다르면 다시 확인해야 한다 */
export type ChecklistVerification = { key: string; at: string; by: string; noRequired: boolean }

export function prepItems(n: Notice, custom: CustomPrepItem[] = []): PrepItem[] {
  const quals: PrepItem[] = n.quals
    .filter((q) => q.state !== '해당 없음')
    .map((q) => ({
      id: `q:${q.name}`,
      group: '참여 자격',
      label: q.name,
      auto: true,
      done: q.state === '충족',
      note: q.state === '충족' ? undefined : q.state === '미충족' ? '현재 정보로 충족하지 못한 조건입니다' : q.state === '확인 필요' ? '발주기관 확인이 필요합니다' : '정보를 알려 주시면 참여 자격을 확인합니다',
      action: q.state === '정보 부족' || q.state === '확인 필요' ? { to: `/notices/${n.id}`, label: q.state === '정보 부족' ? '회사 정보 확인' : '문의 문장 보기' } : undefined,
    }))
  const docs: PrepItem[] = noticeDocuments(n).map(d => ({ id: requirementItemId(d), group: '제출 서류', optional: !!d.optional, label: `${d.label}${d.optional ? ' (선택)' : ''}`, action: { to: `/documents?notice=${n.id}&need=${d.id}`, label: '자료 확인' } }))
  const evals: PrepItem[] = n.evals
    .filter((e) => e.links.length === 0 && e.empty && !e.empty.includes('해당 없음') && !e.empty.includes('제안서 내용으로'))
    .map((e) => ({
      id: `e:${e.item}`,
      group: '평가 근거',
      optional: true,
      label: `${e.item} 근거`,
      note: e.empty,
      action: evaluationDocumentAction(n.id, e),
    }))
  const added: PrepItem[] = custom.map(c => ({ id: c.id, group: '직접 추가', label: c.label, optional: c.optional, custom: true, note: `${c.by} 추가${c.optional ? ' · 선택' : ''}` }))
  return [...quals, ...docs, ...evals, ...added]
}

/** 체크했는지: 참여 자격은 판정 결과, 나머지는 회사가 누른 체크. 정정으로 다시 확인할 항목(pending)은 재확인 전까지 체크해도 끝난 것으로 세지 않는다 */
export const isDone = (item: PrepItem, checked: string[], pending: string[] = []) => (item.auto ? !!item.done : checked.includes(item.id) && !pending.includes(item.id))

export const requiredPrepItems = (notice: Notice, custom: CustomPrepItem[] = []) => prepItems(notice, custom).filter(item => !item.optional)
export const nextRequiredTask = (notice: Notice, checked: string[], custom: CustomPrepItem[] = [], pending: string[] = []) => requiredPrepItems(notice, custom).find(item => !isDone(item, checked, pending))

/** 가장 최근 정정 내용(공고 이력에서 '바뀌' · '정정'이 들어간 것). 없으면 정정되지 않은 공고 */
export function noticeCorrection(n: Notice) {
  const entry = [...n.history].reverse().find(h => /바뀌|정정/.test(h.text))
  return entry && { date: entry.date, text: entry.text.split(' · ').at(-1) ?? entry.text }
}
/**
 * 정정으로 다시 확인할 항목(API RECONFIRMATION_REQUIRED). 예산 · 금액이 바뀌면 가격 입찰서와 제안서, 그 밖의 정정은 제출 서류 전체.
 * 실제로는 BE2가 바뀐 항목을 알려 주고, 여기서는 정정 문구로 흉내 낸다
 */
export function reconfirmTargets(n: Notice, items: PrepItem[]) {
  const correction = noticeCorrection(n)
  if (!correction) return []
  const fromNotice = items.filter(item => !item.auto && !item.custom && item.group === '제출 서류')
  const related = /예산|금액|가격/.test(correction.text) ? fromNotice.filter(item => /가격|제안/.test(item.label)) : fromNotice
  return related.map(item => item.id)
}
/** 항목 구성의 의미(어떤 항목 · 필수 여부 · 재확인 대기)만 담은 열쇠. 체크만 바꾸면 그대로라 확인을 다시 받지 않는다(API 7.5 확인 해시) */
export const checklistKey = (items: PrepItem[], pending: string[]) => `${items.map(item => `${item.id}:${item.optional ? '선택' : '필수'}`).sort().join('|')}#${[...pending].sort().join('|')}`

type PrepRecords = { checks: Record<string, string[]>; customItems?: Record<string, CustomPrepItem[]>; reconfirmed?: Record<string, string[]>; verifications?: Record<string, ChecklistVerification> }
/**
 * 공고 하나의 준비 현황: 항목 · 재확인 대기 · 남은 필수 항목 · 원문 대조 여부 · 완료(API COMPLETED).
 * 완료는 원문 대조(제출 항목 확인)가 끝나고 필수 항목을 모두 끝냈을 때만이다. 다 체크해도 대조 전이면 준비 중
 */
export function prepProgress(n: Notice, records: PrepRecords) {
  const checked = records.checks[n.id] ?? []
  const items = prepItems(n, records.customItems?.[n.id])
  const reconfirmed = records.reconfirmed?.[n.id] ?? []
  const pending = reconfirmTargets(n, items).filter(id => !reconfirmed.includes(id))
  const required = items.filter(item => !item.optional)
  const left = required.filter(item => !isDone(item, checked, pending))
  // 회사가 내야 하는 필수 항목(자동 판정인 참여 자격 제외). 0개면 '필수 제출 항목 없음'을 확인한다
  const submission = required.filter(item => !item.auto)
  const key = checklistKey(items, pending)
  const verification = records.verifications?.[n.id]
  const verified = !!verification && verification.key === key
  return { checked, items, pending, required, submission, left, key, verification, verified, completed: verified && left.length === 0, correction: noticeCorrection(n) }
}
/** 준비 중단은 준비를 시작한 사람과 관리자만(API PRE-008). 시작한 사람 기록이 없는 예시 준비는 관리자가 시작한 것으로 본다 */
export const canStopPreparation = (user: { name: string; email: string; role?: string } | null | undefined, startedBy?: string) => !!user && (isCompanyAdmin(user) || startedBy === user.email)
/** 저장을 해제해도 회사의 준비는 계속된다(API 경고 PREPARATION_REMAINS_ACTIVE) */
export const PREPARATION_REMAINS_TOAST = '저장을 해제했습니다. 회사의 참여 준비는 그대로 이어집니다'
export const receiptLabel = (notice: Notice) => notice.stage === '사전규격' ? '의견 제출 기록' : '입찰 접수 기록'
