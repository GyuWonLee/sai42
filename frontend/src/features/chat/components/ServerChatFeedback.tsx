import type { RemoteChat } from '../hooks/useServerChat'
import { trialAllowance } from '../lib/chatPresentation'

export function ServerChatAccess({ remote }: { remote: RemoteChat }) {
  const { snapshot, controller } = remote
  const accessNotice = remote.accessPending ? '대화 이용 상태를 확인하고 있습니다.' : remote.accessNotice
  const allowance = snapshot.access && trialAllowance(snapshot.access)
  const canRefresh = !!snapshot.accessError || !!snapshot.access && !snapshot.access.available && snapshot.access.blockedReason !== 'CHAT_TRIAL_EXHAUSTED'
  if (!allowance && !accessNotice) return null
  return <div className="assistant-server-feedback" role="status">
    {allowance && <p>{allowance}</p>}
    {accessNotice && <p>{accessNotice} {canRefresh && <button type="button" onClick={() => void controller.refreshAccess()}>이용 상태 확인</button>}</p>}
  </div>
}

export default function ServerChatFeedback({ remote, list = false }: { remote: RemoteChat; list?: boolean }) {
  const { controller, current, snapshot } = remote
  if (list) return <div className="assistant-server-feedback">
    {snapshot.listLoading && <p role="status">대화 목록을 불러오고 있습니다.</p>}
    {!snapshot.listLoading && snapshot.listError && <p role="alert">{snapshot.listError} <button type="button" onClick={() => void controller.loadList()}>다시 불러오기</button></p>}
    {!snapshot.listLoading && !snapshot.listError && !snapshot.list.length && <p>아직 나눈 대화가 없어요.</p>}
    {snapshot.listHasMore && <button type="button" disabled={snapshot.listLoading} onClick={() => void controller.loadList(true)}>대화 더 보기</button>}
  </div>
  return <div className="assistant-server-feedback">
    {current.loading && <p role="status">대화를 불러오고 있습니다.</p>}
    {current.phase === 'preparing' && <p role="status">추천 질문을 위한 대화를 준비하고 있습니다.</p>}
    {current.phase === 'recovering' && <p role="status">저장된 답변을 확인하고 있습니다.</p>}
    {current.phase === 'cancelling' && <p role="status">답변을 중지하고 있습니다.</p>}
    {current.error && current.error !== remote.accessNotice && <p role="alert">{current.error} {current.id && <button type="button" disabled={current.loading || current.phase === 'recovering' || current.phase === 'cancelling'} onClick={() => void (current.loaded ? controller.recover(current.key) : controller.load(current.key))}>{current.loaded ? '상태 다시 확인' : '대화 다시 불러오기'}</button>}</p>}
  </div>
}
