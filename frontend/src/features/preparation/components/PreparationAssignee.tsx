import { useEffect, useId, useState } from 'react'
import type { ItemUpdate } from '../api/preparationApi'
import { preparationAssignee, type AssigneeItem } from '../lib/preparationAssignee'
import type { MemberDirectory } from '../model/useMemberDirectory'
import ApiProblem from '../../../shared/ui/ApiProblem'
import { Button } from '../../../shared/ui/Button'
import { Dropdown } from '../../../shared/ui/Dropdown'

export default function PreparationAssignee({ item, userId, directory, disabled, update }: {
  item: AssigneeItem
  userId: string
  directory: MemberDirectory
  disabled: boolean
  update: (body: ItemUpdate) => Promise<boolean>
}) {
  const assignee = preparationAssignee(item, directory.members, userId)
  const [selected, setSelected] = useState(assignee.currentId)
  const id = useId()
  useEffect(() => { setSelected(assignee.currentId) }, [assignee.currentId])
  const canSelect = !disabled && directory.loaded && !directory.loading && !directory.error
  const available = directory.members.some(member => member.userId === selected)
  const options: { value: string; label: string; disabled?: boolean }[] = directory.members.map(member => ({
    value: member.userId,
    label: `${member.name}${member.me ? ' (나)' : ''}${member.companyRole === 'ADMIN' ? ' · 관리자' : ''}`,
  }))
  if (selected && !available) options.unshift({
    value: selected, label: `${selected === assignee.currentId ? assignee.label : '선택한 회원'} · 목록 확인 필요`, disabled: true,
  })
  const canAssign = canSelect && available && selected !== assignee.currentId
  async function assign() {
    if (!canAssign) return
    if (!await update({ assigneeUserId: selected, version: item.version })) directory.reload()
  }
  return <div className="be2-assignee">
    {assignee.departed && <p className="be2-muted">담당자 없음(기업을 떠난 회원) · 이전 담당자: {assignee.name}</p>}
    <div className="be2-inline">
      <label htmlFor={id}>담당자 선택</label>
      <Dropdown id={id} autoFocus variant="field" label="담당자 선택" placeholder="회원을 선택합니다"
        value={selected} options={options}
        disabled={!canSelect || directory.members.length === 0} onChange={setSelected} />
      <Button size="sm" disabled={!canAssign} onClick={() => void assign()}>{assignee.currentId ? '담당자 변경' : '담당자 지정'}</Button>
      {!assignee.departed && item.assigneeUserId && <Button size="sm" disabled={disabled} onClick={() => void update({ unassign: true, version: item.version })}>담당 해제</Button>}
    </div>
    {directory.loading && <p role="status" className="be2-muted">회원 목록을 불러오는 중입니다.</p>}
    {directory.loaded && directory.members.length === 0 && <p className="be2-muted">선택할 수 있는 회원이 없습니다.</p>}
    <ApiProblem error={directory.error} fallbackMessage="회원 목록을 불러오지 못했습니다. 다시 시도해 주세요." retry={directory.reload} />
  </div>
}
