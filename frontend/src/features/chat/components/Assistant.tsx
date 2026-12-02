import ChatInformationRequests from './ChatInformationRequests'
import ServerChatSuggestions from './ServerChatSuggestions'
import { AnimatePresence, useReducedMotion } from 'motion/react'
import * as motion from 'motion/react-m'
import { ArrowLeft, ArrowRight, Check, ChevronDown, FileText, History, Maximize2, MessageSquare, Minimize2, PanelLeftClose, PanelLeftOpen, Plus, Search, X } from 'lucide-react'
import { createContext, useContext, useEffect, useLayoutEffect, useRef, useState, type Context, type MouseEvent, type ReactNode } from 'react'
import { useLocation } from 'react-router'
import { Link, useNavigate } from '../../../shared/motion/NavigationMotion'
import { QUESTIONS, type Notice, type TaskId } from '../../notices/data/notices'
import { dateKo, dayIso, daysLeft, dday } from '../../notices/lib/noticeFormat'
import { answerFor } from '../lib/noticeQuestions'
import { qualificationDocument, qualificationDocumentPath } from '../../notices/lib/qualificationGuide'
import { noticeDetailPath } from '../../notices/lib/noticeDetailPath'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { InfoReplyChoices } from './GuidedReview'
import { AssistantBubble } from './AssistantBubble'
import AssistantComposer from './AssistantComposer'
import AssistantHoverDock from './AssistantHoverDock'
import AssistantResizeHandle from './AssistantResizeHandle'
import { DoorMark } from '../../../shared/brand/Logo'
import { useHomeViewport, WorkspaceContentWidth } from '../../home/lib/homeViewport'
import { conversationTitle, evidenceOf, isGeneralKey, navigationFor, newGeneralKey, nextQuestion, parseDeclaration, replyAck, replyEffect, replyText, type Answers, type Conversation, type Evidence, type InfoReply, type InfoRequest, type Message, type Reference } from '../model/conversation'
import { HIDDEN_EVIDENCE_TEXT } from '../../notices/lib/evidenceAccess'
import { AnswerText } from './AnswerText'
import { hasNoticeSearchIntent, SEARCH_EXAMPLES, searchNoticeReply } from '../lib/assistantSearch'
import type { RemoteChat } from '../hooks/useServerChat'
import { useChatSource } from '../api/chatSource'
import { isConversationId, messageStatusText } from '../lib/chatPresentation'
import ServerChatFeedback, { ServerChatAccess } from './ServerChatFeedback'
import '../styles/assistant-mini.css'
import '../styles/assistant-chat.css'

/*
 * 사이42에게 묻기: 모든 페이지에 같은 하단 입력창을 제공한다.
 * 지금 보는 화면(홈, 공고 목록, 공고 상세, 회사 정보…)을 알고 그 화면에 맞는 질문을 제안하고 답한다.
 * 질문을 보내면 오른쪽 대화 패널이 열리고 본문은 남은 폭에 맞춰 줄어든다.
 *
 * 대화는 두 가지(API 4.11): 공고 상세에서 열면 그 공고의 대화(공고마다 하나, 다시 오면 이어서),
 * 다른 화면에서는 일반 대화(여러 개). '새 대화'는 새 일반 대화를 시작하고 지난 대화는 '대화 기록'에 남는다. 대화는 지우지 않는다(MVP).
 * 대화가 바뀌면 머리가 바뀌고 '○○ 대화로 바뀌었습니다' 띠가 잠깐 뜬다.
 * 답변 하나에 화면 이동 링크 여러 개(references), 근거(문서 · 쪽 · 인용), 추가 정보 요청(info.requested)이 붙는다
 */

// 추천 질문(기능명세 AIC-002, P1): 10-30 BE1 회신으로 뺐다가 11-02 다시 넣었다. 화면마다 질문을 넘기고, 없으면 줄을 띄우지 않는다
/** noticeId: 공고 상세는 ID만 넘긴다. 시연 대화에 쓸 공고는 예시 저장소에서 찾는다(11-11) */
type Page = { key: string; label: string; notice?: Notice; noticeId?: string; noticeTitle?: string; suggestions?: string[]; disabledReason?: string }
type Msg = Message

type AssistantState = {
  remote: RemoteChat | null
  open: boolean
  setOpen: (v: boolean) => void
  fullscreen: boolean
  setFullscreen: (value: boolean) => void
  page: Page
  setPage: (p: Page) => void
  ask: (q: string, intent?: 'search') => void
  draft: string
  setDraft: (text: string) => void
  /** 지금 대화의 키: 공고 대화면 공고 id, 일반 대화면 general… */
  scope: string
  /** 새 일반 대화 시작(지난 대화는 목록에 남는다) */
  newConversation: () => void
  /** 화면을 이동하지 않고 선택한 일반/공고 대화를 이어 연다. */
  openConversation: (key: string) => void
}
const Ctx: Context<AssistantState | null> = import.meta.hot?.data.assistantContext ?? createContext<AssistantState | null>(null)
if (import.meta.hot) import.meta.hot.data.assistantContext = Ctx

const DEFAULT_PAGE: Page = { key: 'app', label: '사이42', suggestions: ['우리 회사가 참여할 수 있는 공고는 몇 건입니까?', '오늘 먼저 볼 공고는 무엇입니까?'] }

export function useAssistant() {
  const c = useContext(Ctx)
  if (!c) throw new Error('AssistantProvider 안에서만 쓸 수 있습니다')
  return c
}

