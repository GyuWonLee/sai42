import { Link } from '../../../shared/motion/NavigationMotion'
import type { Notice } from '../data/notices'

/**
 * 판정을 멈춘 조건(API 8.2 pendingEligibility, 11-10 BE3 합의).
 * 회사 정보가 없어 채점 전에 멈춘 분석은 게시 결과(eligibilityConditions)가 없다. 결과 대신 멈춘 조건과 채울 곳만 보인다.
 * 보완 단추: requestedField(6.11) → 회사 정보의 그 칸, documentType(6.12) → 자료함 올리기, 둘 다 null(매출 · 재무) → 재무 탭.
 * '반영 대기'는 BE1 dispatchRequestId 회신 뒤에 붙인다
 */
export type PendingCondition = {
  ruleId: string
  category: string
  requirement: string
  status: string
  suggestedAction: { requestedField: string | null; documentType: string | null }
}

const CATEGORY_LABEL: Record<string, string> = { REGISTRATION: '등록', CERTIFICATION: '인증', FINANCE: '재무', PERFORMANCE: '실적', SIZE: '기업 규모' }
const STATUS_LABEL: Record<string, string> = { COMPANY_INFO_REQUIRED: '회사 정보 필요' }

/** 회사 정보 칸(6.11 requestedField) → 회사 정보 탭. 모르는 칸은 회사 정보 첫 화면으로 */
const FIELD_TAB: Record<string, { tab: string; label: string }> = {
  softwareBusinessRegistration: { tab: 'procurement', label: '등록·인증에 입력' },
  employeeCount: { tab: 'basic', label: '기본 정보에 입력' },
}

export function pendingConditionAction(c: PendingCondition, noticeId: string) {
  const { requestedField, documentType } = c.suggestedAction
  if (requestedField) {
    const target = FIELD_TAB[requestedField]
    return { to: target ? `/company?tab=${target.tab}` : '/company', label: target?.label ?? '회사 정보에 입력' }
  }
  if (documentType) return { to: `/documents?notice=${noticeId}`, label: '자료 올리기' }
  return { to: '/company?tab=finance', label: '재무에 입력' }
}

/** 시연 값: 칸 입력 · 서류 올리기 · 재무 입력 세 경우를 하나씩 */
export const DEMO_PENDING: PendingCondition[] = [
  { ruleId: 'r-1', category: 'REGISTRATION', requirement: '소프트웨어사업자 신고 확인서 보유', status: 'COMPANY_INFO_REQUIRED', suggestedAction: { requestedField: 'softwareBusinessRegistration', documentType: null } },
  { ruleId: 'r-2', category: 'CERTIFICATION', requirement: '직접생산확인증명서(소프트웨어 개발) 보유', status: 'COMPANY_INFO_REQUIRED', suggestedAction: { requestedField: null, documentType: 'CERTIFICATE' } },
  { ruleId: 'r-3', category: 'FINANCE', requirement: '최근 3년 평균 매출액 10억 원 이상', status: 'COMPANY_INFO_REQUIRED', suggestedAction: { requestedField: null, documentType: null } },
]

export default function PendingEligibility({ notice, conditions = DEMO_PENDING }: { notice: Notice; conditions?: PendingCondition[] }) {
  return (
    <section className="pending-eligibility" aria-labelledby="pending-eligibility-title">
      <h2 id="pending-eligibility-title">판정을 멈춘 조건 <span>{conditions.length}개</span></h2>
      {/* '채우면 이어서 판정합니다'는 바로 위 분석 안내가 말하므로 여기서 다시 쓰지 않는다 */}
      <ul>
        {conditions.map(c => {
          const action = pendingConditionAction(c, notice.id)
          return <li key={c.ruleId}>
            <div>
              <p className="pending-eligibility-name">{c.requirement}</p>
              <p className="pending-eligibility-meta">{CATEGORY_LABEL[c.category] ?? '기타'} · {STATUS_LABEL[c.status] ?? '확인 필요'}</p>
            </div>
            <Link to={action.to} className="pending-eligibility-action">{action.label}</Link>
          </li>
        })}
      </ul>
    </section>
  )
}
