import type { Notice } from '../data/notices'
import { contractsById } from '../../company/data/company'
import { daysLeft } from './noticeFormat'

/*
 * 적합도 점수(11-02 가안): 팀이 점수를 내보이기로 해서 화면 시안용으로 만든 계산. 서버 점수가 오면 바꾼다.
 * 네 갈래를 0~100으로 매기고 가중 평균한다 — 과업 일치 45 · 참가자격 30 · 실적 규모 15 · 준비 기간 10.
 * 과업: 과업마다 대응 확인 1 · 일부 대응 .6 · 판단 불가 .3 · 불일치 0의 평균.
 * 참가자격: 충족한 조건 비율. 실적 규모: 가장 큰 유사 실적(공동수급은 우리 몫)이 사업예산의 절반 이상이면 만점.
 * 준비 기간: 마감까지 14일 이상이면 만점, 마감 미정은 절반
 */
export type FitPart = { key: 'task' | 'qual' | 'record' | 'time'; label: string; value: number; note: string }
/** checked · items: 판단한 항목 수 / 전체 항목 수(참가자격 + 핵심 과업). partial이면 '일부 항목 미확인'(11-06 BE3 회신) */
export type FitScore = { total: number; parts: FitPart[]; checked: number; items: number; partial: boolean }

const TASK_VALUE = { '대응 확인': 1, '일부 대응': .6, '판단 불가': .3, '불일치': 0 } as const
const WEIGHT = { task: .45, qual: .3, record: .15, time: .1 }

export function fitScore(n: Notice): FitScore {
  // 서버 추천(8.1)은 서버가 산출한 총점을 쓴다.
  if (n.server) return { total: n.server.score ?? 0, parts: [], checked: 0, items: 0, partial: n.server.score === null }
  const tasks = n.tasks
  const task = tasks.length ? tasks.reduce((sum, t) => sum + TASK_VALUE[t.result], 0) / tasks.length : 0
  const quals = n.quals.filter(q => q.state !== '해당 없음')
  const met = quals.filter(q => q.state === '충족').length
  const qual = quals.length ? met / quals.length : 0
  const records = contractsById(n.recordIds)
  const biggest = Math.max(0, ...records.map(r => r.share ? r.share.attributed ?? 0 : r.amount))
  const record = n.budget ? Math.min(1, biggest / (n.budget / 2)) : 0
  const left = n.deadline ? Math.max(0, daysLeft(n.deadline)) : null
  const time = left === null ? .5 : Math.min(1, left / 14)
  const pct = (v: number) => Math.round(v * 100)
  const parts: FitPart[] = [
    { key: 'task', label: '과업 일치', value: pct(task), note: `핵심 과업 ${tasks.length}개 중 ${tasks.filter(t => t.result === '대응 확인').length}개 실적 있음` },
    { key: 'qual', label: '참가자격', value: pct(qual), note: `${quals.length}개 중 ${met}개 충족` },
    { key: 'record', label: '실적 규모', value: pct(record), note: biggest ? `가장 큰 유사 실적 ${Math.round(biggest / 10_000_000) / 10}억 원` : '유사 실적 없음' },
    { key: 'time', label: '준비 기간', value: pct(time), note: left === null ? '마감 미정' : `마감까지 ${left}일` },
  ]
  const total = Math.round(task * WEIGHT.task * 100 + qual * WEIGHT.qual * 100 + record * WEIGHT.record * 100 + time * WEIGHT.time * 100)
  // 판단하지 못한 항목: 정보가 모자란 참가자격, 판단 불가 과업
  const items = quals.length + tasks.length
  const checked = quals.filter(q => q.state === '충족' || q.state === '미충족').length + tasks.filter(t => t.result !== '판단 불가').length
  return { total, parts, checked, items, partial: checked < items }
}
