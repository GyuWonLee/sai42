import { useEffect, useState } from 'react'
import { copyText } from '../lib/clipboard'
import { Button } from './Button'

export default function CopyButton({ text, label = '문의 문장 복사' }: { text: string; label?: string }) {
  const [state, setState] = useState<'idle' | 'copying' | 'copied'>('idle')
  const [error, setError] = useState('')
  useEffect(() => { setState('idle'); setError('') }, [text])
  async function copy() {
    setState('copying'); setError('')
    try { await copyText(text); setState('copied') }
    catch (cause) { setState('idle'); setError((cause as Error).message) }
  }
  return <div className="space-y-2"><Button type="button" title={text} variant="line" size="md" disabled={state === 'copying'} onClick={() => void copy()}>{state === 'copying' ? '복사 중…' : label}</Button>{state === 'copied' && <p role="status" className="text-sm text-muted">복사했습니다.</p>}{error && <div><p role="alert" className="text-sm text-muted">{error}</p><textarea readOnly aria-label="직접 복사할 문장" value={text} className="form-textarea mt-2 min-h-24" onFocus={event => event.currentTarget.select()} /></div>}</div>
}
