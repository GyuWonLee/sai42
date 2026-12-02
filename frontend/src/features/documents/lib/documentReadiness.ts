import { fileStatus, type WorkspaceDocument } from './documents'
import { matchesRequirement, requirementItemId, type DocumentRequirement } from '../../preparation/lib/documentRequirements'

/** 이 공고에서 이 서류로 쓰는 자료: 준비 항목에 연결한 자료 + 공통 서류면 자료함에서 찾은 자료 */
export function requirementFiles(requirement: DocumentRequirement, noticeId: string, files: WorkspaceDocument[], links: Record<string, Record<string, string[]>> = {}) {
  const linked = links[noticeId]?.[requirementItemId(requirement)] ?? []
  return files.filter(file => file.draftText === undefined && (linked.includes(file.id) || (requirement.common && matchesRequirement(file, requirement))))
}
export function documentReadiness(requirement: DocumentRequirement, noticeId: string, files: WorkspaceDocument[], links: Record<string, Record<string, string[]>> = {}) {
  const matching = requirementFiles(requirement, noticeId, files, links)
  if (matching.some(file => fileStatus(file) === '직접 확인 완료')) return '직접 확인 완료'
  return matching.length ? '내용 확인 필요' : '등록된 자료 없음'
}
