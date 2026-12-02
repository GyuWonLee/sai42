import { api } from '../../../shared/api/httpClient'
import { showToast } from '../../../shared/ui/Toast'

/*
 * 재분석 요청 전달 상태(API 6.20, backend ReanalysisDispatchController).
 * 회사 정보를 바꾸면 서버가 분석 서버(BE3)로 재분석 요청을 보내고, 저장 응답에 그 요청 ID(dispatchRequestId)를 준다.
 * deliveryStatus: QUEUED(보내기 전) · DELIVERING · DELIVERED(BE3가 접수함 — 분석이 끝났다는 뜻은 아님) · FAILED(보내지 못함).
 * 관리자는 회사의 모든 요청, 일반 회원은 본인이 일으킨 요청만 볼 수 있다(그 밖은 404)
 */
export type DispatchView = {
  dispatchRequestId: string
  deliveryStatus: 'QUEUED' | 'DELIVERING' | 'DELIVERED' | 'FAILED' | string
  analysisJobId: string | null
  disposition: 'CREATED' | 'DUPLICATE' | 'MERGED' | 'STALE_IGNORED' | null
  deliveredAt: string | null
  attemptCount: number
  nextRetryAt: string | null
  lastError: string | null
}

export const getReanalysisDispatch = (companyId: string, dispatchRequestId: string) =>
  api<DispatchView>('GET', `/companies/${companyId}/reanalysis-dispatches/${dispatchRequestId}`).then(({ data }) => data)

const watching = new Set<string>()
const INTERVAL = 5000
const MAX_TRIES = 24 // 2분

/**
 * 저장 뒤 재분석 요청이 분석 서버에 잘 갔는지 뒤에서 확인한다(11-06). 저장할 때 이미 '분석을 다시 하고 있습니다'를 알렸으므로
 * 잘 가면(DELIVERED) 조용히 끝내고, 끝내 보내지 못했을 때(FAILED이고 다시 보낼 예정도 없음)만 알린다.
 * 2분이 지나도 보내기 전이면(분석 서버 준비 전 등) 그만 본다. 화면을 옮겨도 계속 본다(같은 요청은 한 번만)
 */
export function watchReanalysis(companyId: string, dispatchRequestId: string | null | undefined) {
  if (!dispatchRequestId || watching.has(dispatchRequestId)) return
  watching.add(dispatchRequestId)
  let tries = 0
  const tick = async () => {
    tries += 1
    try {
      const view = await getReanalysisDispatch(companyId, dispatchRequestId)
      if (view.deliveryStatus === 'DELIVERED') return watching.delete(dispatchRequestId)
      if (view.deliveryStatus === 'FAILED' && !view.nextRetryAt) {
        watching.delete(dispatchRequestId)
        return showToast('회사 정보는 저장했지만 분석 요청을 보내지 못했습니다. 잠시 뒤 다시 저장해 주십시오.')
      }
    } catch {
      // 볼 수 없는 요청(권한 · 없음)이거나 일시 오류면 그만 본다
      return watching.delete(dispatchRequestId)
    }
    if (tries < MAX_TRIES) setTimeout(() => void tick(), INTERVAL)
    else watching.delete(dispatchRequestId)
  }
  setTimeout(() => void tick(), INTERVAL)
}
