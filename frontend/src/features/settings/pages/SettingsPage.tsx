import { useEffect, useMemo, useRef, useState } from 'react'
import MyAccount from '../components/MyAccount'
import { AnimatePresence } from 'motion/react'
import type { NotificationPreferences, PreferenceChange } from '../api/notificationApi'
import { notificationGateway, type NotificationGateway } from '../lib/notificationGateway'
import PolicyModal from '../../auth/components/PolicyModal'
import AdminChangeReviews from '../components/AdminChangeReviews'
import { useSearchParams } from 'react-router'
import { Link, useNavigate } from '../../../shared/motion/NavigationMotion'
import { Button } from '../../../shared/ui/Button'
import { Tabs } from '../../../shared/ui/Tabs'
import { isCompanyAdmin, JOIN_REJECT_REASONS, JOIN_SOURCE_LABEL, type JoinRequest } from '../lib/team'
import { showToast } from '../../../shared/ui/Toast'
import { ApiError } from '../../../shared/api/httpClient'
import type { MemberView, RemovedMemberView } from '../../auth/api/memberApi'
import { teamGatewayFor } from '../lib/teamGateway'
import { announceJoinRequests, usePendingJoinCount } from '../lib/usePendingJoinCount'
import { useReloadServerUser } from '../../../app/layout/AppLayout'
import type { TeamMember } from '../lib/team'
import { useAssistantPage } from '../../chat/components/Assistant'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { affKey } from '../../auth/lib/verification'
import { VerificationSteps } from '../../auth/pages/VerificationPage'
import { dateKo, dayIso } from '../../notices/lib/noticeFormat'
import PageHeader from '../../../shared/ui/PageHeader'
import { SwitchContent } from '../../../shared/motion/NavigationMotion'

type Tab = 'alert' | 'team' | 'account'

export default function Settings() {
  const [params, setParams] = useSearchParams()
  const tab = (params.get('tab') ?? 'alert') as Tab
  const { logout } = useStore()
  useAssistantPage({ key: 'settings', label: '설정', suggestions: ['아침 요약 메일은 언제 와?', '마감 알림은 며칠 전에 와?'] })
  const navigate = useNavigate()
  // 관리자에게 온 합류 요청이 있으면 '팀원' 탭에 빨간 점(11-13)
  const joinRequests = usePendingJoinCount()
  return (
    <div className="workspace-page mx-auto max-w-6xl px-5 pb-32 pt-10 sm:px-8">
      <div className="flex flex-wrap items-start justify-between gap-4">
        <PageHeader name="설정" />
        {/* 휴대폰에는 왼쪽 막대가 없어서 사용 안내 · 로그아웃을 여기 둔다 */}
        <div className="flex shrink-0 items-center gap-1 sm:hidden">
          <Link to="/guide" className="inline-flex min-h-10 items-center rounded-xl px-3 text-[14px] font-medium text-muted hover:bg-white hover:text-ink">
            사용 안내
          </Link>
          <button
            type="button"
            onClick={() => {
              logout()
              navigate('/login', { replace: true, viewTransition: false })
            }}
            className="min-h-10 rounded-xl px-3 text-[14px] font-medium text-muted hover:bg-white hover:text-ink"
          >
            로그아웃
          </button>
        </div>
      </div>
      <div className="mt-8">
        <Tabs<Tab>
          value={tab}
          onChange={(v) => setParams(v === 'alert' ? {} : { tab: v }, { replace: true, preventScrollReset: true })}
          items={[
            { value: 'alert', label: '이메일 알림' },
            { value: 'team', label: '팀원', dot: joinRequests ? `합류 요청 ${joinRequests}건` : undefined },
            { value: 'account', label: '내 계정' },
          ]}
        />
      </div>
      <SwitchContent value={tab}>{tab === 'alert' ? <Alerts /> : tab === 'account' ? <MyAccount /> : <Team />}</SwitchContent>
      {/* 11-16: 모든 화면 아래에 있던 처리방침 줄을 빼고 설정 맨 아래 구석에 둔다 */}
      <p className="mt-16 text-right text-[13px]"><Link to="/privacy" state={{ returnToService: true }} className="privacy-link">개인정보처리방침</Link></p>
    </div>
  )
}

function Toggle({ on, onChange, label, desc }: { on: boolean; onChange: (v: boolean) => void; label: string; desc: string }) {
  return (
    <button type="button" role="switch" onClick={() => onChange(!on)} className="flex w-full items-start gap-4 py-5 text-left" aria-checked={on} aria-label={label}>
      <span className="flex-1">
        <span className="block text-body font-semibold">{label}</span>
        <span className="mt-1 block text-label leading-relaxed text-muted">{desc}</span>
      </span>
      {/* 켜짐/꺼짐은 손잡이 위치와 색으로 보인다(글자는 같은 뜻이라 뺐다, 11-12). 읽기 프로그램은 aria-checked로 읽는다 */}
      <span className={`motion-switch relative mt-0.5 h-6 w-11 shrink-0 rounded-full border ${on ? 'border-indigo bg-indigo' : 'border-line-strong bg-mist'}`}>
        <span className={`absolute left-[3px] top-[3px] size-4 rounded-full bg-white shadow-sm ${on ? 'translate-x-[19px]' : 'translate-x-0 border border-line-strong'}`} />
      </span>
    </button>
  )
}

