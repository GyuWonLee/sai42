import { useEffect, useState } from 'react'
import { api, ApiError } from '../../../shared/api/httpClient'
import { showToast } from '../../../shared/ui/Toast'
import { Button } from '../../../shared/ui/Button'
import ApiProblem from '../../../shared/ui/ApiProblem'

/*
 * 관리자 변경 재확인(BE1 AdminChangeReviewController, 11-08 연결). 기업 관리자만.
 * 관리자 이의제기가 인정돼 관리자가 바뀌면, 옛 관리자가 넣은 회사 정보 항목 · 자료가 '확인 대기'로 남는다.
 * 새 관리자가 하나씩 유지(KEEP) · 삭제(DELETE)를 정한다. 자료는 거기서 나온 항목(linkedItems)과 함께 정해진다.
 * version은 목록에서 받은 값을 그대로 보내고, 그사이 바뀌었으면 412라 목록을 다시 불러온다
 */
type ReviewStatus = 'PENDING' | 'KEPT' | 'DELETED'
type LinkedItem = { reviewId: string; itemId: string; itemField: string | null; itemLabel: string | null; status: ReviewStatus }
export type AdminChangeReview = {
  reviewId: string
  targetType: 'PROFILE_ITEM' | 'DOCUMENT'
  targetId: string
  itemField: string | null
  itemLabel: string | null
  documentName: string | null
  documentType: string | null
  linkedItems: LinkedItem[]
  /** 옛 관리자 이름(탈퇴면 '탈퇴한 회원') */
  previousAuthorName: string | null
  status: ReviewStatus
  decidedByName: string | null
  decidedAt: string | null
  createdAt: string
  version: number
}
const path = (companyId: string) => `/companies/${companyId}/admin-change-reviews`
export const listAdminChangeReviews = (companyId: string) =>
  api<{ items: AdminChangeReview[]; nextCursor: string | null; hasNext: boolean }>('GET', `${path(companyId)}?status=PENDING&size=100`).then(({ data }) => data.items)
export const decideAdminChangeReview = (companyId: string, reviewId: string, decision: 'KEEP' | 'DELETE', version: number) =>
  api<AdminChangeReview>('PATCH', `${path(companyId)}/${reviewId}`, { body: { decision, version } }).then(({ data }) => data)

// 회사 정보 항목 종류(6.11 field) → 화면 이름
const FIELD_LABEL: Record<string, string> = {
  project: '실적', certifications: '인증', patents: '특허', licenses: '면허', industryCodes: '등록 업종', supplyProducts: '공급 물품',
  swEngineerCount: 'SW 기술자', qualifiedStaffCount: '자격 보유 인력', employeeCount: '직원 수', npsSubscriberCount: '국민연금 가입자 수',
  annualRevenue: '매출액', operatingIncome: '영업이익', netIncome: '당기순이익', totalAssets: '자산 총계', totalLiabilities: '부채 총계', totalEquity: '자본 총계', capitalAmount: '자본금', creditRating: '신용등급',
  companySize: '기업 규모', headquartersAddress: '본사 주소', headquartersRegion: '본사 지역', branchRegions: '지점 지역', homepageUrl: '홈페이지', establishedDate: '설립일',
}
const fieldLabel = (field: string | null) => (field ? FIELD_LABEL[field] ?? '회사 정보' : '회사 정보')
// 항목 이름 요약(itemLabel)은 실적 제목 · 인증명처럼 있는 것만 온다. 없으면 항목 종류 이름으로
const nameOf = (r: AdminChangeReview) => (r.targetType === 'DOCUMENT' ? r.documentName ?? '이름 없는 자료' : r.itemLabel ?? fieldLabel(r.itemField))

