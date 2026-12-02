import { Button } from './Button'

/**
 * 로그인 이어 가기(refresh)가 503 · 연결 끊김으로 실패했을 때(11-13). 로그인이 끝난 게 아니므로 로그아웃하지 않고 다시 시도하게 한다
 */
export function SessionRetry({ onRetry }: { onRetry: () => void }) {
  return (
    <div role="alert" className="flex min-h-svh flex-col items-center justify-center gap-4 bg-white px-4 text-center">
      <p className="text-[15px] font-semibold text-ink">서버에 연결하지 못했습니다.</p>
      <p className="-mt-2 text-[14px] text-muted">로그인은 유지되어 있습니다. 잠시 뒤 다시 시도해 주십시오.</p>
      <Button variant="line" size="md" onClick={onRetry}>다시 시도</Button>
    </div>
  )
}