type MailKind = 'morning' | 'deadline' | 'correction'
// 보내는 시각 · 며칠 전은 API 6.22의 morningSendTime('09:00') · deadlineDaysBefore(3)와 같은 값으로 둔다
type Prefs = Record<MailKind, boolean> & { morningSendTime: string; deadlineDaysBefore: number }
const SEND_TIMES = ['07:00', '08:00', '09:00']
const DAYS_BEFORE = [1, 3, 5, 7]
const hourOf = (time: string) => `${Number(time.slice(0, 2))}시`
// 설명은 BE1 메일(207)에 실제로 들어가는 것만 쓴다: 아침 요약 = 맞춤 공고 3건 · 전체 건수, 마감 = 준비 진행, 정정 = 근무 시간에만 보냄
const mailsOf = (p: Prefs): { kind: MailKind; label: string; desc: string }[] => [
  { kind: 'morning', label: `매일 아침 ${hourOf(p.morningSendTime)} 공고 요약`, desc: '맞춤 공고 중 먼저 볼 3건과 전체 건수를 보냅니다.' },
  { kind: 'deadline', label: `마감 ${p.deadlineDaysBefore}일 전 알림`, desc: `저장하거나 참여 준비 중인 공고의 마감 ${p.deadlineDaysBefore}일 전에, 준비 진행 상황과 함께 보냅니다.` },
  { kind: 'correction', label: '정정 공고 알림', desc: '저장하거나 준비 중인 공고가 정정되면 근무 시간에 보냅니다.' },
]

/*
 * 이메일 알림(API 6.22: 아침 요약 · 마감 알림 · 정정 알림, 처음에는 모두 꺼짐).
 * 수신 동의를 따로 늘어놓지 않는다. 알림을 켜려는데 동의가 없으면 그 자리에서 동의를 받고 켠다.
 * 동의 상태는 받는 주소 줄에 함께 쓴다
 */
/** 알림 설정(11-11): 화면은 ServerAlerts 하나. 데이터 통로는 notificationGateway가 정한다 */
function Alerts() {
  const { user } = useStore()
  return <ServerAlerts email={user?.email} gateway={notificationGateway} />
}

