import type { Notice } from '../data/notices'
import { recommendationRecords } from './recommendations'

/** Experience is confirmed only by the task's own public records, not overall eligibility. */
export function noticeSkillEvidence(notice: Notice, skillIndex: number, hasCompanyEvidence: boolean) {
  const available = recommendationRecords(notice, hasCompanyEvidence)
  // No mapping exists in the current frontend contract. Do not infer one from keywords.
  const outline = notice.outline as Notice['outline'] & { skillTaskLinks?: number[][] }
  const indexes = outline.skillTaskLinks?.[skillIndex] ?? []
  const tasks = indexes.flatMap(index => {
    const task = notice.tasks[index]
    if (!task) return []
    const records = available.filter(record => task.recordIds?.includes(record.id))
    return [{ task, index, records }]
  })
  const confirmed = hasCompanyEvidence && indexes.length > 0 && tasks.length === indexes.length
    && tasks.every(({ task, records }) => task.result === '대응 확인' && task.strength === '공공 기록'
      && records.length > 0 && records.every(record => record.strength === '공공 기록'))
  return { confirmed, tasks }
}
