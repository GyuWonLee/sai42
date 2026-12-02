import { ArrowUp, History, LoaderCircle, Square } from 'lucide-react'
import { useEffect, useRef, type RefObject } from 'react'
import { DoorMark } from '../../../shared/brand/Logo'

export default function AssistantComposer({ value, onChange, onSend, onHistory, inputRef, disabled = false, sendNotice, accessPending = false, busy = false, onStop, placeholder = '사이42에게 물어보세요' }: {
  value: string
  onChange: (value: string) => void
  onSend: (value: string) => void
  onHistory?: () => void
  inputRef?: RefObject<HTMLTextAreaElement | null>
  disabled?: boolean
  sendNotice?: string | null
  accessPending?: boolean
  busy?: boolean
  onStop?: () => void
  placeholder?: string
}) {
  const localRef = useRef<HTMLTextAreaElement>(null)
  const ref = inputRef ?? localRef
  useEffect(() => {
    const input = ref.current
    if (!input) return
    input.style.height = 'auto'
    input.style.height = `${Math.min(input.scrollHeight, 104)}px`
  }, [value, ref])
  const canSend = !disabled && !sendNotice && !accessPending && !busy && !!value.trim()
  const send = () => {
    if (!canSend) return
    const text = value.trim()
    onSend(text)
    onChange('')
  }
  return <form className="assistant-mini-compose" onSubmit={event => { event.preventDefault(); send() }}>
    <span className="assistant-mini-mark" aria-hidden><DoorMark size={23} /></span>
    <textarea ref={ref} data-assistant-launcher rows={1} value={value} disabled={disabled || !!sendNotice} onChange={event => onChange(event.target.value)} aria-label="질문" placeholder={sendNotice || placeholder}
      onKeyDown={event => {
        if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) { event.preventDefault(); send() }
      }} />
    {(onHistory || disabled) && <button type="button" className="assistant-mini-history" onClick={onHistory} disabled={disabled || !onHistory} aria-label="대화 보기" aria-controls="assistant-side-panel"><History size={17} /></button>}
    {busy ? <button type="button" className="assistant-mini-send" disabled={disabled || !onStop} aria-label={onStop ? '답변 중지' : '대화 준비 중'} onClick={onStop}>{onStop ? <Square size={14} fill="currentColor" /> : <LoaderCircle size={18} className="animate-spin motion-reduce:animate-none" />}</button>
      : <button type="submit" className="assistant-mini-send" disabled={!canSend} aria-label="보내기"><ArrowUp size={18} /></button>}
  </form>
}