const PREF_KEY: Record<MailKind, 'morningDigestEnabled' | 'deadlineAlertEnabled' | 'noticeCorrectionEnabled'> = { morning: 'morningDigestEnabled', deadline: 'deadlineAlertEnabled', correction: 'noticeCorrectionEnabled' }
function ServerAlerts({ email, gateway }: { email?: string; gateway: NotificationGateway }) {
  const [p, setP] = useState<NotificationPreferences | null>(null)
  const [failed, setFailed] = useState<string | null>(null)
  const [asking, setAsking] = useState<MailKind | null>(null)
  const [policyOpen, setPolicyOpen] = useState(false)
  const version = useRef(0)
  const queue = useRef<Promise<unknown>>(Promise.resolve())
  const load = () => gateway.get().then((next) => { version.current = next.version; setP(next); setFailed(null) })
    .catch((error) => setFailed(error instanceof ApiError ? error.message : '알림 설정을 불러오지 못했습니다.'))
  useEffect(() => { void load() }, [])
  if (failed) return <div className="workspace-panel mt-7 p-5 sm:p-7"><p role="alert" className="text-[15px] text-hot">{failed}</p></div>
  if (!p) return <div className="workspace-panel mt-7 p-5 sm:p-7"><p className="text-[15px] text-muted">불러오는 중입니다.</p></div>

  const consent = p.emailConsent.agreed
  const policyId = p.emailConsent.currentPolicyDocumentVersionId
  const prefs: Prefs = { morning: p.morningDigestEnabled, deadline: p.deadlineAlertEnabled, correction: p.noticeCorrectionEnabled, morningSendTime: p.morningSendTime, deadlineDaysBefore: p.deadlineDaysBefore }
  const save = (change: PreferenceChange) => {
    // 실패하면 바꾼 칸만 되돌린다. 화면 전체(p)를 되돌리면 그 사이 서버에 저장된 수신 동의까지 '동의 전'으로 돌아간다
    const before = Object.fromEntries(Object.keys(change).map((k) => [k, p[k as keyof PreferenceChange]])) as PreferenceChange
    setP((x) => (x ? { ...x, ...change } : x))
    queue.current = queue.current.then(() => gateway.update(change, version.current)
      .then((next) => { version.current = next.version })
      .catch((error) => {
        setP((x) => (x ? { ...x, ...before } : x))
        if (error instanceof ApiError && error.code === 'VERSION_CONFLICT') { showToast('다른 곳에서 설정이 바뀌어 새로 불러왔습니다. 다시 골라 주십시오.'); void load(); return }
        showToast(error instanceof ApiError ? error.message : '알림 설정을 저장하지 못했습니다.')
      }))
  }
  const turn = (kind: MailKind, on: boolean) => {
    if (on && !consent) { setAsking(kind); return }
    setAsking(null)
    save({ [PREF_KEY[kind]]: on })
  }
  const agree = async () => {
    if (!asking) return
    if (!policyId) { showToast('알림 메일 약관이 아직 준비되지 않아 수신 동의를 받을 수 없습니다.'); return }
    try {
      const emailConsent = await gateway.consent(true, policyId)
      setP((x) => (x ? { ...x, emailConsent } : x))
      save({ [PREF_KEY[asking]]: true })
      setAsking(null)
    } catch (error) {
      if (error instanceof ApiError && error.code === 'POLICY_VERSION_OUTDATED') void load()
      showToast(error instanceof ApiError ? error.message : '수신 동의를 저장하지 못했습니다.')
    }
  }
  // 철회하면 켜 둔 알림도 끈다(동의 없이 켜져 있으면 메일이 오는 줄 알게 된다)
  const withdraw = async () => {
    try {
      const emailConsent = await gateway.consent(false)
      setP((x) => (x ? { ...x, emailConsent } : x))
      const on = (Object.keys(PREF_KEY) as MailKind[]).filter((k) => prefs[k])
      if (on.length) save(Object.fromEntries(on.map((k) => [PREF_KEY[k], false])))
    } catch (error) { showToast(error instanceof ApiError ? error.message : '동의를 철회하지 못했습니다.') }
  }
  // 서버는 06:00~22:00 30분 단위를 받는다. 다른 곳에서 고른 값이면 선택지에 더해 보여 준다
  const times = SEND_TIMES.includes(prefs.morningSendTime) ? SEND_TIMES : [...SEND_TIMES, prefs.morningSendTime].sort()
  const days = DAYS_BEFORE.includes(prefs.deadlineDaysBefore) ? DAYS_BEFORE : [...DAYS_BEFORE, prefs.deadlineDaysBefore].sort((a, b) => a - b)
  const timeLabel = (t: string) => (t.endsWith(':30') ? `${hourOf(t)} 반` : hourOf(t))

  return (
    <div className="workspace-panel mt-7 p-5 sm:p-7">
      <p className="text-[13px] text-faint">
        받는 주소 <span className="ml-1 font-semibold text-ink">{email}</span>
        {' · '}
        {consent ? <>수신 동의함{p.emailConsent.decidedAt && ` · ${dateKo(new Date(Date.parse(p.emailConsent.decidedAt) + 9 * 3600e3).toISOString().slice(0, 10))}`}<button type="button" onClick={() => void withdraw()} className="ml-2 underline underline-offset-2 hover:text-ink">동의 철회</button></> : '수신 동의 전'}
      </p>
      <ul className="mt-3 divide-y divide-line border-y border-line">
        {mailsOf(prefs).map(({ kind, label, desc }) => (
          <li key={kind}>
            <Toggle on={prefs[kind]} onChange={(on) => turn(kind, on)} label={kind === 'morning' ? label.replace(hourOf(prefs.morningSendTime), timeLabel(prefs.morningSendTime)) : label} desc={desc} />
            {asking === kind && <ConsentAsk onAgree={() => void agree()} onCancel={() => setAsking(null)} onPolicy={policyId ? () => setPolicyOpen(true) : undefined} />}
            {kind === 'morning' && prefs.morning && (
              <Choice label="보내는 시각" value={prefs.morningSendTime} items={times.map((t) => [t, timeLabel(t)])} onChange={(t) => save({ morningSendTime: t })} />
            )}
            {kind === 'deadline' && prefs.deadline && (
              <Choice label="보내는 날" value={String(prefs.deadlineDaysBefore)} items={days.map((d) => [String(d), d === 0 ? '당일' : `${d}일 전`])} onChange={(d) => save({ deadlineDaysBefore: Number(d) })} />
            )}
          </li>
        ))}
      </ul>
      <AnimatePresence>{policyOpen && policyId && <PolicyModal policyDocumentVersionId={policyId} title="알림 메일 수신 약관" onClose={() => setPolicyOpen(false)} />}</AnimatePresence>
    </div>
  )
}

