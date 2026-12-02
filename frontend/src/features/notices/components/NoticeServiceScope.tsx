import type { NoticeServiceScope as ServiceScope } from '../api/noticeApi'

/** Field classification is separate from company eligibility and recommendation ranking. */
export default function NoticeServiceScope({ scope, detailed = false }: { scope: ServiceScope | null | undefined; detailed?: boolean }) {
  const status = scope?.status
  if (!status || status === 'IN_SERVICE_SCOPE') return null
  const label = status === 'OUT_OF_SERVICE_SCOPE' ? '서비스 범위 밖' : '분야 확인 필요'
  const badge = <span className="notice-scope-tag" data-scope={status}>{label}</span>
  if (!detailed) return badge
  return <section className="notice-service-scope" aria-label="공고 분야 분류">
    {badge}{scope?.reason?.trim() && <p className="notice-scope-reason">{scope.reason}</p>}
  </section>
}
