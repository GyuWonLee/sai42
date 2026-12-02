import { ArrowRight, Check, FileText, Lock } from 'lucide-react'
import { useEffect, useMemo, useState, type ReactNode } from 'react'
import { useSearchParams } from 'react-router'
import { Link } from '../../../shared/motion/NavigationMotion'
import { btn } from '../../../shared/ui/controlStyles'
import { Button, buttonClass } from '../../../shared/ui/Button'
import PageHeader from '../../../shared/ui/PageHeader'
import { useAccess } from '../components/CompanyAccess'
import { useStore } from '../../../app/store'
import { dateKo, dayIso } from '../../notices/lib/noticeFormat'
import { affKey, withoutCompany } from '../lib/verification'
import { affiliationStatus, canWithdraw, documentLabel, documentSlot, joinRequestOf, needsNewRequest, useVerifyLocal, type AffiliationStatus, type JoinRequest, type VerifyLocal } from '../lib/verificationRequests'
import { useReloadServerUser } from '../../../app/layout/AppLayout'
import { showToast } from '../../../shared/ui/Toast'
import { ApiError } from '../../../shared/api/httpClient'
import { isOpenVerification, type VerificationView } from '../api/verificationApi'
import { affiliationSource, changeJoin, claimSource, joinStatus, verifyScenario, type AffiliationGateway, type ClaimGateway } from '../api/verificationSource'
import { AUTO_CHECK_REASON } from '../api/authApi'
import type { AutoCheckFailure } from '../lib/verification'

/** 서버 일시(UTC) → 한국 날짜 YYYY-MM-DD */
const kstDate = (iso: string) => new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Seoul' }).format(new Date(iso))

// 재직 증빙으로 받는 서류(하나 고른다). 사업자등록증만 내는 것은 받지 않는다(API 6.6)
type ProofFiles = { registration: File; proof: File }
const STAGES = ['자동 확인 실패', '서류 제출', '운영자 검토', '확인 완료']
// 화면 제목(API 4.1 · 4.2 화면 표현)
const AFFILIATION_TITLE: Record<AffiliationStatus, string> = { DOCUMENTS_REQUIRED: '소속 확인 필요', OPERATOR_REVIEW_PENDING: '확인 진행 중', RESUBMISSION_REQUIRED: '서류 보완 요청', APPROVED: '회사 확인 완료', REJECTED: '확인 반려', WITHDRAWN: '확인 신청 철회', SUPERSEDED: '가입 승인 대기', EXPIRED: '확인 요청 만료' }
const JOIN_TITLE = { PENDING: '가입 승인 대기', REJECTED: '가입 반려', CANCELLED: '기업 연결 필요', REMOVED: '기업 연결 필요' } as const
type Profile = NonNullable<Parameters<ReturnType<typeof useStore>['login']>[0]>

/** 확인 단계: 지금 단계는 남색 칸, 지난 단계는 체크(한쪽 색 선 없이 칸 배경으로) */
export function VerificationSteps({ at }: { at: number }) {
  return (
    <ol className="flex flex-wrap gap-1.5" aria-label="운영자 확인 단계">
      {STAGES.map((s, i) => (
        <li key={s} aria-current={i === at ? 'step' : undefined} className={`inline-flex h-8 items-center gap-1.5 rounded-md px-2.5 text-[13px] font-semibold ${i === at ? 'bg-indigo text-white' : i < at ? 'bg-indigo-soft text-indigo' : 'bg-mist text-faint'}`}>
          {i < at ? <Check className="size-3.5" strokeWidth={3} /> : <span className="tabular-nums">{i + 1}</span>}
          {s}
        </li>
      ))}
    </ol>
  )
}


/** 되돌리기 어려운 일(철회 · 취소)은 한 번 더 묻는다 */
function Confirm({ label, question, confirmLabel, onConfirm }: { label: string; question: string; confirmLabel: string; onConfirm: () => void }) {
  const [open, setOpen] = useState(false)
  if (!open) return <button type="button" onClick={() => setOpen(true)} className="text-[14px] font-semibold text-muted underline-offset-4 hover:text-ink hover:underline">{label}</button>
  return (
    <div role="alertdialog" aria-label={label} className="w-full rounded-lg bg-mist px-4 py-3 text-[14px]">
      <p className="leading-relaxed">{question}</p>
      <div className="mt-3 flex gap-2">
        <Button variant="fill" className="bg-hot hover:bg-hot" onClick={() => { setOpen(false); onConfirm() }}>{confirmLabel}</Button>
        <Button type="button" onClick={() => setOpen(false)} variant="line" size="md">돌아가기</Button>
      </div>
    </div>
  )
}