/** 켠 알림의 보내는 시각 · 날 고르기: 짧은 선택지 한 줄. 고른 것은 배경으로만 구분한다 */
function Choice({ label, value, items, onChange }: { label: string; value: string; items: [string, string][]; onChange: (v: string) => void }) {
  return (
    <div className="-mt-2 mb-5 flex flex-wrap items-center gap-3">
      <span className="text-[13px] font-semibold text-muted">{label}</span>
      <div role="radiogroup" aria-label={label} className="inline-flex rounded-lg border border-line bg-white p-1">
        {items.map(([v, text]) => (
          <button key={v} type="button" role="radio" aria-checked={value === v} onClick={() => onChange(v)} className={`inline-flex h-8 items-center rounded-md px-3 text-[13px] font-semibold tabular-nums transition-colors ${value === v ? 'bg-ink text-white' : 'text-muted hover:text-ink'}`}>
            {text}
          </button>
        ))}
      </div>
    </div>
  )
}

/** 알림을 켜려는 그 자리에서 받는 수신 동의. 무엇을 · 어디로 · 어떻게 끄는지만 짧게 */
function ConsentAsk({ onAgree, onCancel, onPolicy }: { onAgree: () => void; onCancel: () => void; onPolicy?: () => void }) {
  return (
    <div role="group" aria-label="수신 동의" className="mb-5 rounded-lg border border-line bg-white p-4">
      <p className="text-[14px] font-semibold">이메일 알림을 받으려면 수신 동의가 필요합니다</p>
      <p className="mt-1.5 text-[13px] leading-relaxed text-muted">
        공고 요약 · 마감 · 정정 메일만 보냅니다. 이 화면에서 언제든 끄거나 동의를 철회할 수 있습니다.
        {onPolicy && <button type="button" onClick={onPolicy} className="ml-1.5 font-semibold text-ink underline underline-offset-2">약관 전문</button>}
      </p>
      <div className="mt-3 flex gap-2">
        <Button type="button" onClick={onAgree} variant="fill" size="md">동의하고 켜기</Button>
        <button type="button" onClick={onCancel} className="h-9 px-3 text-[14px] font-semibold text-faint hover:text-ink">취소</button>
      </div>
    </div>
  )
}