/** 화면마다 '지금 무엇을 보고 있는지'와 제안 질문을 알려 준다. null이면 알리지 않는다(홈 안에 공고 상세를 띄운 동안은 상세가 대신 알린다) */
export function useAssistantPage(page: Page | null) {
  const { setPage } = useAssistant()
  useEffect(() => {
    if (!page) return
    setPage(page)
    return () => setPage(DEFAULT_PAGE)
    // key가 같으면 다시 알리지 않는다
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [page?.key, page?.noticeId, page?.noticeTitle, page?.disabledReason])
}

// 최근 대화 순(API 6.14 목록): 마지막 메시지 시각이 늦은 것부터
const byRecent = (a?: string, b?: string) => (b ?? '').localeCompare(a ?? '')
const latestGeneral = (conversations: Record<string, Conversation>) =>
  Object.entries(conversations).filter(([key, c]) => isGeneralKey(key) && c.messages.length > 0).sort(([, a], [, b]) => byRecent(a.lastMessageAt, b.lastMessageAt))[0]?.[0]

export function AssistantProvider({ children }: { children: ReactNode }) {
  const [dockedOpen, setDockedOpen] = useState(false)
  const [pageState, setPage] = useState<Page>(DEFAULT_PAGE)
  const { user, notices: storeNotices } = useStore()
  const resolved = pageState.notice || !pageState.noticeId ? pageState : { ...pageState, notice: storeNotices.find(n => n.id === pageState.noticeId) }
  const [selectedKey, setSelectedKey] = useState<string | null>(null)
  const navigate = useNavigate()
  const { pathname, search, hash } = useLocation()
  const { chatLocked, locked, status } = useAccess()
  // 대화 데이터 통로: 서버 대화 API 또는 시연 예시 답(chatSource). 화면은 remote가 있는지만 본다
  const params0 = new URLSearchParams(search)
  const fullscreen0 = params0.get('chat') === 'full' && !chatLocked
  const source = useChatSource({ connected: !!user?.companyId && !chatLocked, userId: user?.id ?? '', companyId: user?.companyId ?? '', accountStatus: status, pageKey: resolved.key, noticeId: resolved.noticeId, title: resolved.noticeTitle, open: dockedOpen || (fullscreen0 && !resolved.disabledReason), requestedId: params0.get('thread') })
  const page = source.disabledReason ? { ...resolved, disabledReason: source.disabledReason } : resolved
  const params = new URLSearchParams(search)
  const fullscreen = params.get('chat') === 'full' && !chatLocked && !page.disabledReason
  const open = dockedOpen || fullscreen
  const remote = source.remote
  const { windowWidth } = useHomeViewport()
  const content = useRef<HTMLDivElement>(null)
  const [contentWidth, setContentWidth] = useState<number>()
  useLayoutEffect(() => {
    if (!content.current) return
    const observer = new ResizeObserver(entries => {
      const width = entries[0]?.contentRect.width
      if (width && width > 0) setContentWidth(Math.round(width * 100) / 100)
    })
    observer.observe(content.current)
    return () => observer.disconnect()
  }, [])
  const { notices, answers, deferred, answer, conversations, appendMessages, setDraft, addReviewNote, rememberSearch } = useStore()
  // 일반 대화는 여러 개: 처음에는 가장 최근 일반 대화를 이어서 열고, '새 대화'는 새 키로 시작한다(첫 질문을 보내야 목록에 남는다)
  const [generalKey, setGeneralKey] = useState(() => latestGeneral(conversations) ?? newGeneralKey())
  const requestedKey = fullscreen ? params.get('thread') : null
  const validRequestedKey = requestedKey && (isGeneralKey(requestedKey) || notices.some(notice => notice.id === requestedKey)) ? requestedKey : null
  const scope = remote ? remote.current.key : validRequestedKey ?? selectedKey ?? page.notice?.id ?? generalKey
  const currentNotice = notices.find(notice => notice.id === scope)
  const chatPage: Page = remote ? { ...page, notice: undefined, noticeId: remote.current.noticeId ?? undefined, noticeTitle: remote.current.title } : { ...page, notice: currentNotice }
  const conversation = remote ? remote.current : conversations[scope] ?? { messages: [], draft: '' }
  useEffect(() => {
    setDockedOpen(false)
    setSelectedKey(null)
  }, [pathname])

  const updateChatLocation = (next: URLSearchParams, replace = false) => {
    const query = next.toString()
    navigate(`${pathname}${query ? `?${query}` : ''}${hash}`, { replace, preventScrollReset: true, viewTransition: false })
  }
  const setFullscreen = (value: boolean) => {
    const next = new URLSearchParams(search)
    setSelectedKey(scope)
    setDockedOpen(true)
    if (value) { next.set('chat', 'full'); if (!remote || isConversationId(scope)) next.set('thread', scope); else next.delete('thread') }
    else { next.delete('chat'); next.delete('thread'); next.delete('ask') }
    updateChatLocation(next, !value)
  }
  const setOpen = (value: boolean) => {
    if (!value && fullscreen) setFullscreen(false)
    setDockedOpen(value)
  }
  const openConversation = (key: string) => {
    if (remote) remote.controller.open(key)
    setSelectedKey(key)
    if (isGeneralKey(key)) setGeneralKey(key)
    if (fullscreen) {
      const next = new URLSearchParams(search)
      next.set('thread', key)
      next.delete('ask')
      updateChatLocation(next, true)
    }
    setDockedOpen(true)
  }
  const newConversation = () => {
    if (!remote) return openConversation(newGeneralKey())
    remote.controller.newConversation()
    setDockedOpen(true)
    const next = new URLSearchParams(search); next.delete('thread'); next.delete('ask')
    updateChatLocation(next, true)
  }
  useEffect(() => {
    if (!remote || !fullscreen || !remote.current.id || isConversationId(params.get('thread'))) return
    const next = new URLSearchParams(search); next.set('thread', remote.current.id)
    updateChatLocation(next, true)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [remote?.current.id, fullscreen])
  // 이전 검색 주소의 문장은 전송하지 않고 새 입력창에 이어 받는다.
  const seedQuery = params.get('ask')
  const seeded = useRef<string | null>(null)
  useEffect(() => {
    const seedKey = `${scope}:${seedQuery}`
    if (!seedQuery || seedKey === seeded.current || chatLocked) return
    seeded.current = seedKey
    if (remote) remote.controller.setDraft(seedQuery)
    else setDraft(scope, seedQuery)
    const next = new URLSearchParams(search)
    next.delete('ask')
    navigate(`${pathname}?${next}${hash}`, { replace: true, preventScrollReset: true, viewTransition: false })
  }, [seedQuery, chatLocked, scope, setDraft, search, pathname, hash, navigate])

  function ask(q: string, intent?: 'search') {
    // API-backed notices must not receive answers from the unrelated design fixtures.
    if (page.disabledReason || chatLocked) return
    const t = q.trim()
    if (!t) return
    if (remote) { setOpen(true); void remote.controller.send(t); return }
    const isSearch = intent === 'search' || hasNoticeSearchIntent(t, !!currentNotice)
    const destination = isSearch ? undefined : navigationFor(t, currentNotice?.id)
    if (destination) { setDraft(scope, ''); setOpen(false); navigate(destination); return }
    setOpen(true)
    const current = currentNotice
    const question = current && nextQuestion(current, answers, deferred)
    const declaration = question && parseDeclaration(t, question.id)
    // 공고 대화에서 아직 모르는 회사 정보가 있으면 정보 요청을 함께 보낸다(API info.requested)
    const info: InfoRequest | undefined = current && question ? { noticeId: current.id, task: question.id, reason: question.why } : undefined
    let response: Omit<Msg, 'role'>
    if (isSearch) {
      if (!locked) rememberSearch(t)
      response = searchNoticeReply(t, notices)
    } else if (question && declaration) {
      answer(question.id, declaration, t)
      response = { text: declaration === 'unknown' ? '아직 확인하지 못한 조건으로 남겨 두었습니다. 확인되면 언제든 답변을 바꿀 수 있습니다.' : '회사에서 알려 주신 내용으로 정리했습니다. 연결된 공고에도 반영하고, 증빙 확인은 별도로 남겨 두겠습니다.' }
    } else if (current && !/[?？]|알려|설명|뭐|무엇|언제|왜|어떻게|찾아|보여/.test(t)) {
      addReviewNote(current.id, t)
      response = { text: question ? `이 공고의 추가 설명에 남겼습니다. ${question.question} 아래에서 답할 수 있습니다.` : '이 공고의 준비 내용에 정리했습니다. 자료함에서 공고 준비 메모를 만들 때 함께 반영됩니다.', references: [screen(`/documents?notice=${current.id}&from=review`, '이 공고의 자료')], info }
    } else {
      response = reply(chatPage, t, notices, answers, deferred)
      if (info && !response.info && /자격|조건|필요|정보|참여/.test(t)) response = { ...response, info }
    }
    appendMessages(scope, [{ role: 'user', text: t }, { role: 'ai', ...response }])
  }

  return (
    <Ctx.Provider value={{ remote, open, setOpen, fullscreen, setFullscreen, page: chatPage, setPage, ask, draft: conversation.draft, setDraft: text => remote ? remote.controller.setDraft(text) : setDraft(scope, text), scope, newConversation, openConversation }}>
      <div className="assistant-workspace" data-chat-open={open && !page.disabledReason || undefined} data-chat-fullscreen={fullscreen || undefined}>
        <div ref={content} className="assistant-workspace-content" inert={fullscreen || open && !page.disabledReason && windowWidth < 500 || undefined} aria-hidden={fullscreen || undefined}>
          <WorkspaceContentWidth.Provider value={contentWidth}>{children}</WorkspaceContentWidth.Provider>
        </div>
        <Panel msgs={conversation.messages} />
      </div>
    </Ctx.Provider>
  )
}

const screen = (to: string, label: string): Reference => ({ kind: 'screen', to, label })
const noticeRef = (n: Notice): Reference => ({ kind: 'notice', to: noticeDetailPath(n), label: n.title, due: n.deadline, why: n.pitch ?? n.why.split('. ')[0] })

/**
 * 시연용 응답: 실제 서비스에서는 언어 모델이 화면 정보와 공고 원문으로 답한다.
 * 공고 대화는 그 공고 원문으로 답하고 근거(문서 · 쪽 · 인용)를 붙인다. 일반 대화는 조회 결과로 답하고 원문 대신 공고 · 화면 링크를 붙인다.
 * 저장 · 준비 시작 같은 '대신 해 주기'는 하지 않는다(API 6.15: P1)
 */
function reply(page: Page, q: string, notices: Notice[], answers: Answers, deferred: TaskId[]): Omit<Msg, 'role'> {
  if (page.notice) {
    const n = page.notice
    if (/뭐부터|무엇부터|준비|할 일/.test(q)) {
      const evidence = evidenceOf(n.doc)
      return { text: n.status === 'check' ? `먼저 확인할 참여 자격이 있습니다. ${n.fix}` : `${n.fix} 마감은 ${dday(n.deadline)}입니다.`, evidence: evidence ? [evidence] : [], references: [screen(`/prepare?notice=${n.id}`, '참여 준비')] }
    }
    const { text, evidence } = answerFor(n, q)
    return { text, evidence }
  }
  const ok = notices.filter((n) => n.status === 'active' || n.status === 'conditional').sort((a, b) => daysLeft(a.deadline) - daysLeft(b.deadline))
  const fit = ok.filter((n) => n.status === 'active')
  if (/먼저|뭐부터|무엇부터|오늘/.test(q) && fit[0]) {
    const n = fit[0]
    return { text: `‘${n.title}’부터 보는 것이 좋습니다. 마감이 ${dday(n.deadline)}로 가장 가깝고, ${n.why}`, references: [noticeRef(n), ...fit.slice(1, 3).map(noticeRef)] }
  }
  if (/마감|급한|이번 주/.test(q)) {
    const soon = ok.filter((n) => daysLeft(n.deadline) <= 7)
    return soon.length ? { text: `7일 안에 마감되는 맞춤 공고는 ${soon.length}건입니다. ${soon.map((n) => `‘${n.title}’(${dday(n.deadline)})`).join(', ')}.`, references: soon.slice(0, 4).map(noticeRef) } : { text: '7일 안에 마감되는 맞춤 공고는 없습니다.', references: [screen('/home', '맞춤 공고')] }
  }
  if (/몇 건|몇개|몇 개|낼 수 있|참여할 수/.test(q))
    return { text: `등록된 공고 ${notices.length}건 중 현재 정보로 자격을 충족한 공고는 ${ok.length}건입니다. 그중 ${ok.length - fit.length}건은 실적 근거 보완이 필요합니다. 제출 서류는 별도로 확인해야 합니다.`, references: [screen('/home', '맞춤 공고'), screen('/notices', '전체 공고')] }
  if (/보류|판정|정보.*확인|확인.*정보/.test(q)) {
    const pending = notices.filter((n) => n.status === 'check')
    const next = pending.map(n => ({ notice: n, question: nextQuestion(n, answers, deferred) })).find(x => x.question)
    return {
      text: pending.length ? `정보 확인이 필요한 공고는 ${pending.length}건입니다. ${next?.question ? '아래 정보를 알려 주시면 관련 공고를 다시 검토합니다.' : '확인 전으로 남긴 조건과 발주기관에 문의할 내용을 공고에서 확인할 수 있습니다.'}` : '현재 맞춤 공고에는 추가로 확인할 자격 정보가 없습니다. 이제 준비할 서류를 살펴볼 수 있습니다.',
      references: pending.length ? [screen('/home?filter=check', '확인할 공고'), screen('/company', '회사 정보')] : [screen('/prepare', '참여 준비')],
      ...(next?.question ? { info: { noticeId: next.notice.id, task: next.question.id, reason: next.question.why } } : {}),
    }
  }
  if (/입력|채우|재무|더 하면|더하면/.test(q))
    return { text: '현재 확인하지 못한 회사 정보와 증빙은 회사 정보 화면에서 보완할 수 있습니다. 필요한 항목을 확인한 뒤 보유 자료를 등록하면 됩니다.', references: [screen('/company', '회사 정보'), screen('/documents', '자료함')] }
  if (/알림|메일/.test(q)) return { text: '이메일 알림은 세 가지입니다. 매일 아침 9시 공고 요약, 저장하거나 준비 중인 공고의 마감 3일 전 알림, 정정 공고 알림입니다. 처음에는 모두 꺼져 있고, 설정에서 켜면 그때 수신 동의를 받습니다.', references: [screen('/settings', '이메일 알림 설정')] }
  // 그 밖의 요청은 '찾기 일'로 보고 공고 찾기에 넘긴다
  if (/공고|사업|찾|검색|챗봇|데이터|예산|억/.test(q)) return searchNoticeReply(q, notices)
  return { text: '확인할 내용을 이해하지 못했습니다. 공고 이름이나 궁금한 조건을 조금 더 자세히 알려 주시면 다시 찾아보겠습니다.' }
}

/*
 * 대화 기록(API 6.14): 내가 나눈 AI 대화만, 최근 대화 순. 공고 대화는 공고마다 하나, 일반 대화는 여러 개.
 * 지우기는 없다(MVP에 삭제 API가 없다). 검색 기록은 AI 대화가 아니라서 아래 SearchHistoryList로 따로 보여 준다
 */
type ConvItem = { key: string; kind: 'notice' | 'general'; title: string; at?: string }
/** 오늘이면 시각, 아니면 날짜 */
const whenKo = (at?: string) => !at ? '' : at.slice(0, 10) === dayIso(0) ? `오늘 ${at.slice(11, 16)}` : dateKo(at.slice(0, 10))

export function ConversationList({ currentKey, current, className = '', onPick, filter = '' }: {
  currentKey: string
  /** 아직 질문이 없어 기록에 없는 지금 대화(새 대화 · 처음 연 공고) */
  current?: ConvItem
  className?: string
  onPick?: () => void
  filter?: string
}) {
  const { conversations, notices } = useStore()
  const { openConversation, remote } = useAssistant()
  const chats: ConvItem[] = remote ? remote.snapshot.list.map(item => ({ key: item.conversationId, kind: item.noticeId ? 'notice' : 'general', title: item.title || (item.noticeId ? '공고 대화' : '새 대화'), at: item.lastMessageAt ?? item.startedAt })) : Object.entries(conversations).flatMap(([key, c]): ConvItem[] => {
    if (c.messages.length === 0) return []
    if (isGeneralKey(key)) return [{ key, kind: 'general', title: conversationTitle(c), at: c.lastMessageAt }]
    const notice = notices.find((n) => n.id === key)
    return notice ? [{ key, kind: 'notice', title: notice.title, at: c.lastMessageAt }] : []
  }).sort((a, b) => byRecent(a.at, b.at))
  const items = [...(current && !chats.some((c) => c.key === current.key) ? [current] : []), ...chats].filter(item => item.title.toLocaleLowerCase().includes(filter.trim().toLocaleLowerCase()))
  if (remote && items.length === 0) return <>{filter && !remote.snapshot.listLoading && !remote.snapshot.listError && <p className="assistant-history-empty">일치하는 대화가 없어요.</p>}<ServerChatFeedback remote={remote} list /></>
  if (items.length === 0) return <p className="assistant-history-empty">{filter ? '일치하는 대화가 없어요.' : '아직 나눈 대화가 없어요.'}</p>
  return (
    <>
    <ul className={className}>
      {items.map((t, index) => {
        const isCurrent = t.key === currentKey
        const Icon = t.kind === 'notice' ? FileText : MessageSquare
        const group = !t.at || t.at.slice(0, 10) === dayIso(0) ? '오늘' : '이전 대화'
        const previous = items[index - 1]
        const previousGroup = previous && (!previous.at || previous.at.slice(0, 10) === dayIso(0) ? '오늘' : '이전 대화')
        return (
          <li key={t.key}>
            {group !== previousGroup && <p className="assistant-history-group">{group}</p>}
            <button
              type="button"
              aria-current={isCurrent || undefined}
              onClick={() => {
                onPick?.()
                if (!isCurrent) openConversation(t.key)
              }}
              title={t.title}
              className={`assistant-history-item${isCurrent ? ' is-current' : ''}`}
            >
              <Icon size={15} aria-hidden />
              <span><b>{t.title}</b><small>{t.kind === 'notice' ? '공고 대화' : '일반 대화'}{t.at && ` · ${whenKo(t.at)}`}</small></span>
              {isCurrent && <i aria-hidden />}
            </button>
          </li>
        )
      })}
    </ul>
    {remote && <ServerChatFeedback remote={remote} list />}
    </>
  )
}

/** 이전 검색 문장은 현재 채팅 안에서 다시 검색한다. */
export function SearchHistoryList({ currentQuery = '', wrap = false, limit, className = '', onPick, onRemoved }: {
  currentQuery?: string
  /** 문장을 두 줄까지(검색 탭 오른쪽 칸). 아니면 한 줄 */
  wrap?: boolean
  limit?: number
  className?: string
  onPick?: () => void
  onRemoved?: (q: string) => void
}) {
  const { searches, forgetSearch } = useStore()
  const { ask } = useAssistant()
  const items = (searches ?? []).slice(0, limit)
  if (items.length === 0) return null
  return (
    <ul className={className}>
      {items.map((r) => {
        const isCurrent = r.q === currentQuery
        return (
          <li key={r.q} className="group relative">
            <button
              type="button"
              aria-current={isCurrent || undefined}
              onClick={() => {
                onPick?.()
                if (!isCurrent) ask(r.q, 'search')
              }}
              className={`flex w-full gap-2.5 rounded-lg py-2.5 pl-3 pr-10 text-left transition-colors ${wrap ? 'items-start' : 'items-center'} ${isCurrent ? 'bg-indigo-soft' : 'hover:bg-mist'}`}
            >
              <span className="min-w-0 flex-1">
                <span className={`block text-[14px] font-semibold leading-snug ${wrap ? 'line-clamp-2' : 'truncate'} ${isCurrent ? 'text-indigo' : ''}`}>{r.q}</span>
                {wrap && <span className="mt-0.5 block text-[12px] tabular-nums text-faint">{isCurrent ? '지금' : dateKo(r.at)}</span>}
              </span>
              {!wrap && <span className="shrink-0 text-[12px] tabular-nums text-faint">{isCurrent ? '지금' : dateKo(r.at)}</span>}
            </button>
            {/* 지우기: 마우스를 올리거나 키보드로 들어오면 보인다 */}
            <button
              type="button"
              aria-label={`'${r.q}' 검색 기록 지우기`}
              onClick={() => {
                forgetSearch(r.q)
                onRemoved?.(r.q)
              }}
              className={`absolute right-1.5 grid size-7 place-items-center rounded-md text-faint opacity-0 transition-[opacity,color,background-color] hover:bg-white hover:text-ink focus-visible:opacity-100 group-hover:opacity-100 ${wrap ? 'top-2' : 'top-1/2 -translate-y-1/2'}`}
            >
              <X className="size-4" />
            </button>
          </li>
        )
      })}
    </ul>
  )
}

/**
 * 사이42 답변 하나: 본문 → 근거(문서 · 쪽 · 인용) → 화면 이동 링크(여러 개) → 추가 정보 요청.
 * 예전에 저장한 답변(근거 한 줄 source, 링크 하나 link)도 같은 모양으로 보여 준다
 */
function AiMessage({ m, onLeave }: { m: Msg; onLeave: (event: MouseEvent) => void }) {
  const references: Reference[] = m.references ?? (m.link ? [{ kind: m.link.to.startsWith('/notices/') ? 'notice' : 'screen', ...m.link }] : [])
  const [allResults, setAllResults] = useState(false)
  const visibleReferences = m.search && !allResults ? references.slice(0, 5) : references
  const legacy = m.source ? evidenceOf(m.source) : undefined
  const evidence: Evidence[] = m.evidence ?? (legacy ? [legacy] : [])
  return (
    <>
      <AnswerText text={m.text} />
      {!!m.search?.conditions.length && <ul className="assistant-search-conditions" aria-label="검색 조건">{m.search.conditions.map(condition => <li key={condition}>{condition}</li>)}</ul>}
      {evidence.length > 0 && (
        <details className="assistant-evidence mt-2.5 rounded-[8px] bg-mist px-3 text-[13px] leading-relaxed">
          <summary className="fold-summary font-semibold text-muted">근거 {evidence.length}건<ChevronDown size={15} aria-hidden /></summary>
          <ul className="space-y-2 pb-3">
            {evidence.map((e, i) => (
              <li key={i}>
                {/* 쓸 수 없는 근거(API 3.12)는 쪽 · 위치 · 인용 없이 까닭만 */}
                {e.access && e.access !== 'AVAILABLE' ? <>
                  <p className="font-semibold text-ink">{e.document}</p>
                  <p className="evidence-hidden mt-1">{HIDDEN_EVIDENCE_TEXT[e.access]}</p>
                </> : <>
                  <p className="text-muted"><span className="font-semibold text-ink">{e.document}</span>{e.page !== undefined && ` · ${e.page}쪽`}{e.section && ` · ${e.section}`}</p>
                  {e.quote && <blockquote className="mt-1 whitespace-pre-line text-ink">“{e.quote}”</blockquote>}
                </>}
              </li>
            ))}
          </ul>
        </details>
      )}
      {references.length > 0 && (
        <ul className={`assistant-reference-list ${m.search ? 'is-search' : ''} mt-2 grid grid-cols-[minmax(0,1fr)] justify-items-start ${references.some((r) => r.why) ? 'gap-2' : 'gap-0.5'}`}>
          {visibleReferences.map((r) => (
            <li key={r.to} className="min-w-0 max-w-full">
              <Link to={r.to} onClick={onLeave} className="inline-flex min-h-8 max-w-full items-center gap-1.5 text-[13px] font-semibold text-indigo hover:underline">
                {r.kind === 'notice' && <span className="shrink-0 font-medium text-faint">공고</span>}
                <span className="assistant-reference-title">{r.label}</span>
                <ArrowRight className="size-3.5 shrink-0" />
              </Link>
              {/* 공고 추천: 공고명 아래 마감일과 추천 이유 한 줄(예전에 저장한 대화에는 없을 수 있다) */}
              {r.kind === 'notice' && r.due !== undefined && <p className="text-[13px] text-muted">마감 {r.due ? `${dday(r.due)} · ${dateKo(r.due)}` : '미확정'}</p>}
              {r.kind === 'notice' && r.why && <p className="truncate text-[13px] text-muted">{r.why}</p>}
            </li>
          ))}
        </ul>
      )}
      {m.search && references.length > 5 && <button type="button" className="assistant-more-results" onClick={() => setAllResults(value => !value)}>{allResults ? '처음 5건만 보기' : `나머지 ${references.length - 5}건 보기`}<ArrowRight size={14} /></button>}
      {m.info && <InfoRequestCard info={m.info} onLeave={onLeave} />}
    </>
  )
}

/** 추가 정보 요청(API 6.16): 공고 상세의 검토 상자와 같은 선택지로 답한다. 답하면 회사 정보에 반영하고, 대화에 남긴다 */
function InfoRequestCard({ info, onLeave }: { info: InfoRequest; onLeave: (event: MouseEvent) => void }) {
  const { notices, answers, deferred, answerTexts, answer, appendMessages } = useStore()
  const { scope } = useAssistant()
  const [later, setLater] = useState(false)
  const question = QUESTIONS.find((q) => q.id === info.task)
  const notice = notices.find((n) => n.id === info.noticeId)
  if (!question || !notice) return null
  const answered = !!answers[info.task] || deferred.includes(info.task)
  const qual = notice.quals.find((q) => q.pending === info.task)
  const onReply = (r: InfoReply) => {
    const effect = replyEffect(question, r)
    if (effect) answer(question.id, effect.value, effect.text)
    if (r.type === 'LATER') setLater(true)
    appendMessages(scope, [{ role: 'user', text: replyText(r) }, { role: 'ai', text: replyAck(r) }])
  }
  return (
    <div className="mt-3 rounded-[10px] border border-line bg-white px-3.5 py-3">
      <p className="truncate text-[12px] font-semibold text-muted">추가 정보 요청{isGeneralKey(scope) && ` · ${notice.title}`}</p>
      <p className="mt-1 text-[14px] font-semibold leading-snug">{question.question}</p>
      <p className="mt-0.5 text-[13px] leading-relaxed text-muted">{info.reason}</p>
      {answered ? (
        <p className="mt-2.5 flex items-center gap-1.5 text-[13px] text-muted"><Check className="size-3.5 shrink-0 text-teal" strokeWidth={3} />답함 · {answerTexts[info.task] ?? '회사 답변'}</p>
      ) : later ? (
        <p className="mt-2.5 text-[13px] text-muted">입력이 필요한 정보로 남겨 두었습니다. <button type="button" className="font-semibold text-indigo underline-offset-4 hover:underline" onClick={() => setLater(false)}>지금 답하기</button></p>
      ) : (
        // 문서 제출은 자료함으로 옮겨 가므로 다른 링크처럼 패널을 닫는다
        <div onClickCapture={(event) => { if ((event.target as Element).closest('a')) onLeave(event) }}>
        <InfoReplyChoices
          compact
          question={question}
          documentPath={qual ? qualificationDocumentPath(notice, qual) : `/documents?notice=${notice.id}&from=review`}
          documentLabel={qual ? `${qualificationDocument(qual).label} 제출` : undefined}
          onReply={onReply}
          className="mt-2.5"
        />
        </div>
      )}
    </div>
  )
}
function Panel({ msgs }: { msgs: Msg[] }) {
  const reduced = useReducedMotion()
  const { remote, open, setOpen, fullscreen, setFullscreen, page, ask, draft: text, setDraft: setText, scope, newConversation } = useAssistant()
  const { chatLocked: locked } = useAccess()
  const { conversations, searches, user } = useStore()
  const [showList, setShowList] = useState(false)
  const [sidebarOpen, setSidebarOpen] = useState(false)
  const [historyFilter, setHistoryFilter] = useState('')
  const [searchMode, setSearchMode] = useState(false)
  const { windowWidth } = useHomeViewport()
  const collapse = () => {
    setOpen(false)
    requestAnimationFrame(() => {
      const surface = document.querySelector<HTMLElement>('.assistant-surface')
      const input = surface?.querySelector<HTMLTextAreaElement>('textarea:not(:disabled)')
      const target = input && input.getClientRects().length ? input : surface
      target?.focus({ preventScroll: true })
    })
  }
  const isNotice = remote ? remote.current.type === 'NOTICE' : !!page.notice
  const busy = !!remote && (remote.current.phase !== 'idle' || remote.current.loading || Object.values(remote.current.informationResponses).some(response => response.loading) || !!remote.current.id && !remote.current.loaded)
  const stop = remote?.current.pendingId && remote.current.phase !== 'cancelling' ? () => void remote.controller.cancel() : undefined
  // 지금 대화: 공고 대화는 공고 이름, 일반 대화는 첫 질문(아직 없으면 새 대화)
  const th: ConvItem = { key: scope, kind: isNotice ? 'notice' : 'general', title: remote ? remote.current.title : page.notice?.title ?? (msgs.length && conversations[scope] ? conversationTitle(conversations[scope]) : '새 대화') }
  const [switched, setSwitched] = useState<string | null>(null)
  const previousThread = useRef(th.key)
  useEffect(() => {
    setSwitched(null)
    const previous = previousThread.current
    if (previous === th.key) return
    previousThread.current = th.key
    setShowList(false)
    setSidebarOpen(false)
    setSearchMode(false)
    if (!open) return
    setSwitched(isNotice ? '이 공고의 대화로 이동했습니다' : !isGeneralKey(previous) ? '사이42 대화로 돌아왔습니다' : msgs.length ? '지난 대화를 열었습니다' : '새 대화를 시작했습니다')
    const timer = window.setTimeout(() => setSwitched(null), 3500)
    return () => clearTimeout(timer)
    // 대화가 바뀔 때만 띠를 띄운다(메시지 수가 바뀔 때는 아니다)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [th.key, open, isNotice])
  // 링크를 눌러 다른 화면으로 가면 패널을 닫는다(새 탭 · 창으로 열 때는 그대로)
  const leave = (event: MouseEvent) => {
    if (event.button === 0 && !event.metaKey && !event.ctrlKey && !event.shiftKey && !event.altKey) setOpen(false)
  }
  const scroll = useRef<HTMLDivElement>(null)
  const followAnswer = useRef(true)
  const previousMessages = useRef({ key: scope, first: '', height: 0, count: 0 })
  const input = useRef<HTMLTextAreaElement>(null)
  const historyButton = useRef<HTMLButtonElement>(null)
  const sidebarInput = useRef<HTMLInputElement>(null)
  useEffect(() => {
    if (open) (showList && !fullscreen ? historyButton.current : input.current)?.focus({ preventScroll: true })
  }, [open, showList, fullscreen, th.key])
  useEffect(() => {
    if (sidebarOpen) sidebarInput.current?.focus({ preventScroll: true })
    else if (fullscreen) input.current?.focus({ preventScroll: true })
  }, [sidebarOpen, fullscreen])
  useLayoutEffect(() => {
    const element = scroll.current
    if (!open || !element) return
    const previous = previousMessages.current
    const first = msgs[0]?.clientMessageId ?? msgs[0]?.id ?? ''
    const older = previous.key === scope && previous.first && first !== previous.first && msgs.length > previous.count
    if (older) element.scrollTop += element.scrollHeight - previous.height
    else if (previous.key !== scope || followAnswer.current) element.scrollTop = element.scrollHeight
    previousMessages.current = { key: scope, first, height: element.scrollHeight, count: msgs.length }
  }, [msgs, open, scope, remote?.current.loadingMore])
  useEffect(() => {
    if (!open || !fullscreen && windowWidth >= 500) return
    const previous = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    return () => { document.body.style.overflow = previous }
  }, [open, fullscreen, windowWidth])
  const send = (question: string) => {
    setShowList(false)
    followAnswer.current = true
    ask(question, searchMode ? 'search' : undefined)
    input.current?.focus({ preventScroll: true })
  }
  const beginSearch = () => {
    setShowList(false)
    setSearchMode(value => !value)
    input.current?.focus({ preventScroll: true })
  }
  if (page.disabledReason) return <AssistantHoverDock open={false} locked>
    <div id="assistant-mini-preview" className="assistant-bubble-dock">
      <AssistantComposer value="" onChange={() => {}} onSend={() => {}} disabled placeholder={page.disabledReason} />
    </div>
  </AssistantHoverDock>
  return <>
    <AssistantHoverDock open={open} locked={locked}>
      <AssistantBubble page={page} open={open} onToggle={() => { setShowList(false); setOpen(true) }} draft={text} onDraft={setText} onAsk={ask} sendNotice={remote?.accessNotice} accessPending={remote?.accessPending} busy={busy} onStop={stop} />
    </AssistantHoverDock>
    <AnimatePresence>
      {open && (
        <motion.aside key="panel" initial={{ x: reduced ? 0 : '100%' }} animate={{ x: 0 }} exit={{ x: reduced ? 0 : '100%' }} transition={{ duration: reduced ? 0 : .42, ease: [.22, 1, .36, 1] }} onKeyDown={event => {
          if (event.key === 'Escape') {
            event.preventDefault()
            if (sidebarOpen) setSidebarOpen(false)
            else if (showList) setShowList(false)
            else if (fullscreen) setFullscreen(false)
            else collapse()
            return
          }
          if (event.key === 'Tab' && (fullscreen || windowWidth < 500)) {
            const elements = Array.from(event.currentTarget.querySelectorAll<HTMLElement>('button:not(:disabled), a[href], input:not(:disabled), select:not(:disabled), textarea:not(:disabled), summary, [tabindex="0"]')).filter(element => element.getClientRects().length > 0 && !element.closest('[inert]'))
            const first = elements[0], last = elements.at(-1)
            if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last?.focus() }
            else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first?.focus() }
          }
        }}
          role={fullscreen || windowWidth < 500 ? 'dialog' : 'complementary'}
          aria-modal={fullscreen || windowWidth < 500 || undefined}
          id="assistant-side-panel"
          aria-label={fullscreen ? '사이42 전체화면 채팅' : '사이42에게 묻기'}
          className={`assistant-panel${fullscreen ? ' is-fullscreen' : ''}${sidebarOpen ? ' is-sidebar-open' : ''}${msgs.length ? '' : ' is-empty'}`}
        >
          {!fullscreen && windowWidth > 640 && <AssistantResizeHandle viewportWidth={windowWidth} />}
          {fullscreen && <>
            <button className="assistant-sidebar-scrim" type="button" aria-label="대화 목록 닫기" tabIndex={-1} onClick={() => setSidebarOpen(false)} />
            <aside className="assistant-full-sidebar" aria-label="대화 목록" onTransitionEnd={event => {
              if (sidebarOpen && event.target === event.currentTarget && !event.currentTarget.contains(document.activeElement)) sidebarInput.current?.focus({ preventScroll: true })
            }}>
              <div className="assistant-sidebar-brand"><DoorMark size={26} /><b>사이42</b><button type="button" className="assistant-sidebar-close" aria-label="대화 목록 접기" onClick={() => setSidebarOpen(false)}><PanelLeftClose size={18} /></button></div>
              <button type="button" className="assistant-new-chat" onClick={() => { setHistoryFilter(''); newConversation() }} disabled={locked}><Plus size={17} />새 대화</button>
              <label className="assistant-history-search"><Search size={15} aria-hidden /><input ref={sidebarInput} value={historyFilter} onChange={event => setHistoryFilter(event.target.value)} placeholder="대화 검색" aria-label="대화 검색" /></label>
              <div className="assistant-sidebar-history"><ConversationList currentKey={th.key} current={th} filter={historyFilter} onPick={() => setSidebarOpen(false)} /></div>
              <footer><span className="assistant-chat-avatar">{user?.name.slice(0, 1)}</span><span><b>{user?.name}</b><small>{user?.company}</small></span><button type="button" aria-label="화면으로 돌아가기" title="화면으로 돌아가기" onClick={() => setFullscreen(false)}><ArrowLeft size={18} /></button></footer>
            </aside>
          </>}
          <div className="assistant-panel-main" inert={fullscreen && sidebarOpen && windowWidth < 760 || undefined}>
          <header className="assistant-panel-heading">
            <div className="flex items-center gap-2">
              {fullscreen && <button type="button" className="assistant-sidebar-toggle" onClick={() => setSidebarOpen(true)} aria-label="대화 목록 열기" aria-expanded={sidebarOpen}><PanelLeftOpen size={18} /></button>}
              <span className="assistant-panel-brand"><DoorMark size={22} /><b>사이42</b></span>
              <span className="assistant-panel-context min-w-0 flex-1 truncate">{isNotice ? '공고 대화' : fullscreen ? th.title : '대화'}</span>
              {!fullscreen && <>
                <button type="button" onClick={newConversation} disabled={locked} aria-label="새 대화" title="새 대화" className="assistant-icon-button">
                  <Plus className="size-[18px]" />
                </button>
              <button
                ref={historyButton}
                type="button"
                onClick={() => setShowList(!showList)}
                aria-expanded={showList}
                aria-label="대화 기록"
                title="대화 기록"
                className="grid size-10 shrink-0 place-items-center rounded-xl text-muted hover:bg-mist hover:text-ink"
              >
                <History className="size-[18px]" />
              </button>
              </>}
              <button type="button" onClick={() => { setShowList(false); setFullscreen(!fullscreen) }} aria-label={fullscreen ? '우측 채팅으로 축소' : '채팅 전체화면'} title={fullscreen ? '우측 채팅으로 축소' : '전체화면으로 보기'} className="assistant-icon-button">
                {fullscreen ? <Minimize2 size={17} /> : <Maximize2 size={17} />}
              </button>
              <button type="button" onClick={collapse} aria-label="대화 패널 닫기" className="grid size-10 shrink-0 place-items-center rounded-xl text-muted hover:bg-mist hover:text-ink">
                <X className="size-5" />
              </button>
            </div>
            {!fullscreen && !isNotice && <p className="assistant-thread-title">{msgs.length ? th.title : '무엇을 도와드릴까요?'}</p>}
            {isNotice && <Link to={`/notices/${remote ? page.noticeId : scope}`} onClick={leave} className="assistant-notice-context"><FileText size={14} /><span>{remote ? page.noticeTitle : page.notice?.title}</span><ArrowRight size={14} /></Link>}
          </header>
          <p role="status" className="sr-only">{switched}</p>

          {showList && !fullscreen && <div className="assistant-conversation-list overflow-y-auto rounded-[10px] border border-line bg-white p-1 text-ink">
            <p className="px-3 pb-1 pt-2 text-[12px] font-semibold text-faint">대화</p>
            <ConversationList currentKey={th.key} current={th} onPick={() => setShowList(false)} />
            {!remote && !!searches?.length && <p className="mt-1 border-t border-line px-3 pb-1 pt-3 text-[12px] font-semibold text-faint">최근 검색</p>}
            {!remote && <SearchHistoryList limit={3} onPick={() => setShowList(false)} />}
          </div>}

          <div ref={scroll} hidden={showList && !fullscreen} className="assistant-messages" role="log" aria-label="대화 내용" aria-live="polite" onScroll={event => { const el = event.currentTarget; followAnswer.current = el.scrollHeight - el.scrollTop - el.clientHeight < 72 }}>
            {remote && <>
              <ServerChatFeedback remote={remote} />
              {remote.current.hasMore && <button type="button" className="assistant-history-more" disabled={remote.current.loadingMore || busy} onClick={() => void remote.controller.load(scope, true)}>{remote.current.loadingMore ? '불러오는 중' : '이전 메시지 보기'}</button>}
            </>}
            {msgs.length === 0 && !remote?.current.loading && !remote?.current.error && <div className="assistant-chat-welcome">
              <DoorMark size={fullscreen ? 46 : 32} />
              <h1>{isNotice ? '이 공고, 함께 살펴볼까요?' : '어떤 기회를 찾고 계신가요?'}</h1>
              <p>{isNotice ? '궁금한 조건이나 준비할 내용을 물어보세요.' : '공고 검색부터 참여 준비까지, 사이42와 함께.'}</p>
              {remote ? <ServerChatSuggestions remote={remote} disabled={locked || busy || remote.accessPending || !!remote.accessNotice} onSend={send} /> : <div className="assistant-chat-examples">{(isNotice ? ['핵심 과업 알려줘', '먼저 준비할 것은?'] : SEARCH_EXAMPLES).map(question => <button key={question} type="button" onClick={() => send(question)} disabled={locked || busy}><span>{question}</span><ArrowRight size={15} /></button>)}</div>}
            </div>}
            <ul className="assistant-message-thread">
              {msgs.map((m, i) =>
                m.role === 'user' ? (
                  <motion.li initial={{ opacity: 0, y: reduced ? 0 : 8 }} animate={{ opacity: 1, y: 0 }} key={m.clientMessageId ? `user:${m.clientMessageId}` : m.id ?? i} className="assistant-user-message ml-auto w-fit max-w-[85%] rounded-[8px] rounded-br-md bg-mist px-3.5 py-2.5 text-[15px] leading-relaxed">
                    <p className="whitespace-pre-line">{m.text}</p>
                  </motion.li>
                ) : (
                  <motion.li initial={{ opacity: 0, y: reduced ? 0 : 10 }} animate={{ opacity: 1, y: 0 }} transition={{ delay: .08 }} key={m.clientMessageId ? `ai:${m.clientMessageId}` : m.id ?? i} className="assistant-ai-message text-[15px] leading-[1.7]">
                    <span className="assistant-reply-brand"><DoorMark size={17} />사이42</span><AiMessage m={m} onLeave={leave} />
                    {remote && messageStatusText(m) && <p className="assistant-message-status" role="status">{messageStatusText(m)}</p>}
                  </motion.li>
                ),
              )}
            </ul>
            {remote && <ChatInformationRequests key={`${user?.id}:${user?.companyId}:${remote.current.key}`} remote={remote} companyId={user?.companyId ?? ''} onLeave={leave} />}
            {remote && msgs.length > 0 && <ServerChatSuggestions remote={remote} disabled={locked || busy || remote.accessPending || !!remote.accessNotice} onSend={send} />}
          </div>

          {/* 닫힌 상태와 같은 미니 입력창을 유지한다. */}
          <div className="assistant-panel-compose">
            <div className="assistant-compose-inner">
              {remote && <ServerChatAccess remote={remote} />}
              <div className="assistant-compose-tools"><button type="button" onClick={beginSearch} aria-pressed={searchMode} disabled={locked}><Search size={15} />공고 검색{searchMode && <X size={12} />}</button>{searchMode && <span>분야 · 예산 · 마감 조건으로 찾기</span>}</div>
              <AssistantComposer value={text} onChange={setText} onSend={send} inputRef={input} disabled={locked} sendNotice={remote?.accessNotice} accessPending={remote?.accessPending} busy={busy} onStop={stop} placeholder={locked ? '회사 확인 후 사용할 수 있습니다' : searchMode ? '어떤 공고를 찾으시나요?' : '공고를 찾거나 궁금한 점을 물어보세요'} />
            </div>
          </div>
          </div>
        </motion.aside>
      )}
    </AnimatePresence>
  </>
}
