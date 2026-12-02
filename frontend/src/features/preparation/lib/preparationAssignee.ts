import type { MemberDirectoryEntry } from '../../auth/api/memberDirectoryApi'
import type { PreparationItem } from '../api/preparationApi'

export type AssigneeItem = Pick<PreparationItem, 'assigneeUserId' | 'assigneeName' | 'assigneeConnected' | 'version'>

export function preparationAssignee(item: AssigneeItem, members: MemberDirectoryEntry[], userId: string) {
  const member = members.find(member => member.userId === item.assigneeUserId)
  const departed = !!item.assigneeUserId && item.assigneeConnected === false
  const mine = !departed && !!item.assigneeUserId && (member ? member.me : item.assigneeUserId === userId)
  const name = (departed ? item.assigneeName?.trim() || member?.name.trim() : member?.name.trim() || item.assigneeName?.trim()) || (mine ? '나' : '이름 확인 필요')
  return {
    departed,
    name,
    label: !item.assigneeUserId || departed ? '담당자 없음' : `${name}${mine && name !== '나' ? ' (나)' : ''}`,
    currentId: departed ? '' : item.assigneeUserId ?? '',
  }
}