function Team() {
  const { user, reviews } = useStore()
  const { status } = useAccess()
  // 확인 상태 안내(BE1 2026-10-26): 관리자 후보는 서류 제출 → 운영자 검토, 승인 대기는 관리자 승인을 기다린다. 둘 다 조회 전용
  const result = user ? reviews[affKey(user)] : undefined
  const at = status === 'verified' ? 3 : !user?.proof || result?.result === 'rejected' || result?.result === 'resubmit' ? 1 : 2
  const [title, body, link]: [string, string, string] =
    status === 'joining' ? ['승인 대기 · 관리자 합류 승인 전', `${user?.company} 관리자가 승인하면 회사 정보와 저장한 공고를 함께 봅니다. 그동안은 공고 조회만 할 수 있습니다.`, '자세히 보기']
    : status === 'detached' ? ['연결 없음 · 회사와 연결되어 있지 않음', `${user?.company}에 다시 가입을 요청해 관리자가 승인하면 회사 정보 · 맞춤 공고를 함께 씁니다. 그동안은 전체 공고와 예전에 저장한 공고만 볼 수 있습니다.`, '가입 다시 요청하기']
    : status === 'verified' ? ['소속 확인 완료 · 기업 관리자', result ? `${dateKo(result.at)} 확인 · 낸 서류 원본은 파기했습니다` : '', '']
    : result?.result === 'rejected' ? ['소속 확인이 반려되었습니다', result.reason ?? '', '다시 신청']
    // 운영자 재제출 요청(API 6.17 REQUEST_RESUBMISSION): 사유와 다시 낼 서류를 그대로 보여 준다
    : result?.result === 'resubmit' ? ['서류를 다시 내 주십시오', [result.reason, result.documents?.length ? `다시 낼 서류 · ${result.documents.join(', ')}` : ''].filter(Boolean).join(' · '), '서류 다시 내기']
    : user?.proof ? ['관리자 후보 · 운영자 검토 중', '낸 서류를 운영자가 확인하고 있습니다. 확인되면 기업 관리자가 됩니다.', '확인 요청 보기']
    : ['관리자 후보 · 서류 제출 필요', user?.autoCheck ?? '가입 중 자동 확인이 되지 않았습니다.', '서류 내기']
  const showStatus = status !== 'verified' || !!result
  // 서버 계정(11-06): 팀원 목록은 관리자만 서버에서 받는다(일반 회원은 나만). memberId · version은 내보내기 · 관리자 넘기기에 쓴다
  // 11-11: 화면은 하나, 데이터 통로만 둘(서버 회원 = API, 시연 = 같은 응답 모양의 메모리)
  const gateway = useMemo(() => teamGatewayFor(user, user?.companyId), [user])
  const serverUser = gateway.server
  const [members, setMembers] = useState<Member[]>(() => (user ? [{ name: user.name, email: user.email, role: isCompanyAdmin(user) ? '관리자' : '멤버', joined: '' }] : []))
  const [removed, setRemoved] = useState<RemovedMemberView[]>([])
  // 내보내기 확인 중인 팀원(memberId), 탈퇴 비밀번호 · 비밀번호 오류, 서버에 보내는 중
  const [removing, setRemoving] = useState<string | null>(null)
  const [sending, setSending] = useState(false)
  const reloadUser = useReloadServerUser()
  const [requests, setRequests] = useState<JoinRequest[]>([])
  // 반려 사유를 쓰는 중인 요청(이메일)과 사유. 반려는 사유가 있어야 보낼 수 있다(API 6.5)
  const [rejecting, setRejecting] = useState<string | null>(null)
  const [reason, setReason] = useState('')
  // 열어 둔 계정 일(관리자 넘기기 · 회원 탈퇴), 넘길 사람 · 이유, 넘긴 결과
  const [opened, setOpened] = useState<'transfer' | null>(null)
  const [target, setTarget] = useState<string | null>(null)
  const [transferReason, setTransferReason] = useState('')
  const [transferred, setTransferred] = useState<{ name: string; at: string } | null>(null)
  // 합류 요청 승인 · 반려와 관리자 넘기기는 확인을 마친 관리자만(11장). 관리자를 넘기면 그때부터 멤버다
  const admin = isCompanyAdmin(user) && status === 'verified' && !transferred
  const others = members.filter((m) => m.email !== user?.email)

  const loadMembers = () => {
    if (!admin) return
    gateway.members().then((list) => setMembers(list.map(toMember))).catch((error) => showToast(error instanceof ApiError ? error.message : '팀원 목록을 불러오지 못했습니다.'))
    gateway.removed().then(setRemoved).catch(() => undefined)
  }
  useEffect(loadMembers, []) // eslint-disable-line react-hooks/exhaustive-deps
  // 서버 계정(API 6.5): 대기 중인 요청을 서버에서 받는다. 처리하는 동안 같은 요청 단추는 막는다
  const [deciding, setDeciding] = useState<string | null>(null)
  const loadRequests = () => {
    if (!admin) return
    gateway.requests()
      .then((list) => { requestsLoaded.current = true; setRequests(list) })
      .catch((error) => showToast(error instanceof ApiError ? error.message : '합류 요청을 불러오지 못했습니다.'))
  }
  useEffect(loadRequests, []) // eslint-disable-line react-hooks/exhaustive-deps
  // 왼쪽 메뉴 내 이름 칸의 빨간 점을 남은 요청 수에 맞춘다
  const requestsLoaded = useRef(false)
  useEffect(() => { if (admin && requestsLoaded.current) announceJoinRequests(requests.length) }, [admin, requests.length])
  /** 승인 · 반려를 서버에 보낸다. 다른 관리자가 먼저 처리했으면(412) 목록을 새로 받는다. 성공하면 true */
  const decide = async (r: JoinRequest, decision: 'APPROVE' | 'REJECT', why?: string) => {
    if (!r.requestId || r.version === undefined) return false
    setDeciding(r.requestId)
    try {
      await gateway.decide(r.requestId, { decision, version: r.version, ...(why ? { reason: why } : {}) })
      return true
    } catch (error) {
      if (error instanceof ApiError && error.code === 'VERSION_CONFLICT') { showToast('이미 처리된 요청입니다. 목록을 새로 불러왔습니다.'); loadRequests() }
      else showToast(error instanceof ApiError ? error.message : '처리하지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')
      return false
    } finally { setDeciding(null) }
  }

  const reject = async (r: JoinRequest) => {
    if (!reason.trim() || deciding) return
    if (!(await decide(r, 'REJECT', reason.trim()))) return
    setRequests((current) => current.filter((x) => x !== r))
    setRejecting(null)
    setReason('')
    showToast(`${r.name}님의 합류 요청을 반려했습니다`)
  }
  const transfer = async () => {
    const to = others.find((m) => m.email === target)
    if (!to) return
    let at = dayIso(0)
    {
      if (!to.memberId || to.version === undefined || sending) return
      setSending(true)
      try {
        const data = await gateway.transfer({ targetMemberId: to.memberId, version: to.version, ...(transferReason.trim() ? { reason: transferReason.trim() } : {}) })
        at = kstDay(data.transferredAt)
      } catch (error) {
        if (error instanceof ApiError && (error.code === 'VERSION_CONFLICT' || error.code === 'STATE_CONFLICT')) { showToast('팀원 정보가 바뀌었습니다. 목록을 새로 불러왔습니다.'); loadMembers() }
        else showToast(error instanceof ApiError ? error.message : '관리자를 넘기지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')
        return
      } finally { setSending(false) }
      // 넘기면 나는 일반 회원이 된다: 내 정보를 서버에서 다시 받는다
      if (serverUser) void reloadUser().catch(() => undefined)
    }
    setMembers(members.map((m) => (m.email === to.email ? { ...m, role: '관리자' } : m.email === user?.email ? { ...m, role: '멤버' } : m)))
    setTransferred({ name: to.name, at })
    setOpened(null)
    setTransferReason('')
  }
  const restore = async (memberId: string, name: string) => {
    setSending(true)
    try {
      await gateway.restore(memberId)
      showToast(`${name}님을 다시 팀원으로 되돌렸습니다`)
    } catch (error) {
      showToast(error instanceof ApiError ? error.message : '되돌리지 못했습니다.')
    } finally { setSending(false); loadMembers() }
  }
  const remove = async (m: Member) => {
    if (!m.memberId || m.version === undefined || sending) return
    setSending(true)
    try {
      await gateway.remove(m.memberId, m.version)
      setRemoving(null)
      // 되돌리기는 알림에서 바로(3초) 또는 아래 '최근 내보낸 팀원'에서 7일 안에
      showToast(`${m.name}님을 내보냈습니다`, () => void restore(m.memberId!, m.name), 3000)
    } catch (error) {
      if (error instanceof ApiError && error.code === 'VERSION_CONFLICT') showToast('팀원 정보가 바뀌었습니다. 목록을 새로 불러왔습니다.')
      else showToast(error instanceof ApiError ? error.message : '내보내지 못했습니다.')
    } finally { setSending(false); loadMembers() }
  }

  return (
    <div className="workspace-panel mt-7 p-5 sm:p-7">
      {showStatus && (
        <div role="status" className={`mb-8 rounded-lg px-4 py-3 text-[14px] ${status === 'verified' ? 'bg-mint-soft text-teal' : result?.result === 'rejected' ? 'bg-mist text-hot' : 'bg-amber-soft text-amber'}`}>
          <p className="flex flex-wrap items-center gap-x-3 gap-y-1">
            <span className="font-semibold">{title}</span>
            {body && <span className="text-ink/70">{body}</span>}
            {link && <Link to="/verify" className="ml-auto font-semibold underline underline-offset-2">{link}</Link>}
          </p>
          {status === 'candidate' && <div className="mt-3"><VerificationSteps at={at} /></div>}
        </div>
      )}
      {/* 합류 요청은 관리자만 본다. 멤버 · 조회 전용에게는 이 묶음 자체가 없다 */}
      {admin && requests.length > 0 && (
        <section className="mb-14">
          <h2 className="section-title">합류 요청 {requests.length}건</h2>
          <p className="mt-1 text-[13px] text-faint">승인하면 회사 정보, 저장한 공고, 메모를 함께 봅니다. 회사 도메인이 확인되지 않은 요청은 우리 직원인지 확인한 뒤 승인해 주십시오.</p>
          <ul className="mt-4 border-t border-line">
            {requests.map((r) => (
              <li key={r.email} className="border-b border-line py-4">
                <div className="flex flex-wrap items-center gap-x-4 gap-y-3">
                  <div className="min-w-0 flex-1">
                    <p className="flex flex-wrap items-baseline gap-x-3">
                      <span className="text-[15px] font-semibold">{r.name}</span>
                      <span className="text-[13px] text-faint">{r.email}</span>
                    </p>
                    <p className="mt-1 text-[13px] text-muted">
                      <span className="tabular-nums">{dateKo(r.requested)}{r.requestedAt && ` ${r.requestedAt}`}</span> 요청 · {JOIN_SOURCE_LABEL[r.source]} ·{' '}
                      {/* 확인해야 하는 '확인 안 됨'만 진하게. 색 글자는 쓰지 않는다 */}
                      {r.domainVerified ? '회사 도메인 확인됨' : <span className="font-semibold text-ink">회사 도메인 확인 안 됨</span>}
                    </p>
                  </div>
                  <span className="flex gap-2">
                    <Button
                      type="button"
                      variant="line" size="md"
                      disabled={!!deciding}
                      onClick={async () => {
                        if (!(await decide(r, 'APPROVE'))) return
                        // 서버 계정은 팀원 목록을 새로 받는다(11-06). 시연 계정은 화면 목록에만 더한다
                        loadMembers()
                        setRequests((current) => current.filter((x) => x !== r))
                        showToast(`${r.name}님의 합류 요청을 승인했습니다`)
                      }}
                    >
                      승인
                    </Button>
                    <button type="button" aria-expanded={rejecting === r.email} className="h-10 px-3 text-[14px] font-semibold text-faint hover:text-ink" onClick={() => { setRejecting(rejecting === r.email ? null : r.email); setReason('') }}>
                      반려
                    </button>
                  </span>
                </div>
                {rejecting === r.email && (
                  <div className="mt-3 rounded-lg border border-line bg-white px-3.5 py-3">
                    <p className="text-[13px] font-semibold text-muted">반려 사유 · 요청한 사람에게 그대로 보입니다</p>
                    <div role="radiogroup" aria-label="반려 사유" className="mt-1.5 grid">
                      {JOIN_REJECT_REASONS.map((x) => (
                        <button key={x} type="button" role="radio" aria-checked={reason === x} onClick={() => setReason(x)} className={`flex min-h-9 items-center gap-2.5 text-left text-[14px] transition-colors ${reason === x ? 'font-semibold text-ink' : 'text-muted hover:text-ink'}`}>
                          <span aria-hidden className={`size-4 shrink-0 rounded-full border ${reason === x ? 'border-[5px] border-ink' : 'border-line-strong'}`} />
                          {x}
                        </button>
                      ))}
                    </div>
                    <input value={reason} onChange={(e) => setReason(e.target.value)} onKeyDown={(e) => { if (e.key === 'Enter') void reject(r) }} placeholder="직접 쓰기" aria-label="반려 사유" className="mt-2 h-10 w-full rounded-md border border-line bg-white px-3 text-[14px] outline-none focus:border-ink" />
                    <div className="mt-3 flex gap-2">
                      <button type="button" disabled={!reason.trim() || !!deciding} onClick={() => void reject(r)} className={danger}>반려하기</button>
                      <button type="button" onClick={() => setRejecting(null)} className="h-10 px-3 text-[14px] font-semibold text-faint hover:text-ink">취소</button>
                    </div>
                  </div>
                )}
              </li>
            ))}
          </ul>
        </section>
      )}

      {/* 관리자 이의제기로 관리자가 바뀐 뒤 옛 관리자 자료 정리(11-08). 확인 대기가 있을 때만 보인다 */}
      {admin && user?.companyId && <AdminChangeReviews companyId={user.companyId} />}
      <section>
        {/* 서버 계정 일반 회원은 팀원 목록을 받지 못한다(관리자만, 11-06). 나만 보이므로 수를 쓰지 않는다 */}
        <h2 className="section-title">{!admin ? '팀원' : `팀원 ${members.length}명`}</h2>
        {!admin && <p className="mt-1 text-[13px] text-faint">팀원 목록은 관리자만 볼 수 있습니다.</p>}
        <ul className="mt-4 border-t border-line">
          {members.map((m) => (
            <li key={m.email} className="border-b border-line py-4">
              {/* 역할 · 내보내기는 같은 폭 칸에 둬서 줄마다 오른쪽 끝을 맞춘다 */}
              <div className="flex items-center gap-x-3">
                <p className="flex min-w-0 flex-1 flex-wrap items-baseline gap-x-3">
                  <span className="text-[15px] font-semibold">{m.name}{m.email === user?.email && <span className="ml-1.5 text-[13px] font-normal text-faint">나</span>}</span>
                  <span className="min-w-0 break-all text-[13px] text-faint">{m.email}</span>
                </p>
                <span className="w-12 shrink-0 text-[13px] font-semibold text-muted">{m.role === '멤버' ? '팀원' : m.role}</span>
                {admin && (
                  <span className="flex w-16 shrink-0 justify-end">
                    {/* 내보내기(서버 계정 관리자, 11-06): 사유 없이 그 줄에서 한 번 더 묻는다. 7일 안에 되돌릴 수 있다 */}
                    {m.memberId && m.role === '멤버' && removing !== m.memberId && (
                      <button type="button" onClick={() => setRemoving(m.memberId!)} className="h-8 text-[13px] font-semibold text-faint hover:text-hot">내보내기</button>
                    )}
                  </span>
                )}
              </div>
              {removing !== null && removing === m.memberId && (
                <div role="group" aria-label={`${m.name} 내보내기 확인`} className="mt-3 rounded-lg border border-line bg-white px-3.5 py-3">
                  <p className="text-[14px] font-semibold">{m.name}님을 내보낼까요?</p>
                  <p className="mt-1 text-[13px] text-muted">회사 정보 · 저장한 공고 · 메모를 더 볼 수 없습니다. 7일 안에는 되돌릴 수 있습니다.</p>
                  <div className="mt-3 flex gap-2">
                    <button type="button" disabled={sending} onClick={() => void remove(m)} className={danger}>내보내기</button>
                    <button type="button" onClick={() => setRemoving(null)} className="h-10 px-3 text-[14px] font-semibold text-faint hover:text-ink">취소</button>
                  </div>
                </div>
              )}
            </li>
          ))}
          {/* 관리자 넘기기(API 6.8, 관리자만): 따로 '관리자' 묶음을 두지 않고 팀원 목록 맨 아래 한 줄로(11-12) */}
          {(admin || transferred) && (
            <li className="border-b border-line py-4">
              <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
                <p className="min-w-0 flex-1 text-[13px] text-muted">
                  {transferred ? `${dateKo(transferred.at)} ${transferred.name}님에게 관리자를 넘겼습니다 · 이제 팀원입니다` : others.length ? '다른 팀원을 관리자로 정하면 나는 팀원이 되고, 합류 승인은 새 관리자가 합니다.' : '팀원이 합류하면 관리자를 넘길 수 있습니다.'}
                </p>
                {admin && others.length > 0 && (
                  <Button type="button" aria-expanded={opened === 'transfer'} onClick={() => setOpened(opened === 'transfer' ? null : 'transfer')} variant="line" size="md">
                    관리자 넘기기
                  </Button>
                )}
              </div>
              {admin && opened === 'transfer' && (
                <div className="mt-3 rounded-lg border border-line bg-white px-3.5 py-3">
                  <p className="text-[13px] font-semibold text-muted">새 관리자</p>
                  <div role="radiogroup" aria-label="새 관리자" className="mt-2 grid gap-1.5">
                    {others.map((m) => (
                      <button key={m.email} type="button" role="radio" aria-checked={target === m.email} onClick={() => setTarget(m.email)} className={`flex flex-wrap items-baseline gap-x-3 rounded-md border px-3 py-2.5 text-left transition-colors ${target === m.email ? 'border-ink bg-white' : 'border-line bg-white hover:border-line-strong'}`}>
                        <span className={`text-[14px] ${target === m.email ? 'font-bold' : 'font-semibold'}`}>{m.name}</span>
                        <span className="text-[13px] text-faint">{m.email}</span>
                      </button>
                    ))}
                  </div>
                  <input value={transferReason} onChange={(e) => setTransferReason(e.target.value)} placeholder="넘기는 이유(선택) · 예: 담당자 변경" aria-label="넘기는 이유" className="mt-2 h-10 w-full rounded-md border border-line bg-white px-3 text-[14px] outline-none focus:border-ink" />
                  <div className="mt-3 flex flex-wrap items-center gap-2">
                    <Button type="button" disabled={!target || sending} onClick={() => void transfer()} variant="line" size="md">
                      {target ? `${others.find((m) => m.email === target)?.name}님에게 넘기기` : '넘길 사람을 고르십시오'}
                    </Button>
                    <button type="button" onClick={() => setOpened(null)} className="h-10 px-3 text-[14px] font-semibold text-faint hover:text-ink">취소</button>
                  </div>
                </div>
              )}
            </li>
          )}
        </ul>
      </section>

      {/* 최근 내보낸 팀원(서버 계정 관리자): 7일 안이면 되돌린다 */}
      {admin && removed.length > 0 && (
        <section className="mt-10">
          <h2 className="text-[16px] font-bold tracking-[-0.02em]">최근 내보낸 팀원</h2>
          <ul className="mt-3 border-t border-line">
            {removed.map((m) => (
              <li key={m.memberId} className="flex flex-wrap items-baseline gap-x-4 border-b border-line py-4">
                <span className="text-[15px] font-semibold text-muted">{m.name}</span>
                <span className="text-[13px] text-faint">{m.email}</span>
                <span className="text-[13px] text-faint">{m.restorable ? `${dateKo(kstDay(m.restorableUntil))}까지 되돌릴 수 있음` : '되돌릴 수 있는 기간이 지났습니다'}</span>
                {m.restorable && <button type="button" disabled={sending} onClick={() => void restore(m.memberId, m.name)} className="ml-auto h-8 px-2 text-[13px] font-semibold text-indigo hover:underline">되돌리기</button>}
              </li>
            ))}
          </ul>
        </section>
      )}


    </div>
  )
}

// 되돌리기 어려운 일(반려 · 탈퇴)의 버튼: 빨간 글자와 테두리로만 구분한다
const danger = 'inline-flex min-h-10 shrink-0 items-center justify-center rounded-lg border border-line-strong bg-white px-3.5 text-[14px] font-semibold text-hot transition-colors hover:border-hot disabled:cursor-not-allowed disabled:opacity-40'

// 서버 팀원은 memberId · version을 함께 들고 있다(내보내기 · 관리자 넘기기에 쓴다)
type Member = TeamMember & { memberId?: string; version?: number }
const toMember = (m: MemberView): Member => ({ name: m.name, email: m.email, role: m.companyRole === 'ADMIN' ? '관리자' : '멤버', joined: kstDay(m.joinedAt), memberId: m.memberId, version: m.version })
/** 서버 시각(UTC) → 한국 날짜 'YYYY-MM-DD'(dateKo가 읽는 모양) */
const kstDay = (iso: string) => new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Seoul' }).format(new Date(iso))
