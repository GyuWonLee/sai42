import type { MouseEventHandler } from 'react'
import { useState } from 'react'
import { Link } from '../../../shared/motion/NavigationMotion'
import { COMPANY_SIZE } from '../../company/lib/profileFacts'
import type { ChatInformationRequest, InformationResponse } from '../api/chatApi'
import type { RemoteChat } from '../hooks/useServerChat'
import { informationResponseText } from '../lib/chatInformation'
import { ChatDocumentPicker, ChatDocumentProgress } from './ChatInformationDocument'

const choices: Record<InformationResponse['responseType'], string> = { DIRECT_INPUT: '직접 입력', DOCUMENT: '자료 연결', NOT_AVAILABLE: '정보 없음·확인 어려움', LATER: '나중에 확인' }

export default function ChatInformationRequests({ remote, companyId, onLeave }: { remote: RemoteChat; companyId: string; onLeave: MouseEventHandler<HTMLAnchorElement> }) {
  return <>{remote.current.informationRequests.filter(request => request.status !== 'CLOSED').map(request => <InformationCard key={request.requestId} request={request} remote={remote} companyId={companyId} onLeave={onLeave} />)}</>
}

function InformationCard({ request, remote, companyId, onLeave }: { request: ChatInformationRequest; remote: RemoteChat; companyId: string; onLeave: MouseEventHandler<HTMLAnchorElement> }) {
  const { current, controller, snapshot } = remote
  const response = current.informationResponses[request.requestId]
  const [mode, setMode] = useState<InformationResponse['responseType'] | ''>('')
  const [value, setValue] = useState('')
  const [documentId, setDocumentId] = useState('')
  const [documentListVersion, setDocumentListVersion] = useState(0)
  const [reason, setReason] = useState<'UNKNOWN' | 'CONFIRMED_NOT_HELD' | 'EVIDENCE_UNAVAILABLE'>('UNKNOWN')
  const [confirmed, setConfirmed] = useState(false)
  const [periodStart, setPeriodStart] = useState('')
  const [periodEnd, setPeriodEnd] = useState('')
  const canRespond = snapshot.access?.dataBasis === 'COMPANY_SHARED' && request.status === 'OPEN'
  const busy = current.phase !== 'idle' || current.loading || Object.values(current.informationResponses).some(item => item.loading)
  const companyScope = request.scope?.target === 'COMPANY' && request.scope.field === request.field
  const directSupported = companyScope && request.field === 'companySize'
  const available = (Object.keys(choices) as InformationResponse['responseType'][]).filter(type => request.allowedResponses?.includes(type) && (type !== 'DIRECT_INPUT' || directSupported))
  const datesValid = !periodStart || !periodEnd || periodStart <= periodEnd
  const valid = mode === 'LATER' || mode === 'DIRECT_INPUT' && !!value && confirmed || mode === 'DOCUMENT' && !!documentId
    || mode === 'NOT_AVAILABLE' && (reason === 'UNKNOWN' || companyScope && confirmed && datesValid)
  const submit = async () => {
    if (!canRespond || busy || !valid) return
    let body: InformationResponse
    if (mode === 'DIRECT_INPUT') body = { responseType: mode, value, confirmed: true }
    else if (mode === 'DOCUMENT') body = { responseType: mode, documentId }
    else if (mode === 'NOT_AVAILABLE') body = reason === 'UNKNOWN' ? { responseType: mode, notAvailableReason: reason } : {
      responseType: mode, notAvailableReason: reason, confirmed: true,
      statementScope: { target: 'COMPANY', field: request.field, ...(periodStart ? { periodStart } : {}), ...(periodEnd ? { periodEnd } : {}) },
    }
    else body = { responseType: 'LATER' }
    const outcome = await controller.respondInformation(current.key, request.requestId, body)
    if (outcome === 'document-unavailable') {
      setDocumentId('')
      setDocumentListVersion(version => version + 1)
    }
  }
  return <section className="assistant-server-info" aria-label={request.field === 'companySize' ? '기업 규모 추가 정보 요청' : '추가 정보 요청'}>
    <b>{request.status === 'ANSWERED' ? '추가 정보 응답 완료' : request.status === 'DEFERRED' ? '나중에 확인할 정보' : '추가 정보 요청'}</b>
    <p>{request.reason || '회사 정보를 확인해 주세요.'}</p>
    {response?.result && <p role="status" className="assistant-info-result">{informationResponseText(response.result)}</p>}
    {response?.error && <p role="alert">{response.error} <button type="button" disabled={busy} onClick={() => void controller.load(current.key)}>대화 상태 다시 확인</button></p>}
    {canRespond && <form onSubmit={event => { event.preventDefault(); void submit() }}>
      <fieldset disabled={busy}><legend className="sr-only">추가 정보 응답</legend>
        <label>응답 방법<select value={mode} onChange={event => { setMode(event.target.value as typeof mode); setConfirmed(false) }}><option value="">선택해 주세요</option>{available.map(type => <option key={type} value={type}>{choices[type]}</option>)}</select></label>
        {mode === 'DIRECT_INPUT' && <>
          <label>기업 규모<select value={value} onChange={event => { setValue(event.target.value); setConfirmed(false) }}><option value="">선택해 주세요</option>{Object.entries(COMPANY_SIZE).filter(([code]) => code !== 'UNKNOWN').map(([code, label]) => <option key={code} value={code}>{label}</option>)}</select></label>
          <label className="assistant-info-confirm"><input type="checkbox" checked={confirmed} onChange={event => setConfirmed(event.target.checked)} />선택한 기업 규모를 회사 정보에 반영합니다.</label>
        </>}
        {mode === 'DOCUMENT' && <ChatDocumentPicker key={`${companyId}:${documentListVersion}`} companyId={companyId} value={documentId} onChange={setDocumentId} disabled={busy} onLeave={onLeave} />}
        {mode === 'NOT_AVAILABLE' && <>
          <label>확인 상태<select value={reason} onChange={event => { setReason(event.target.value as typeof reason); setConfirmed(false) }}>
            <option value="UNKNOWN">잘 모름</option>{companyScope && <><option value="CONFIRMED_NOT_HELD">보유하지 않음</option><option value="EVIDENCE_UNAVAILABLE">보유하지만 증빙 없음</option></>}
          </select></label>
          {reason === 'UNKNOWN' ? <p>회사 정보는 변경하지 않고, 정보 부족 상태를 유지합니다.</p> : <>
            <p>이 응답은 {request.field === 'companySize' ? '기업 규모' : '요청한 정보'}에만 적용됩니다. 회사의 다른 정보는 바꾸지 않습니다.</p>
            <div className="assistant-info-period"><label>적용 시작일 (선택)<input type="date" value={periodStart} onChange={event => { setPeriodStart(event.target.value); setConfirmed(false) }} /></label><label>적용 종료일 (선택)<input type="date" value={periodEnd} onChange={event => { setPeriodEnd(event.target.value); setConfirmed(false) }} /></label></div>
            {!datesValid && <p role="alert">종료일은 시작일보다 빠를 수 없습니다.</p>}
            <label className="assistant-info-confirm"><input type="checkbox" checked={confirmed} onChange={event => setConfirmed(event.target.checked)} />요청 항목과 적용 기간의 보유·증빙 상태를 확인했습니다.</label>
          </>}
        </>}
        {mode === 'LATER' && <p>회사 정보는 바꾸지 않고 나중에 확인할 정보로 남깁니다.</p>}
        {mode && <button className="assistant-info-submit" type="submit" disabled={!valid || busy}>{response?.loading ? '저장 중…' : mode === 'DIRECT_INPUT' ? '확인하고 회사 정보 반영' : mode === 'DOCUMENT' ? '선택한 자료 연결' : '응답 저장'}</button>}
      </fieldset>
    </form>}
    {request.status === 'OPEN' && snapshot.access?.dataBasis === 'PUBLIC_ONLY' && <p>회사 소속 확인 후 정보를 저장할 수 있습니다.</p>}
    <Link to="/company" onClick={onLeave}>회사 정보 확인</Link>
    {response?.documentId && current.id && <ChatDocumentProgress key={response.documentId} conversationId={current.id} requestId={request.requestId} documentId={response.documentId} onLeave={onLeave} />}
  </section>
}