/** 확인 대기가 있을 때만 보인다(없으면 아무것도 그리지 않음). 불러오기에 실패하면 0건처럼 숨기지 않고 실패 안내를 보인다(11-12) */
export default function AdminChangeReviews({ companyId }: { companyId: string }) {
  const [items, setItems] = useState<AdminChangeReview[]>([])
  const [sending, setSending] = useState<string | null>(null)
  // 지우기 확인 중인 보류(지우면 관련 분석이 무효가 되고 다시 판정한다)
  const [confirming, setConfirming] = useState<string | null>(null)
  const [error, setError] = useState<Error | null>(null)
  const load = () => listAdminChangeReviews(companyId)
    .then(list => { setItems(list); setError(null) })
    .catch(reason => setError(reason instanceof Error ? reason : new Error(String(reason))))
  useEffect(() => { void load() }, [companyId]) // eslint-disable-line react-hooks/exhaustive-deps
  if (!items.length) return error ? (
    <section>
      <h2 className="text-[20px] font-bold tracking-[-0.02em]">이전 관리자가 넣은 자료</h2>
      <ApiProblem error={error} fallbackMessage="이전 관리자가 넣은 자료를 불러오지 못했습니다. 다시 시도해 주세요." retry={() => void load()} />
    </section>
  ) : null
  const decide = async (r: AdminChangeReview, decision: 'KEEP' | 'DELETE') => {
    setSending(r.reviewId)
    try {
      await decideAdminChangeReview(companyId, r.reviewId, decision, r.version)
      setItems(list => list.filter(i => i.reviewId !== r.reviewId))
      setConfirming(null)
      showToast(decision === 'KEEP' ? `'${nameOf(r)}'을(를) 그대로 둡니다.` : `'${nameOf(r)}'을(를) 지웠습니다.`)
    } catch (error) {
      // 412: 그사이 다른 곳에서 정함 · 409: 이미 정함 → 다시 불러온다. 503 ANALYSIS_INVALIDATION_FAILED는 아무것도 바뀌지 않음(메시지 그대로)
      if (error instanceof ApiError && (error.status === 412 || error.status === 409)) void load()
      showToast(error instanceof ApiError ? error.message : '저장하지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')
    } finally { setSending(null) }
  }
  const previous = items[0].previousAuthorName ?? '이전 관리자'
  return (
    <section>
      <h2 className="text-[20px] font-bold tracking-[-0.02em]">이전 관리자가 넣은 자료 {items.length}건</h2>
      <p className="mt-1 text-[14px] leading-relaxed text-muted">관리자가 바뀌어 {previous}이(가) 넣은 회사 정보와 자료를 그대로 둘지 정해 주십시오. 지우면 관련 공고를 다시 판정합니다.</p>
      <ul className="mt-4 border-t border-line">
        {items.map((r) => (
          <li key={r.reviewId} className="flex flex-wrap items-center gap-x-4 gap-y-2 border-b border-line py-4">
            <div className="min-w-0 flex-1 basis-60">
              <p className="break-words text-[15px] font-semibold">{nameOf(r)}</p>
              <p className="mt-0.5 text-[13px] text-muted">
                {r.targetType === 'DOCUMENT' ? '자료' : r.itemLabel ? fieldLabel(r.itemField) : '회사 정보 항목'}
                {r.targetType === 'DOCUMENT' && r.linkedItems.length > 0 && ` · 이 자료에서 넣은 항목 ${r.linkedItems.length}개도 함께 정해집니다`}
              </p>
            </div>
            <div className="flex gap-2">
              <Button type="button" disabled={!!sending} onClick={() => void decide(r, 'KEEP')} variant="line" size="md">그대로 두기</Button>
              <Button type="button" disabled={!!sending} onClick={() => setConfirming(confirming === r.reviewId ? null : r.reviewId)} variant="line" size="md" className="text-hot">지우기</Button>
            </div>
            {confirming === r.reviewId && (
              <div role="alertdialog" aria-label="지우기 확인" className="w-full rounded-md border border-line px-3.5 py-3 text-[14px]">
                <p>'{nameOf(r)}'{r.linkedItems.length > 0 && `과(와) 이 자료에서 넣은 항목 ${r.linkedItems.length}개`}을(를) 지웁니다. 이 자료로 판정한 결과는 무효가 되고 관련 공고를 다시 판정합니다. 되돌릴 수 없습니다.</p>
                <div className="mt-2 flex gap-2">
                  <button type="button" disabled={!!sending} onClick={() => void decide(r, 'DELETE')} className="inline-flex min-h-9 items-center rounded-md bg-hot px-3 text-[13px] font-semibold text-white">{sending === r.reviewId ? '지우는 중' : '지우기'}</button>
                  <Button type="button" onClick={() => setConfirming(null)} variant="line" size="md">취소</Button>
                </div>
              </div>
            )}
          </li>
        ))}
      </ul>
    </section>
  )
}
