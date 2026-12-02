import { useId, useState } from 'react'
import { ArrowUpRight, Check, ChevronDown, CircleHelp, Minus } from 'lucide-react'
import { originalNoticeUrl } from '../api/noticeApi'
import type { AnalysisEligibilityCondition, AnalysisEligibilityGroup } from '../api/noticeAnalysisApi'
import { eligibilityLabel, groupEligibility } from '../lib/noticeReviewPresentation'

type Node = { condition: AnalysisEligibilityCondition } | { group: AnalysisEligibilityGroup; children: Node[] }
type OpenCondition = (condition: AnalysisEligibilityCondition) => void

const groupTitles = {
  AND: '다음을 모두 충족',
  OR: '다음 중 하나 이상 충족',
  NOT: '다음에 해당하면 참가 불가',
  UNKNOWN: '조건 간 관계를 확인할 수 없습니다. 원문을 확인해 주세요.',
}

function eligibilityTree(conditions: AnalysisEligibilityCondition[], groups: AnalysisEligibilityGroup[]) {
  const roots: Node[] = []
  const byId = new Map(groups.map(group => [group.ruleId, group]))
  const children = new Map<string, Node[]>()
  const visiting = new Set<string>()

  function childrenOf(id?: string | null): Node[] {
    const group = id ? byId.get(id) : undefined
    if (!group || visiting.has(group.ruleId)) return roots
    const existing = children.get(group.ruleId)
    if (existing) return existing
    visiting.add(group.ruleId)
    const siblings = childrenOf(group.parentRuleId)
    visiting.delete(group.ruleId)
    const items: Node[] = []
    siblings.push({ group, children: items })
    children.set(group.ruleId, items)
    return items
  }

  // Place a group at its first leaf to keep the notice's condition order. Empty groups still carry a verdict.
  for (const condition of conditions) childrenOf(condition.parentRuleId).push({ condition })
  for (const group of groups) childrenOf(group.ruleId)
  return roots
}

function Condition({ condition, onOpen }: { condition: AnalysisEligibilityCondition; onOpen: OpenCondition }) {
  const met = condition.status === 'SATISFIED'
  const unmet = condition.status === 'PARTICIPATION_RESTRICTED'
  const Icon = condition.notApplicable || unmet ? Minus : met ? Check : CircleHelp
  const label = condition.notApplicable ? '해당 없음' : eligibilityLabel(condition.status)
  return <li className={condition.notApplicable ? 'is-neutral' : met ? 'is-met' : unmet ? 'is-unmet' : 'is-unresolved'}>
    <button type="button" className="notice-review-trigger qualification-trigger" onClick={() => onOpen(condition)} aria-label={`${condition.requirement} · ${label} · 검토 내용 보기`}>
      <span className="qualification-trigger-name">{condition.requirement}</span>
      <span className="company-qualification-state"><Icon size={15} aria-hidden />{label}</span>
      <ArrowUpRight size={15} className="qualification-trigger-arrow" aria-hidden />
    </button>
  </li>
}

const referenceReasons = new Map([
  ['COMPARISON_MISSING', '공고에 비교 정보가 없습니다.'],
  ['NOT_MANDATORY', '참가 자격의 필수 조건이 아닙니다.'],
  ['CONSORTIUM_ONLY', '공동수급으로 참여할 때만 해당하는 조건입니다.'],
])

function ReferenceCondition({ condition }: { condition: AnalysisEligibilityCondition }) {
  const reason = referenceReasons.get(condition.reason ?? '')
  const evidence = condition.noticeEvidence
  const citation = evidence && typeof evidence === 'object' ? evidence as { quote?: unknown; page?: unknown } : null
  const excerpt = citation?.quote ?? evidence
  const quote = typeof excerpt === 'string' ? excerpt.trim() : ''
  const page = typeof citation?.page === 'number' && Number.isSafeInteger(citation.page) && citation.page > 0 ? citation.page : null
  return <li>
    <strong>{condition.requirement}</strong>
    {reason && <p>{reason}</p>}
    {(quote || page) && <div className="notice-reference-evidence">
      <span>{page ? `공고 원문 ${page}쪽` : '공고 원문'}</span>
      {quote && <blockquote>{quote}</blockquote>}
    </div>}
  </li>
}

