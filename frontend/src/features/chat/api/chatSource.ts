import { useEffect } from 'react'
import { DEMO_MODE } from '../../../shared/api/httpClient'
import { warmNoticeChat } from './chatApi'
import { useServerChat } from '../hooks/useServerChat'
import { newGeneralKey } from '../model/conversation'

/*
 * 대화 데이터 통로(11-12): 화면(Assistant · 말풍선 · 검색 연결)은 이 함수만 쓰고 시연인지 묻지 않는다.
 * 서버는 대화 API(useServerChat), 시연(dev:demo)은 이 브라우저의 예시 답(대화 모델 · 공고 질문 답)으로 같은 화면을 채운다.
 * remote가 있으면 서버 대화, 없으면 예시 답
 */
type ChatSourceInput = Omit<Parameters<typeof useServerChat>[0], 'enabled'> & { connected: boolean }

export function useChatSource(input: ChatSourceInput) {
  const { connected, ...rest } = input
  const fromServer = !DEMO_MODE
  const enabled = fromServer && connected
  const serverChat = useServerChat({ ...rest, enabled })
  const { companyId, noticeId } = rest
  // 공고 화면을 열면 서버가 공고 원문 섹션을 미리 임베딩한다(첫 질문 지연 단축). 기다리지 않고 실패는 무시한다
  useEffect(() => {
    if (!enabled || !companyId || !noticeId) return
    warmNoticeChat(companyId, noticeId).catch(() => {})
  }, [enabled, companyId, noticeId])
  return {
    remote: fromServer ? serverChat : null,
    /** 대화를 쓸 수 없는 이유(서버 대화는 회사 연결 확인 뒤) */
    disabledReason: fromServer && !enabled ? '회사 연결 확인 후 대화할 수 있습니다' : undefined,
  }
}

/** 화면 위 말풍선 제안(예시 답이 있는 데이터에서만). 서버 대화에는 아직 이런 제안 API가 없다 */
export const CHAT_HINTS = DEMO_MODE

/** 새 대화 주소에 붙일 대화 키. 서버는 첫 질문 때 서버가 대화를 만들어 키가 없고, 예시 답은 이 브라우저 키 */
export const newThreadKey = (): string | null => DEMO_MODE ? newGeneralKey() : null