/**
 * 확인 요청(관리자 후보) · 가입 요청(승인 대기). BE1 2026-10-26, API v3 4.1 · 4.2 · 6.4 · 6.6:
 * 관리자 후보는 사업자등록증 + 재직 증빙을 내고 운영자가 승인 · 반려 · 재제출 요청을 한다. 진행 중에는 철회할 수 있고,
 * 반려 · 철회 · 만료로 끝난 요청에는 서류를 다시 낼 수 없어(409) 새 요청을 만든다. 다른 직원이 관리자로 확정되면 요청은 대체되고 승인 대기로 바뀐다.
 * 승인 대기는 낼 서류 없이 관리자 승인을 기다리고, 요청을 취소하거나 관리자 이의제기를 할 수 있다. 둘 다 그동안은 조회 전용.
 * 요청을 취소했거나 · 반려되었거나 · 관리자가 내보내면 연결 없음이 되어 가입 재요청 · 이의제기 · 예전 저장 공고 조회 · 해제만 한다
 */
export default function Verify() {
  const { user, reviews, review, submitProof, login } = useStore()
  const { status } = useAccess()
  const key = user ? affKey(user) : ''
  const [local, update] = useVerifyLocal(key)
  const [params, setParams] = useSearchParams()
  const scenario = verifyScenario(params)
  const result = reviews[key]
  const proof = user?.proof
  const [serverAff, setServerAff] = useState<AffiliationStatus | null>(null)
  // 낸 서류 기록을 지운다(철회 · 대체 · 만료 · 새 요청: 원본은 파기되고 지금 요청에는 낸 서류가 없다)
  const clearProof = () => user && login({ id: user.id, proof: undefined } as Profile)

  // 개발 서버 전용 시나리오: ?verify=resubmit | rejected | expired | superseded | join-rejected
  useEffect(() => {
    if (!scenario || !user) return
    const today = dayIso(0)
    if (status === 'candidate') {
      if ((scenario === 'resubmit' || scenario === 'rejected') && !proof) submitProof(['사업자등록증', '재직증명서'])
      if (scenario === 'resubmit') { update({ ended: undefined }); review(key, 'resubmit', '재직 증빙의 발급일을 확인할 수 없습니다. 최근 3개월 안에 발급한 서류로 다시 내 주십시오', ['EMPLOYMENT_CERTIFICATE']) }
      if (scenario === 'rejected') { update({ ended: undefined }); review(key, 'rejected', '사업자등록증의 상호와 가입한 회사명이 다릅니다') }
      if (scenario === 'expired') { review(key, null); clearProof(); update({ ended: 'EXPIRED' }) }
      if (scenario === 'superseded') {
        review(key, null)
        login({ id: user.id, proof: undefined, autoCheck: undefined, verification: 'joining', role: '멤버' } as Profile)
        update({ ended: 'SUPERSEDED', converted: today, join: { status: 'PENDING', at: today, source: 'ADMIN_CANDIDATE_CONVERTED' } })
      }
    }
    if (status === 'joining' && scenario === 'join-rejected') {
      update({ join: { ...joinRequestOf(local), status: 'REJECTED', at: today, reason: '회사 구성원 명단에서 확인되지 않습니다' } })
      login({ id: user.id, verification: 'detached' } as Profile)
    }
    setParams({}, { replace: true })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [scenario])

  const reloadServerUser = useReloadServerUser()
  const aff = affiliationStatus(proof, result, local)
  // 11-11: 소속 확인 화면은 하나(ServerAffiliation). 데이터 통로(verificationSource)가 서버 API · 시연 저장소를 정한다
  const affiliation = useMemo(() => affiliationSource(
    { companyId: user?.companyId ?? null, reload: reloadServerUser },
    { key, aff, proofAt: proof?.at ?? null, result, local, update, review, submitProof, clearProof },
  ), [user?.companyId, key, aff, proof, result, local.round]) // eslint-disable-line react-hooks/exhaustive-deps
  if (!user) return null
  const join = joinOf(status === 'detached', local)
  // 서버 관리자 후보는 서버 요청 상태로 제목을 정한다(ServerAffiliation이 알려 줌)
  const shownAff = status === 'candidate' && serverAff ? serverAff : aff
  const title = status === 'verified' ? '회사 확인 완료' : withoutCompany(status) ? JOIN_TITLE[join.status] : AFFILIATION_TITLE[shownAff]

  return (
    <div className="workspace-page mx-auto max-w-3xl px-5 pb-32 pt-10 sm:px-8">
      <PageHeader title={title} eyebrow={user.company} description={user.email} />

      {withoutCompany(status) ? (
        <Joining company={user.company} claimKey={`claim:${user.bizNo}:${user.email}`} detached={status === 'detached'} local={local} update={update} />
      ) : status === 'candidate' ? (
        <ServerAffiliation key={affiliation.viewKey} gateway={affiliation.gateway} companyId={affiliation.companyId} company={user.company} autoCheck={user.autoCheck} storedId={local.verificationId} remember={(verificationId) => update({ verificationId })} onStatus={setServerAff} />
      ) : status === 'verified' ? (
        <section className="workspace-panel mt-8 p-5 sm:p-7">
          <VerificationSteps at={3} />
          <p className="mt-6 flex items-center gap-2 text-[17px] font-bold"><Check className="size-5 text-teal" strokeWidth={2.5} /> 이제 모든 기능을 쓸 수 있습니다</p>
          <p className="mt-2 text-[15px] leading-relaxed text-muted">{result ? `${dateKo(result.at)}에 운영자가 확인했습니다. 낸 서류 원본은 파기했습니다.` : '가입할 때 회사 확인을 마쳤습니다.'} {user.company}의 기업 관리자로 회사 정보를 채우고 공고 준비를 시작할 수 있습니다.</p>
          <Link to="/home" className={buttonClass('fill', 'md', 'mt-6')}>맞춤 공고 보기 <ArrowRight className="size-4" /></Link>
        </section>
      ) : null}
    </div>
  )
}

/** 연결 없음인데 남은 가입 요청 기록이 없으면 관리자가 내보낸 경우다(시연 계정 '연결 없음') */
const joinOf = (detached: boolean, local: VerifyLocal): JoinRequest => {
  const join = joinRequestOf(local)
  return detached && join.status === 'PENDING' ? { status: 'REMOVED', at: local.join?.at ?? dayIso(-2), source: 'SIGNUP' } : join
}

/**
 * 승인 대기(API 4.1 규칙 5): 가입 요청 확인 · 취소, 관리자 이의제기.
 * 연결 없음(내보내짐 · 요청 취소 · 반려): 가입 재요청, 관리자 이의제기, 예전에 저장한 공고 조회 · 해제. 그 밖에는 전체 공고 조회만
 */
function Joining({ company: companyName, claimKey, detached, local, update }: { company: string; claimKey: string; detached: boolean; local: VerifyLocal; update: (patch: Partial<VerifyLocal>) => void }) {
  const { user, reviews, login, notices, saved, toggleSave } = useStore()
  // 서버 계정은 승인 대기 동안 회사 정보를 볼 수 없어 회사 이름을 모를 수 있다(가입 때 쓴 이름이 없으면 '회사')
  const company = companyName || '회사'
  const join = joinOf(detached, local)
  // 요청을 취소하면 연결 없음, 다시 요청하면 승인 대기가 된다
  const relink = (verification: 'joining' | 'detached') => user && login({ id: user.id, verification } as Profile)
  const savedNotices = notices.filter((n) => saved.includes(n.id))
  const [message, setMessage] = useState('')

  // 서버 계정(API 6.4): 요청 상태는 내 정보(/users/me의 joinRequest)로 맞춘다. 관리자가 승인해도 서버가 알려 주지 않아서
  // 이 화면에 들어올 때 · 다른 탭에서 돌아올 때 다시 확인한다. 요청을 취소하면 서버가 companyId를 비워서 lastCompanyId로 다시 요청한다
  const reload = useReloadServerUser()
  const companyId = user?.companyId ?? user?.lastCompanyId ?? null
  const [requestId, setRequestId] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [failed, setFailed] = useState<string | null>(null)
  const sync = async () => {
    try {
      const reloaded = await joinStatus(reload)
      if (!reloaded) return
      const { me } = reloaded
      const request = me.joinRequest
      setRequestId(request?.status === 'PENDING' ? request.requestId : null)
      if (me.connectionStatus === 'CONNECTED') return showToast('가입이 승인되었습니다. 이제 회사 정보와 맞춤 공고를 함께 씁니다.')
      if (request?.status === 'PENDING' || request?.status === 'REJECTED') update({ join: { status: request.status, at: kstDate(request.requestedAt), source: 'SIGNUP', ...(request.rejectionReason ? { reason: request.rejectionReason } : {}) } })
      else if (joinRequestOf(local).status === 'PENDING') update({ join: { ...joinRequestOf(local), status: 'CANCELLED', at: dayIso(0) } })
    } catch { /* 다시 확인하지 못해도 지금 화면은 그대로 둔다 */ }
  }
  useEffect(() => {
    void sync()
    const onVisible = () => { if (document.visibilityState === 'visible') void sync() }
    document.addEventListener('visibilitychange', onVisible)
    return () => document.removeEventListener('visibilitychange', onVisible)
  }, []) // eslint-disable-line react-hooks/exhaustive-deps
  const send = async (work: () => Promise<unknown>) => {
    setBusy(true)
    setFailed(null)
    try { await work() } catch (error) {
      setFailed(error instanceof Error && error.message ? error.message : '요청을 보내지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')
    } finally { setBusy(false) }
  }
  // 요청 취소 · 다시 요청: 데이터 통로가 서버(API 6.4)로 보내거나 시연 기록을 바꾼다
  const cancel = () => void send(() => changeJoin('cancel', { companyId, requestId, message: '', local: () => update({ join: { ...join, status: 'CANCELLED', at: dayIso(0) } }), relink: () => relink('detached'), after: sync }))
  const rerequest = () => void send(async () => {
    await changeJoin('rerequest', { companyId, requestId, message: message.trim(), local: () => update({ join: { status: 'PENDING', at: dayIso(0), source: 'RE_REQUEST', ...(message.trim() ? { message: message.trim() } : {}) } }), relink: () => relink('joining'), after: sync })
    setMessage('')
  })
  const claimResult = reviews[claimKey]
  // 11-11: 이의제기 화면은 하나. 데이터 통로가 서버 API · 시연 기록을 정한다
  const claim = claimSource({ companyId, reload, claimId: local.claimId }, { local, claimResult, update })

  return (
    <>
      {local.converted && (
        <div role="status" className="mt-8 rounded-lg bg-mist px-4 py-4 text-[14px]">
          <p className="font-semibold">관리자 후보에서 가입 승인 대기로 바뀌었습니다 <span className="font-normal text-muted">· {dateKo(local.converted)}</span></p>
          <p className="mt-1.5 leading-relaxed text-muted">같은 회사의 다른 직원이 기업 관리자로 확정되어 진행 중이던 소속 확인 요청은 종료되었고, 낸 서류는 파기했습니다. 새 관리자에게 가입 요청이 자동으로 전달되었습니다. 승인될 때까지 맞춤 공고와 사이42에게 묻기는 쓸 수 없습니다. 관리자 권한이 본인에게 있어야 한다면 아래에서 이의제기를 신청할 수 있습니다.</p>
        </div>
      )}

      <section className="workspace-panel mt-8 p-5 sm:p-7">
        {join.status === 'PENDING' && (
          <>
            <p className="flex items-center gap-2 text-[17px] font-bold"><Lock className="size-5 text-amber" /> {company} 관리자에게 가입 요청을 보냈습니다</p>
            <p className="mt-2 text-[15px] leading-relaxed text-muted">이미 기업 관리자가 있는 회사라 관리자가 승인해야 회사 정보 · 맞춤 공고 · 참여 준비를 함께 씁니다. 승인 전에는 전체 공고 목록과 공고 원문만 볼 수 있습니다. 낼 서류는 없습니다.</p>
            <p className="mt-3 text-[13px] tabular-nums text-faint">요청일 {dateKo(join.at)}{join.message ? ` · 남긴 말: ${join.message}` : ''}</p>
            <div className="mt-6 flex flex-wrap items-center gap-x-5 gap-y-3">
              <Link to="/notices" className={buttonClass('line', 'md')}>전체 공고 보기 <ArrowRight className="size-4" /></Link>
              <Confirm label="가입 요청 취소" question="취소하면 회사와의 연결이 끊기고 관리자에게 간 요청도 사라집니다. 나중에 같은 회사에 다시 요청할 수 있습니다." confirmLabel="요청 취소하기" onConfirm={cancel} />
              {<button type="button" disabled={busy} onClick={() => void sync()} className={btn.text}>승인됐는지 다시 확인</button>}
            </div>
          </>
        )}
        {join.status !== 'PENDING' && (
          <>
            {join.status === 'REMOVED' ? (
              <>
                <p className="text-[17px] font-bold">{company}와 연결이 끊겼습니다</p>
                <p className="mt-2 text-[15px] leading-relaxed text-muted">기업 관리자가 회사 구성원에서 내보냈습니다. 회사 정보 · 맞춤 공고 · 참여 준비는 볼 수 없고, 전체 공고와 예전에 저장한 공고만 볼 수 있습니다. 같은 회사에 다시 가입을 요청할 수 있습니다.</p>
              </>
            ) : join.status === 'REJECTED' ? (
              <>
                <p className="text-[17px] font-bold text-hot">가입 요청이 반려되었습니다</p>
                <p className="mt-2 text-[15px] leading-relaxed">{join.reason ?? '관리자가 사유를 남기지 않았습니다'}</p>
                <p className="mt-2 text-[14px] leading-relaxed text-muted">회사 관리자에게 확인한 뒤 다시 요청하거나, 관리자가 잘못 지정되었다면 이의제기를 신청할 수 있습니다.</p>
              </>
            ) : (
              <>
                <p className="text-[17px] font-bold">가입 요청을 취소했습니다</p>
                <p className="mt-2 text-[15px] leading-relaxed text-muted">지금은 {company}와 연결되어 있지 않습니다. 같은 회사에 다시 요청할 수 있습니다.</p>
              </>
            )}
            <label className="mt-6 block">
              <span className="text-[14px] font-semibold">관리자에게 남길 말 <span className="font-normal text-faint">(선택)</span></span>
              <textarea rows={2} maxLength={200} value={message} onChange={(e) => setMessage(e.target.value)} className="form-textarea mt-2" placeholder="예: 사업개발팀 박지훈입니다. 입찰 준비를 함께하려고 합니다." />
            </label>
            <Button type="button" disabled={busy} onClick={rerequest} variant="fill" size="md" className="mt-4">
              {busy ? '요청 보내는 중' : '가입 다시 요청하기'}
            </Button>
          </>
        )}
        {/* 서버가 거절한 이유(관리자 없음 409 JOIN_APPROVAL_UNAVAILABLE · 이미 처리된 요청 등) */}
        {failed && <p role="alert" className="mt-4 text-[14px] leading-relaxed text-hot">{failed}</p>}
      </section>

      {/* 연결 없음: 예전에 저장한 공고는 보고 해제할 수 있다(새로 저장은 못 한다) */}
      {detached && (
        <section className="workspace-panel mt-6 p-5 sm:p-7">
          <h2 className="section-title">저장해 둔 공고 {savedNotices.length}건</h2>
          {savedNotices.length ? (
            <ul className="mt-4 divide-y divide-line border-y border-line">
              {savedNotices.map((n) => (
                <li key={n.id} className="flex items-center gap-3 py-3">
                  <Link to={`/notices/${n.id}`} className="min-w-0 flex-1">
                    <span className="block truncate text-[15px] font-semibold hover:underline">{n.title}</span>
                    <span className="block truncate text-[13px] text-muted">{n.agency}</span>
                  </Link>
                  <Button type="button" onClick={() => toggleSave(n.id)} variant="line" size="md">저장 해제</Button>
                </li>
              ))}
            </ul>
          ) : (
            <p className="mt-2 text-[15px] text-muted">저장해 둔 공고가 없습니다.</p>
          )}
        </section>
      )}

      <ServerAdminClaim key={claim.viewKey} gateway={claim.gateway} companyId={claim.companyId} storedId={claim.storedId} remember={(claimId) => { if (claim.remember) update({ claimId }) }} />
    </>
  )
}

/** 서버 일시 → '11월 8일' */
const dayKo = (iso: string | null | undefined) => (iso ? dateKo(kstDate(iso)) : '')
const failMessage = (error: unknown, fallback: string) => (error instanceof ApiError ? error.message : fallback)

/** 낸 서류 줄(회차가 여럿이면 가장 최근 회차만) */
function SubmittedDocuments({ view }: { view: VerificationView }) {
  const last = Math.max(0, ...view.documents.map(d => d.submissionNo))
  const latest = view.documents.filter(d => d.submissionNo === last)
  if (!latest.length) return null
  return (
    <ul className="mt-4 flex flex-wrap gap-1.5">
      {latest.map((d) => <li key={d.documentType} className="inline-flex items-center gap-1 rounded-md bg-mist px-2 py-1 text-[13px] text-muted"><FileText className="size-3.5" /> {documentLabel(d.documentType)}</li>)}
    </ul>
  )
}

/**
 * 관리자 후보의 소속 확인 — 서버(API 6.6, 11-08). 화면에 들어오면 기억해 둔 요청을 읽고, 없으면 확인 요청 만들기(진행 중이면 그 요청)를 부른다.
 * 서류 제출 · 철회 · 새 요청을 서버로 보내고, 운영자가 승인하면(APPROVED) 내 정보를 다시 받아 관리자로 바뀐다.
 * 다른 직원이 관리자로 확정되면(SUPERSEDED) 승인 대기가 되므로 내 정보를 다시 받는다
 */
function ServerAffiliation({ companyId, autoCheck, storedId, remember, onStatus, gateway }: { companyId: string | null; company: string; autoCheck?: string; storedId?: string; remember: (id: string) => void; onStatus: (status: AffiliationStatus) => void; gateway: AffiliationGateway }) {
  const reload = gateway.reload ?? (() => Promise.resolve())
  const [view, setView] = useState<VerificationView | null>(null)
  const [busy, setBusy] = useState(false)
  const [failed, setFailed] = useState<string | null>(null)
  const show = (next: VerificationView, changed = false) => {
    setView(next)
    onStatus(next.status)
    if (next.verificationId !== storedId) remember(next.verificationId)
    // 승인 · 대체: 회원 상태가 바뀌었으니 내 정보를 다시 받는다(화면도 그 상태로 바뀐다).
    // 서류 제출 · 철회 · 새 요청 뒤에도 연결 상태(AFFILIATION_IN_PROGRESS 등)가 바뀌어 다시 받는다(BE1 안내 2.14)
    if (changed || next.status === 'APPROVED' || next.status === 'SUPERSEDED') void reload().catch(() => undefined)
  }
  const load = async () => {
    if (!companyId) return setFailed('회사를 찾지 못했습니다. 다시 로그인해 주십시오.')
    try {
      // 11-10: 진행 중 요청은 내 정보에서 찾는다(다른 PC에서도). 없으면 이 브라우저가 기억한 요청(끝난 결과), 그것도 없으면 새로 만든다
      const openId = await gateway.open(companyId)
      const id = openId ?? storedId
      show(id ? await gateway.get(id).catch(() => gateway.reapply(companyId)) : await gateway.reapply(companyId))
    }
    catch (error) { setFailed(failMessage(error, '확인 요청을 불러오지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')) }
  }
  useEffect(() => {
    void load()
    // 운영자 처리 결과는 알려 주지 않아서, 다른 탭에서 돌아올 때 다시 읽는다
    const onVisible = () => { if (document.visibilityState === 'visible') void load() }
    document.addEventListener('visibilitychange', onVisible)
    return () => document.removeEventListener('visibilitychange', onVisible)
  }, []) // eslint-disable-line react-hooks/exhaustive-deps
  const run = async (work: () => Promise<VerificationView>, fallback: string) => {
    setBusy(true); setFailed(null)
    try { show(await work(), true) } catch (error) {
      setFailed(failMessage(error, fallback))
      // 409(그사이 끝남 · 이미 처리됨): 지금 상태를 다시 보여 준다
      if (error instanceof ApiError && error.status === 409 && view) void gateway.get(view.verificationId).then(setView).catch(() => undefined)
    } finally { setBusy(false) }
  }
  const submit = (files?: ProofFiles) => {
    if (!view) return
    if (!files) return setFailed('서류 파일을 다시 골라 주십시오.')
    void run(() => gateway.submit(view.verificationId, files.registration, files.proof), '서류를 내지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')
  }
  if (!view) return <section className="verify-card mt-8">{failed ? <p role="alert" className="text-[14px] text-hot">{failed}</p> : <p className="text-[15px] text-muted">확인 요청을 불러오는 중입니다.</p>}</section>
  const aff = view.status
  const autoReason = view.autoResultReason ? AUTO_CHECK_REASON[view.autoResultReason as AutoCheckFailure] ?? autoCheck : autoCheck
  const due = view.documentsDueAt && (aff === 'DOCUMENTS_REQUIRED' || aff === 'RESUBMISSION_REQUIRED') ? `${dayKo(view.documentsDueAt)}까지` : null
  const step = aff === 'APPROVED' ? 2 : aff === 'OPERATOR_REVIEW_PENDING' ? 1 : 0
  // 11-08: 글을 줄였다. 단계 한 줄 → 지금 할 일(제목 하나 + 짧은 보조 줄) → 서류 칸 → 철회는 맨 아래 작게
  return (
    <section className="verify-card mt-8">
      <ol className="verify-steps" aria-label="확인 단계">
        {['서류 제출', '운영자 검토', '확인 완료'].map((label, i) => <li key={label} aria-current={i === step ? 'step' : undefined} className={i === step ? 'is-current' : i < step ? 'is-done' : ''}>{label}</li>)}
      </ol>

      {aff === 'DOCUMENTS_REQUIRED' && <>
        <h2 className="verify-title">서류 두 가지를 내 주십시오</h2>
        <p className="verify-meta">{[view.method === 'AUTO' && autoReason ? `자동 확인 실패 · ${autoReason}` : null, due && `${due} 제출`].filter(Boolean).join('  ·  ')}</p>
        <CompactProofForm submitLabel="확인 요청하기" busy={busy} onSubmit={submit} />
      </>}

      {aff === 'RESUBMISSION_REQUIRED' && <>
        <h2 className="verify-title">{view.requiredDocumentTypes.length ? `${view.requiredDocumentTypes.map(documentLabel).join(' · ')}을(를) 다시 내 주십시오` : '서류를 다시 내 주십시오'}</h2>
        {view.reason && <p className="verify-reason">{view.reason}</p>}
        {due && <p className="verify-meta">{due} 제출</p>}
        <CompactProofForm flagged={view.requiredDocumentTypes.map(documentSlot)} submitLabel="다시 내기" busy={busy} onSubmit={submit} />
      </>}

      {aff === 'OPERATOR_REVIEW_PENDING' && <>
        <h2 className="verify-title">운영자가 서류를 보고 있습니다</h2>
        {view.submittedAt && <p className="verify-meta">{dayKo(view.submittedAt)} 제출</p>}
        <Link to="/home" className={buttonClass('line', 'md', 'mt-6')}>그동안 맞춤 공고 보기 <ArrowRight className="size-4" /></Link>
      </>}

      {aff === 'APPROVED' && <h2 className="verify-title">확인되었습니다. 화면을 새로 불러오고 있습니다</h2>}

      {needsNewRequest(aff) && <>
        <h2 className="verify-title">{aff === 'REJECTED' ? '확인이 반려되었습니다' : aff === 'WITHDRAWN' ? (view.closeReason === 'USER_WITHDRAWN' ? '회원 탈퇴로 확인 신청이 끝났습니다' : '확인 신청을 철회했습니다') : '제출 기한이 지났습니다'}</h2>
        {aff === 'REJECTED' && view.reason && <p className="verify-reason">{view.reason}</p>}
        <p className="verify-meta">새 요청을 만들면 서류를 다시 낼 수 있습니다</p>
        <Button type="button" disabled={busy || !companyId} onClick={() => companyId && void run(() => gateway.reapply(companyId), '새 확인 요청을 만들지 못했습니다.')} variant="fill" size="md" className="mt-6">새 확인 요청 만들기</Button>
      </>}

      {failed && <p role="alert" className="mt-4 text-[14px] text-hot">{failed}</p>}

      {canWithdraw(aff) && (
        <div className="verify-foot">
          <Confirm label="확인 신청 철회" question="철회하면 낸 서류는 바로 파기합니다. 나중에 다시 신청할 수 있습니다." confirmLabel="철회하기" onConfirm={() => void run(() => gateway.withdraw(view.verificationId), '철회하지 못했습니다.')} />
        </div>
      )}
    </section>
  )
}

/**
 * 서버 서류 칸(11-08): 두 줄(사업자등록증 · 재직 증빙). 왼쪽은 이름과 짧은 설명, 오른쪽은 파일 고르기. 다시 낼 칸은 '다시 냄'으로 표시.
 * 아래 한 줄에 받는 형식과 파기 안내, 오른쪽 끝에 보내기 단추. children: 서류 위에 넣을 칸(이의제기 사유)
 */
function CompactProofForm({ flagged = [], submitLabel, ready = true, busy = false, onSubmit, children }: { flagged?: ('registration' | 'proof')[]; submitLabel: string; ready?: boolean; busy?: boolean; onSubmit: (files?: ProofFiles) => void; children?: ReactNode }) {
  const [files, setFiles] = useState<Partial<ProofFiles>>({})
  const complete = !!files.registration && !!files.proof && ready && !busy
  const rows = [['registration', '사업자등록증', '사업자등록번호와 상호가 보이게'], ['proof', '재직 증빙', '재직증명서 · 4대보험 가입확인서 등, 3개월 안에 발급']] as const
  return (
    <div className="mt-6">
      {children}
      <ul className="verify-files">
        {rows.map(([k, label, hint]) => (
          <li key={k}>
            <div className="min-w-0">
              <p className="verify-file-name">{label}{flagged.includes(k) && <span>다시 냄</span>}</p>
              <p className="verify-file-hint">{hint}</p>
            </div>
            <label className={buttonClass('line', 'md', 'max-w-[220px] cursor-pointer')}>
              <span className="truncate">{files[k]?.name ?? '파일 고르기'}</span>
              <input type="file" hidden accept=".pdf,.jpg,.jpeg,.png" onChange={(e) => { const file = e.target.files?.[0]; e.target.value = ''; if (file) setFiles({ ...files, [k]: file }) }} />
            </label>
          </li>
        ))}
      </ul>
      <div className="verify-submit">
        <p>PDF · JPG · PNG, 파일당 10MB까지. 확인이 끝나면 바로 파기합니다.</p>
        <Button type="button" disabled={!complete} onClick={() => { if (!complete) return; onSubmit(files.registration && files.proof ? { registration: files.registration, proof: files.proof } : undefined); setFiles({}) }} variant="fill" size="md">{busy ? '보내는 중' : submitLabel}</Button>
      </div>
    </div>
  )
}

/**
 * 관리자 이의제기 — 서버(API 6.18, 11-08). 사유를 내면 요청이 생기고(서류 제출 대기), 이어서 같은 서류 제출 경로로 서류를 낸다.
 * 사유는 냈는데 서류를 못 냈으면 서류만 다시 낸다. 운영자가 인정하면 관리자 권한이 넘어오므로 내 정보를 다시 받는다
 */
function ServerAdminClaim({ companyId, storedId, remember, gateway }: { companyId: string | null; storedId?: string; remember: (id: string) => void; gateway: ClaimGateway }) {
  const reload = gateway.reload ?? (() => Promise.resolve())
  const [view, setView] = useState<VerificationView | null>(null)
  const [open, setOpen] = useState(false)
  const [statement, setStatement] = useState('')
  const [busy, setBusy] = useState(false)
  const [failed, setFailed] = useState<string | null>(null)
  const show = (next: VerificationView) => {
    setView(next)
    if (next.verificationId !== storedId) remember(next.verificationId)
    if (next.status === 'APPROVED') void reload().catch(() => undefined)
  }
  useEffect(() => {
    // 11-10: 진행 중 이의제기는 내 정보에서 찾는다(다른 PC에서도). 없으면 이 브라우저가 기억한 이의제기(끝난 결과)
    void gateway.open(companyId ?? '').then((openId) => {
      const id = openId ?? storedId
      if (id) void gateway.get(id).then(show).catch(() => undefined)
    })
  }, [storedId, companyId]) // eslint-disable-line react-hooks/exhaustive-deps
  const apply = async (files?: ProofFiles) => {
    if (!companyId) return setFailed('회사를 찾지 못했습니다. 화면을 새로 고친 뒤 다시 시도해 주십시오.')
    if (!files) return setFailed('서류 파일을 다시 골라 주십시오.')
    setBusy(true); setFailed(null)
    try {
      // 사유만 내고 서류를 못 낸 요청이 남아 있으면 그 요청에 서류만 낸다
      const claim = view && view.status === 'DOCUMENTS_REQUIRED' ? view : await gateway.apply(companyId, statement.trim())
      show(claim)
      show(await gateway.submit(claim.verificationId, files.registration, files.proof))
      setOpen(false); setStatement('')
    } catch (error) { setFailed(failMessage(error, '이의제기를 보내지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')) }
    finally { setBusy(false) }
  }
  const resubmit = async (files?: ProofFiles) => {
    if (!view || !files) return setFailed('서류 파일을 다시 골라 주십시오.')
    setBusy(true); setFailed(null)
    try { show(await gateway.submit(view.verificationId, files.registration, files.proof)) }
    catch (error) { setFailed(failMessage(error, '서류를 내지 못했습니다.')) }
    finally { setBusy(false) }
  }
  const withdraw = async () => {
    if (!view) return
    setBusy(true); setFailed(null)
    try { show(await gateway.withdraw(view.verificationId)) } catch (error) { setFailed(failMessage(error, '철회하지 못했습니다.')) } finally { setBusy(false) }
  }
  const status = view?.status
  const ongoing = !!status && isOpenVerification(status)
  return (
    <section className="workspace-panel mt-6 p-5 sm:p-7">
      <h2 className="section-title">관리자 이의제기</h2>
      {view && status !== 'WITHDRAWN' && status !== 'EXPIRED' && !(status === 'DOCUMENTS_REQUIRED' && open) && (
        <>
          <p className="mt-2 text-[15px] leading-relaxed text-muted">
            {status === 'OPERATOR_REVIEW_PENDING' && `${dayKo(view.submittedAt ?? view.createdAt)}에 이의제기를 접수했습니다. 운영자가 서류와 사유를 확인하고 있습니다.`}
            {status === 'DOCUMENTS_REQUIRED' && '이의제기 사유는 받았지만 서류가 아직 없습니다. 서류를 내야 운영자가 확인합니다.'}
            {status === 'RESUBMISSION_REQUIRED' && `운영자가 서류 보완을 요청했습니다${view.reason ? ` · ${view.reason}` : ''}`}
            {status === 'APPROVED' && '운영자가 이의제기를 인정했습니다. 관리자 권한을 넘겨받았습니다.'}
            {status === 'REJECTED' && `운영자가 이의제기를 기각했습니다${view.reason ? ` · ${view.reason}` : ''}`}
            {/* 11-10: 대상 관리자가 바뀌면 서버가 이의제기를 닫는다(ADMIN_CHANGED). 다른 이의제기가 인정돼도 닫힌다 */}
            {status === 'SUPERSEDED' && (view.closeReason === 'ADMIN_CLAIM_ACCEPTED' ? '같은 회사의 다른 이의제기가 인정되어 이 이의제기는 끝났습니다.' : '관리자가 바뀌어 신청이 종료되었습니다. 새 관리자를 상대로 다시 신청할 수 있습니다.')}
          </p>
          {view.claimReason && <p className="mt-2 text-[14px] text-faint">신청 사유 · {view.claimReason}</p>}
          <SubmittedDocuments view={view} />
          {status === 'DOCUMENTS_REQUIRED' && <Button type="button" onClick={() => setOpen(true)} variant="line" size="md" className="mt-5">서류 내기</Button>}
          {status === 'RESUBMISSION_REQUIRED' && <CompactProofForm flagged={view.requiredDocumentTypes.map(documentSlot)} submitLabel="다시 내기" busy={busy} onSubmit={(files) => void resubmit(files)} />}
        </>
      )}
      {(!view || !ongoing || (status === 'DOCUMENTS_REQUIRED' && open)) && status !== 'APPROVED' && (
        <>
          {(!view || !ongoing) && <p className="mt-2 text-[15px] leading-relaxed text-muted">기존 관리자가 퇴사했거나 관리자가 잘못 지정되었다면 운영자에게 확인을 요청할 수 있습니다. 인정되면 관리자 권한이 신청자에게 넘어오고, 가입 요청은 자동으로 끝납니다.</p>}
          {!open ? (
            <Button type="button" onClick={() => setOpen(true)} variant="line" size="md" className="mt-5">{view && !ongoing ? '이의제기 다시 신청' : '이의제기 신청'}</Button>
          ) : (
            <CompactProofForm submitLabel="이의제기 신청하기" busy={busy} ready={status === 'DOCUMENTS_REQUIRED' || statement.trim().length > 0} onSubmit={(files) => void apply(files)}>
              {status !== 'DOCUMENTS_REQUIRED' && (
                <label className="block">
                  <span className="text-[14px] font-semibold">신청 사유</span>
                  <textarea rows={3} maxLength={500} value={statement} onChange={(e) => setStatement(e.target.value)} className="form-textarea mt-2" placeholder="예: 기존 관리자가 퇴사해 연락이 닿지 않습니다. 현재 사업 담당자입니다." />
                </label>
              )}
            </CompactProofForm>
          )}
        </>
      )}
      {failed && <p role="alert" className="mt-4 text-[14px] leading-relaxed text-hot">{failed}</p>}
      {ongoing && (
        <div className="mt-8 border-t border-line pt-5">
          <Confirm label="이의제기 철회" question="철회하면 이번 이의제기가 끝나고 낸 서류는 바로 파기합니다. 나중에 다시 신청할 수 있습니다." confirmLabel="철회하기" onConfirm={() => void withdraw()} />
        </div>
      )}
    </section>
  )
}
