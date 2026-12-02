import type { Notice } from '../../notices/data/notices'
import { fileStatus, type WorkspaceDocument } from '../../documents/lib/documents'
import { requirementFiles } from '../../documents/lib/documentReadiness'
import { type CustomPrepItem } from './preparation'
import { noticeDocuments, requirementItemId, type DocumentRequirement } from './documentRequirements'

/** Local preview only. Qualification judgments are not proof that a document is ready. */
export function preparationChecklistRows(notice: Notice, options: {
  checked: string[]
  pending?: string[]
  custom?: CustomPrepItem[]
  files?: WorkspaceDocument[]
  links?: Record<string, Record<string, string[]>>
}) {
  const requirements = noticeDocuments(notice)
  if (notice.stage === '본공고' && notice.quals.some(qual => /소프트웨어사업자/.test(qual.name) && qual.state !== '해당 없음')) {
    requirements.splice(3, 0, { id: 'software', label: '소프트웨어사업자 신고 확인자료', type: 'CERTIFICATE', common: true, match: /소프트웨어사업자|SW사업자/i })
  }
  const rows = requirements.map((requirement: DocumentRequirement) => {
    const id = requirementItemId(requirement)
    const pending = options.pending?.includes(id) ?? false
    const matching = requirementFiles(requirement, notice.id, options.files ?? [], options.links)
    const reviewed = matching.find(file => fileStatus(file) === '직접 확인 완료')
    return {
      id, label: requirement.label, optional: !!requirement.optional,
      checked: !pending && (!!reviewed || options.checked.includes(id)),
      found: reviewed && !pending ? { text: '자료함 확인 완료', title: reviewed.name, fileId: reviewed.id } : undefined,
      need: pending ? { text: '다시 확인' } : matching.length && !reviewed ? { text: '내용 확인 필요' } : undefined,
    }
  })
  return [...rows, ...(options.custom ?? []).map(item => ({
    id: item.id, label: item.label, optional: item.optional,
    checked: options.checked.includes(item.id), found: undefined,
  }))]
}
