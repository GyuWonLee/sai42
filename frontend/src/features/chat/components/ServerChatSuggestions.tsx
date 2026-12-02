import { useEffect } from 'react'
import { ArrowRight } from 'lucide-react'
import type { RemoteChat } from '../hooks/useServerChat'

export default function ServerChatSuggestions({ remote, disabled, onSend }: { remote: RemoteChat; disabled: boolean; onSend: (question: string) => void }) {
  const { controller, current } = remote
  useEffect(() => {
    if (current.id && current.loaded && !current.loading && !current.suggestionsLoaded && !current.suggestionsLoading && !current.suggestionsError && current.phase === 'idle') void controller.loadSuggestions(current.key)
  }, [controller, current.id, current.key, current.loaded, current.loading, current.suggestionsLoaded, current.suggestionsLoading, current.suggestionsError, current.phase])
  return <section className="assistant-server-suggestions" aria-label="추천 질문">
    {current.suggestionsLoading ? <p role="status">추천 질문을 불러오고 있습니다.</p> : current.suggestionsError ? <p role="alert">{current.suggestionsError} <button type="button" disabled={disabled} onClick={() => void controller.loadSuggestions(current.key, true)}>다시 불러오기</button></p>
      : !current.id ? <button type="button" className="assistant-history-more" disabled={disabled} onClick={() => void controller.loadSuggestions(current.key, true)}>추천 질문 보기</button>
      : current.suggestionsLoaded && !current.suggestions.length ? <p>궁금한 내용을 직접 입력해 주세요.</p> : null}
    {!!current.suggestions.length && <div className="assistant-chat-examples">{current.suggestions.map(question => <button key={question} type="button" disabled={disabled} onClick={() => onSend(question)}><span>{question}</span><ArrowRight size={15} aria-hidden /></button>)}</div>}
  </section>
}