// Keep independent empty groups, but hide a group whose only descendants moved to the reference list.
function withoutReferences(nodes: Node[]): Node[] {
  return nodes.flatMap<Node>(node => {
    if ('condition' in node) return node.condition.referenceOnly ? [] : [node]
    const children = withoutReferences(node.children)
    return node.children.length && !children.length ? [] : [{ ...node, children }]
  })
}

function RuleList({ nodes, onOpen, depth = 0 }: { nodes: Node[]; onOpen: OpenCondition; depth?: number }) {
  return <ul className="company-qualification-list notice-eligibility-tree">{nodes.map(node => {
    if ('condition' in node) return <Condition key={node.condition.conditionId} condition={node.condition} onOpen={onOpen} />
    const { group } = node
    const title = groupTitles[group.logicalOperator] ?? groupTitles.UNKNOWN
    return <li key={group.ruleId} className="notice-eligibility-group">
      <div className="notice-eligibility-heading" role="heading" aria-level={depth + 4}>
        <strong>{title}</strong>
        <span data-eligibility={group.notApplicable ? undefined : group.status ?? undefined}>{group.notApplicable ? '해당 없음' : eligibilityLabel(group.status)}</span>
      </div>
      {node.children.length > 0 && <RuleList nodes={node.children} onOpen={onOpen} depth={depth + 1} />}
    </li>
  })}</ul>
}

export default function NoticeEligibilityConditions({ conditions, groups, onOpen, originalUrl, onOpenFiles }: {
  conditions: AnalysisEligibilityCondition[]
  groups?: AnalysisEligibilityGroup[] | null
  onOpen: OpenCondition
  originalUrl?: string | null
  onOpenFiles?: () => void
}) {
  const [expanded, setExpanded] = useState(false)
  const region = useId()
  if (!conditions.length && !groups?.length) return <p className="company-record-empty">세부 자격 조건은 아직 제공되지 않았습니다.</p>
  const { attention, satisfied, notApplicable, references } = groupEligibility(conditions)
  const tree = groups?.length ? eligibilityTree(conditions, groups) : null
  const visibleTree = tree && references.length ? withoutReferences(tree) : tree
  const source = originalNoticeUrl(originalUrl ?? null)
  const row = (condition: AnalysisEligibilityCondition) => <Condition key={condition.conditionId} condition={condition} onOpen={onOpen} />
  return <>
    {visibleTree ? (visibleTree.length > 0 && <RuleList nodes={visibleTree} onOpen={onOpen} />) : <>
      {attention.length > 0 && <ul className="company-qualification-list" aria-label="확인이 필요한 참가 자격">{attention.map(row)}</ul>}
      {satisfied.length > 0 && <>
        <button type="button" className="company-qualification-toggle" aria-expanded={expanded} aria-controls={region} onClick={() => setExpanded(value => !value)}>
          <span>충족한 조건 {satisfied.length}개 {expanded ? '접기' : '보기'}</span><ChevronDown size={16} className="company-qualification-chevron" aria-hidden />
        </button>
        <div id={region} hidden={!expanded}>{expanded && <ul className="company-qualification-list" aria-label="충족한 조건과 근거">{satisfied.map(row)}</ul>}</div>
      </>}
      {notApplicable.length > 0 && <ul className="company-qualification-list" aria-label="해당 없는 조건">{notApplicable.map(row)}</ul>}
    </>}
    {references.length > 0 && <details className="notice-reference-conditions">
      <summary>원문 참고 {references.length}건</summary>
      <p>아래 조건은 자격 판정에 포함되지 않았습니다.</p>
      <ul>{references.map(condition => <ReferenceCondition key={condition.conditionId} condition={condition} />)}</ul>
      {source ? <a href={source} target="_blank" rel="noopener noreferrer">공고 원문 보기</a>
        : onOpenFiles && <button type="button" onClick={onOpenFiles}>공고 첨부 보기</button>}
    </details>}
  </>
}
