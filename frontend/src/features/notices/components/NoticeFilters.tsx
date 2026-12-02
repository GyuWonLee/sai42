import { useEffect, useId, useState } from 'react'
import { DatePicker } from '../../../shared/ui/DatePicker'
import { Button } from '../../../shared/ui/Button'
import Modal from '../../../shared/ui/Modal'
import { fetchInterestFieldTree } from '../../company/api/interestApi'
import type { InterestFieldNode } from '../../company/data/businessFields'
import type { NoticeState } from '../api/noticeApi'
import { NOTICE_API_STATUS_LABEL } from '../api/noticeApi'

const REGIONS = ['서울특별시', '부산광역시', '대구광역시', '인천광역시', '광주광역시', '대전광역시', '울산광역시', '세종특별자치시', '경기도', '강원특별자치도', '충청북도', '충청남도', '전북특별자치도', '전라남도', '경상북도', '경상남도', '제주특별자치도']
const STATES: NoticeState[] = ['OPEN', 'CLOSED', 'CANCELLED', 'UNKNOWN']
const SCOPES = [
  { value: '', label: '전체' },
  { value: 'IN_SERVICE_SCOPE', label: 'AI·SW 용역' },
  { value: 'OUT_OF_SERVICE_SCOPE', label: '그 밖의 분야' },
  { value: 'REVIEW_REQUIRED', label: '분류 확인 필요' },
]
// 11-12: 관심 분야는 SW 개발·시스템 → AI → 나머지(서버 순서 그대로)
const FIRST_GROUPS = ['SW_SYSTEM', 'AI']
const groupOrder = (code: string) => { const index = FIRST_GROUPS.indexOf(code); return index < 0 ? FIRST_GROUPS.length : index }
export default function NoticeFilters({ initial, preview, onApply, onClose }: { initial: URLSearchParams; preview: boolean; onApply: (filters: URLSearchParams) => void; onClose: () => void }) {
  const [params, setParams] = useState(() => new URLSearchParams(initial))
  const update = (field: string, value: string | string[]) => {
    setParams(current => {
      const next = new URLSearchParams(current)
      next.delete(field)
      for (const item of Array.isArray(value) ? value : [value]) {
        if (item) next.append(field, item)
      }
      return next
    })
  }
  const scopeName = useId()
  const [catalog, setCatalog] = useState<InterestFieldNode[]>([])
  const [error, setError] = useState(false)
  const [loaded, setLoaded] = useState(false)
  const [attempt, retry] = useState(0)
  useEffect(() => {
    if (preview) return
    const controller = new AbortController()
    setError(false)
    fetchInterestFieldTree(controller.signal).then(items => { if (!controller.signal.aborted) { setCatalog(items.filter(item => item.kind === 'TECH').sort((a, b) => groupOrder(a.code) - groupOrder(b.code))); setLoaded(true) } }).catch(() => { if (!controller.signal.aborted) setError(true) })
    return () => controller.abort()
  }, [preview, attempt])
  const toggle = (field: string, value: string, checked: boolean) => {
    const values = params.getAll(field)
    update(field, checked ? [...new Set([...values, value])] : values.filter(item => item !== value))
  }
  // 11-12: '○○ 전체'를 고르면 세부 분야도 모두 고른 것으로 보인다. 주소에는 그룹 코드 하나만 남긴다(서버가 그룹 코드로 세부까지 거름)
  const industries = params.getAll('industry')
  const toggleGroup = (group: InterestFieldNode, checked: boolean) => {
    const own = new Set([group.code, ...group.children.map(child => child.code)])
    const rest = industries.filter(code => !own.has(code))
    update('industry', checked ? [...rest, group.code] : rest)
  }
  const toggleChild = (group: InterestFieldNode, code: string, checked: boolean) => {
    const own = new Set([group.code, ...group.children.map(child => child.code)])
    const rest = industries.filter(item => !own.has(item))
    const selected = new Set(industries.includes(group.code) ? group.children.map(child => child.code) : industries.filter(item => own.has(item)))
    if (checked) selected.add(code)
    else selected.delete(code)
    const all = group.children.length > 0 && group.children.every(child => selected.has(child.code))
    update('industry', all ? [...rest, group.code] : [...rest, ...group.children.map(child => child.code).filter(item => selected.has(item))])
  }
  // 11-12: 제목 옆 체크박스로 관심 분야·지역을 한 번에 고르고 푼다. 관심 분야 전체는 그룹 코드만 보낸다
  const allIndustries = catalog.length > 0 && catalog.every(group => industries.includes(group.code))
  const someIndustries = !allIndustries && industries.length > 0
  const regions = params.getAll('region')
  const allRegions = REGIONS.every(region => regions.includes(region))
  const someRegions = !allRegions && regions.length > 0
  return <Modal title="공고 필터" onClose={onClose}>
    <div className="modal-scroll notice-filter-panel">
    <fieldset className="notice-filter-status"><legend>공고 상태</legend><div className="notice-filter-status-options">
      <button type="button" aria-pressed={!params.getAll('status').length} onClick={() => update('status', [])}>전체</button>
      {STATES.map(state => <label key={state}><input type="checkbox" checked={params.getAll('status').includes(state)} onChange={event => toggle('status', state, event.target.checked)} /><span>{NOTICE_API_STATUS_LABEL[state]}</span></label>)}
    </div></fieldset>
    <fieldset className="notice-filter-field"><legend><label className="notice-filter-all"><input type="checkbox" aria-label="관심 분야 전체 선택" disabled={!catalog.length} checked={allIndustries} ref={input => { if (input) input.indeterminate = someIndustries }} onChange={event => update('industry', event.target.checked ? catalog.map(group => group.code) : [])} /><span>관심 분야</span></label></legend><div className="notice-filter-options notice-filter-industries">
      {catalog.map(group => {
        const whole = industries.includes(group.code)
        const some = !whole && group.children.some(child => industries.includes(child.code))
        return <div className="notice-filter-category" key={group.code}>
          <label className="notice-filter-choice is-group"><input type="checkbox" checked={whole} ref={input => { if (input) input.indeterminate = some }} onChange={event => toggleGroup(group, event.target.checked)} /><span>{group.name} 전체</span></label>
          {group.children.map(child => <label className="notice-filter-choice" key={child.code}><input type="checkbox" checked={whole || industries.includes(child.code)} onChange={event => toggleChild(group, child.code, event.target.checked)} /><span>{child.name}</span></label>)}
        </div>
      })}
      {error ? <button type="button" className="notice-filter-retry" onClick={() => retry(value => value + 1)}>분야 목록 다시 불러오기</button> : !catalog.length && <p className="notice-filter-empty" role="status">{preview || loaded ? '분야 목록 확인 필요' : '분야 목록을 불러오는 중'}</p>}
    </div></fieldset>
    <fieldset className="notice-filter-field"><legend><label className="notice-filter-all"><input type="checkbox" aria-label="참가 가능 지역 전체 선택" checked={allRegions} ref={input => { if (input) input.indeterminate = someRegions }} onChange={event => update('region', event.target.checked ? REGIONS : [])} /><span>참가 가능 지역</span></label></legend><div className="notice-filter-options notice-filter-regions">{REGIONS.map(region => <label className="notice-filter-choice" key={region}><input type="checkbox" checked={params.getAll('region').includes(region)} onChange={event => toggle('region', region, event.target.checked)} /><span>{region}</span></label>)}</div></fieldset>
    <fieldset className="notice-filter-field notice-filter-scope"><legend>서비스 분야</legend><div className="notice-filter-scope-options">{SCOPES.map(scope => <label className="notice-filter-choice" key={scope.value}><input type="radio" name={scopeName} value={scope.value} checked={(params.get('scope') ?? '') === scope.value} onChange={() => update('scope', scope.value)} /><span>{scope.label}</span></label>)}</div></fieldset>
    <fieldset className="notice-filter-field notice-filter-deadline"><legend>마감 기간</legend><div><DatePicker label="마감 시작일" value={params.get('deadlineFrom') ?? ''} max={params.get('deadlineTo') || undefined} onChange={value => update('deadlineFrom', value)} /><span aria-hidden>–</span><DatePicker label="마감 종료일" value={params.get('deadlineTo') ?? ''} min={params.get('deadlineFrom') || undefined} onChange={value => update('deadlineTo', value)} /></div></fieldset>
    </div>
    <footer className="notice-filter-actions">
      <button type="button" className="notice-filter-reset" onClick={() => setParams(new URLSearchParams())}>초기화</button>
      <Button variant="fill" onClick={() => onApply(params)}>필터 적용</Button>
    </footer>
  </Modal>
}
