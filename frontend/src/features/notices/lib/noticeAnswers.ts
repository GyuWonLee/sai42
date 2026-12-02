import type { Notice, Qual } from '../data/notices'
import type { Answers } from '../../chat/model/conversation'
import { reviewStatus } from './reviewStatus'

export function withoutCompanyEvidence(notices: Notice[]): Notice[] {
  return notices.map(n => ({ ...n, recordIds: [], status: 'check', reason: '회사 정보 확인 필요', why: '공고의 업무와 참여 자격을 확인해야 합니다.', fix: '회사의 자격과 실적 자료를 연결하면 검토할 수 있습니다.', resolved: undefined,
    quals: n.quals.map(q => q.state === '해당 없음' ? q : { ...q, state: q.state === '확인 필요' ? '확인 필요' : '정보 부족', evidence: q.state === '확인 필요' ? '회사 실적 자료와 발주기관의 인정 범위를 확인해야 합니다.' : '아직 확인한 회사 자료가 없습니다.', source: '회사 자료 필요', pending: q.pending ?? (/경쟁입찰참가자격/.test(q.name) ? 'registration' : /소프트웨어사업자/.test(q.name) ? 'software' : undefined) }),
    tasks: n.tasks.map(t => ({ ...t, recordIds: [], result: '판단 불가', evidence: '유사 실적이나 기술 자료가 필요합니다.', strength: '자료 없음' })),
    evals: n.evals.map(e => ({ ...e, links: [], empty: /해당 없음|제안서 내용으로/.test(e.empty ?? '') ? e.empty : '아직 연결한 회사 자료가 없습니다.' })),
  }))
}

/**
 * 카드의 한 줄 추천 이유(pitch)도 판정과 함께 바꾼다(11-03): 답으로 자격이 풀렸는데 '…만 확인'이 남으면 추천 이유가 아니라 할 일로 읽힌다.
 * 풀렸으면 '. ' 뒤의 확인 꼬리를 떼고, 막혔으면 판정 이유를 쓴다
 */
function pitchAfter(n: Notice, status: Notice['status'], reason: string) {
  if (status === 'no') return reason
  if (status === 'check' || !n.pitch) return n.pitch
  const [first, ...rest] = n.pitch.split('. ')
  return rest.length && /확인/.test(rest.join(' ')) ? first : n.pitch
}

export function applyAnswers(notices: Notice[], answers: Answers): Notice[] {
  return notices.map(n => {
    const answer = n.pending && answers[n.pending]
    const quals = n.quals.map(q => q.pending && answers[q.pending]
      ? { ...q, state: answers[q.pending] === 'yes' ? '충족' as const : '미충족' as const, evidence: '회사가 직접 답한 내용입니다. 증빙 확인이 필요합니다.', source: '회사 답변 · 증빙 확인 필요' }
      : q)
    const status = reviewStatus(quals, n.tasks[0])
    if (!answer || !n.resolved) {
      if (!n.quals.some(q => q.pending && answers[q.pending])) return { ...n, quals }
      const reason = status === 'no' ? '답변 기준으로 미충족 조건이 있습니다' : status === 'check' ? '남은 참여 자격 확인 필요' : '답변 기준 자격 충족 · 증빙 확인 필요'
      return { ...n, quals, status, reason, pitch: pitchAfter(n, status, reason) }
    }
    const result = n.resolved[answer]
    return { ...n, ...result, quals, status, pitch: pitchAfter(n, status, result.reason),
      ...(status !== result.status ? { reason: '남은 참여 자격 확인 필요', why: '답변한 조건을 반영했습니다. 다른 미확인·미충족 조건을 이어서 확인합니다.' } : {}),
      fix: status === 'check' ? '남은 자격과 실적 자료를 확인해야 합니다.' : answer === 'yes' ? '답변 기준으로 조건을 확인했습니다. 준비 단계에서 증빙을 연결하면 됩니다.' : '답변 기준으로 충족하지 못한 조건이 있습니다.' }
  })
}

/** 기관에서 답한 모호한 조건만 갱신하고, 다른 미확인 자격은 그대로 남긴다. */
export function applyInquiries(notices: Notice[], inquiries: Record<string, 'sent' | 'yes' | 'no'>): Notice[] {
  return notices.map(n => {
    const reply = inquiries[n.id]
    if ((reply !== 'yes' && reply !== 'no') || !n.quals.some(q => q.state === '확인 필요')) return n
    const quals = n.quals.map((q): Qual => q.state === '확인 필요'
      ? { ...q, state: reply === 'yes' ? '충족' : '미충족', evidence: reply === 'yes' ? '발주기관에서 해당 실적을 인정한다고 답했다고 입력했습니다.' : '발주기관에서 해당 실적을 인정하지 않는다고 답했다고 입력했습니다.', source: '발주기관 답변 · 회사 입력 · 증빙 확인 필요' }
      : q)
    const unmet = quals.some(q => q.state === '미충족')
    const unknown = quals.some(q => q.state === '정보 부족' || q.state === '확인 필요')
    const status = reviewStatus(quals, n.tasks[0])
    // 추천 이유: 기관이 인정했으면 그 사실이 곧 이유(공고의 '…인정되는지 확인 필요'를 그대로 두지 않는다)
    const pitch = unmet ? '발주기관이 우리 실적을 인정하지 않았습니다' : unknown ? n.pitch : `발주기관이 우리 유사 실적 ${n.recordIds.length}건을 인정했습니다`
    return { ...n, quals, status, pitch,
      reason: unmet ? '충족하지 못한 참여 자격이 있습니다' : unknown ? '기관 답변 확인 · 남은 자격 정보 확인 필요' : '발주기관 답변으로 참여 자격 확인',
      why: unmet ? '기관 답변과 회사 정보를 기준으로 충족하지 못한 조건이 남아 있습니다.' : unknown ? '문의한 조건은 확인했습니다. 다른 자격과 실적 자료를 이어서 확인합니다.' : '기관에서 해당 실적을 인정한다고 답한 내용으로 참여 자격을 확인했습니다.',
      fix: '기관 답변을 자료함에 보관하고, 남은 조건과 제출 자료를 확인해야 합니다.' }
  })
}
