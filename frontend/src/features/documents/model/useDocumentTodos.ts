import { useEffect, useState } from 'react'
import { showToast } from '../../../shared/ui/Toast'
import { useAccess } from '../../auth/components/CompanyAccess'
import { LOCKED_TOAST } from '../../auth/lib/verification'
import { useStore } from '../../../app/store'
import type { Notice, TaskId } from '../../notices/data/notices'
import { TODAY } from '../../notices/lib/noticeFormat'
import { financeReady } from '../../company/lib/finance'
import { loadProfile } from '../../company/api/profileApi'
import { FINANCE_FIELD, financeFacts } from '../../company/lib/profileFacts'
import { useDocuments } from './DocumentsProvider'
import { processingOf, type WorkspaceDocument } from '../lib/documents'

/**
 * 자료에서 나온 할 일(11-09): 회사 정보 '먼저 채울 정보'와 자료함 위 남색 카드가 같은 목록을 쓴다.
 * 먼저 채울 정보에는 할 일 전부(질문 + 자료 확인 + 직접 입력), 자료함에는 그중 자료에서 나온 것만 나온다.
 * 한쪽에서 처리하면 같은 자료 · 같은 저장 값을 보므로 양쪽에서 같이 빠진다.
 * - confirm: AI가 읽은 값(인증 · 실적)을 맞는지 확인. 인증서가 질문(예: ISMS 보유?)과 같은 정보면 question에 그 질문 id를 두고, 질문 대신 이것을 묻는다
 * - finance: 재무 자료는 읽지 않고 보관만 하므로(BE1 11-05) 가장 최근 회계연도 숫자 3개를 직접 넣는다
 * 이득 공고 수(notices)는 시연 데이터의 판정 막힘 표시로 센다. 서버는 공고별 조건(8.2)을 회사 단위로 모아 주는 API를 BE3에 요청해 두었다(11-09)
 */
export type DocTodo = {
  key: string
  file: WorkspaceDocument
  type: 'confirm' | 'finance'
  /** 확인할 값 이름: 인증 · 실적 · 재무 */
  word: '인증' | '실적' | '재무'
  /** 찾은 것의 짧은 이름(ISMS-P · 지능형 상담 시스템 구축) */
  name?: string
  /** 카드에 함께 보여 줄 읽은 값(최대 3개) */
  values: { label: string; value: string }[]
  /** 같은 정보를 묻는 회사 정보 질문(있으면 그 질문은 숨기고 이 할 일로 묻는다) */
  question?: TaskId
  /** 이 할 일을 마치면 판정되는 공고(마감 가까운 순) */
  notices: Notice[]
  /** 서버 자료: 찾은 후보 수. 값은 상세(6.12-1)를 열어야 알 수 있어 카드에서는 확인 창으로 보낸다 */
  remoteCount?: number
}

/** 재무 직접 입력 연도: 가장 최근에 끝난 해(재무 탭 · 홈 할 일의 '입력함' 기준과 같다) */
export const FINANCE_YEAR = String(TODAY.getFullYear() - 1)
/** 재무 탭 한 해의 칸(매출 · 영업이익 · 순이익 · 자산 · 부채 · 자본 · 자본금) */
const FINANCE_KEYS = Object.keys(FINANCE_FIELD)
const FINANCE_RULE = /매출|신용평가|재무|자본|부채/

const pick = (file: WorkspaceDocument, ...labels: string[]) => file.extraction?.values.find(v => labels.includes(v.label))?.value
/** 'ISMS-P(정보보호 및 …)'처럼 괄호 설명이 붙은 이름은 앞부분만 */
const shortName = (name?: string) => name?.replace(/\s*\(.*\)\s*$/, '').trim() || undefined
/** 인증서가 회사 정보 질문 중 무엇과 같은 정보인지 */
const questionOf = (file: WorkspaceDocument): TaskId | undefined => {
  if (file.kind !== 'CERTIFICATE') return undefined
  const text = `${file.name} ${pick(file, '인증명') ?? ''}`
  if (/ISMS/i.test(text)) return 'isms'
  if (/소기업|중소기업\s*확인/.test(text)) return 'small'
  return undefined
}
/** 자료가 어떤 자격 조건과 관계있는지(시연 판정 데이터에서 공고를 찾을 때) */
const qualRule = (file: WorkspaceDocument): RegExp | null => {
  if (file.kind === 'FINANCIAL') return FINANCE_RULE
  if (file.kind === 'PROJECT_EVIDENCE') return /실적/
  const q = questionOf(file)
  if (q === 'isms') return /ISMS/i
  if (/경쟁입찰|조달청/.test(`${file.name} ${pick(file, '등록 분야') ?? ''}`)) return /경쟁입찰참가자격/
  return null
}
const byDeadline = (a: Notice, b: Notice) => (a.deadline ?? '9').localeCompare(b.deadline ?? '9')

/** 확인을 기다리는 자료인지(읽기를 마쳤고, 아직 정하지 않은 값이 있음) */
export function waitsForConfirm(file: WorkspaceDocument) {
  if (file.draftText !== undefined) return false
  const processing = processingOf(file)
  if (file.remote) return processing?.nextAction === 'CONFIRM_VALUES'
  return processing?.status === 'CANDIDATES_READY' && !file.reviewedAt && !!file.extraction?.values.some(v => !v.decision)
}

/**
 * pool: 판정 대상 공고(홈 · 회사 정보는 관심 범위 안의 진행 중 공고). 빠지면 숨기지 않은 진행 중 공고 전체
 */
/** 회사 정보 재무 탭이 서버에 저장을 마쳤을 때(할 일을 다시 정한다) */
export const FINANCE_CHANGED = 'sai42:finance-changed'

export function useDocumentTodos(pool?: Notice[]) {
  const { notices: all, hidden, answers, edits, user } = useStore()
  const { files } = useDocuments()
  const notices = pool ?? all.filter(n => !(n.id in hidden) && (n.noticeStatus === 'OPEN' || n.noticeStatus === 'UNKNOWN'))
  const uploaded = files.filter(f => f.draftText === undefined)
  // 서버 계정: 재무 값은 프로필(6.9)에서 본다
  // 그 해에 넣은 재무 칸(키 → 값). null이면 아직 모름(불러오는 중 · 실패)
  const [serverFinance, setServerFinance] = useState<Record<string, string> | null>(null)
  const [reload, setReload] = useState(0)
  useEffect(() => {
    // 11-11: 재무 자료를 올리지 않았어도 재무 할 일(홈 · 회사 정보 먼저 채울 정보)을 정하려면 서버 값이 필요하다
    if (!user?.server || !user.companyId) return
    let alive = true
    loadProfile(user).then(p => { if (alive) setServerFinance(financeFacts(p).years[FINANCE_YEAR] ?? {}) }).catch(() => { if (alive) setServerFinance(null) })
    return () => { alive = false }
  }, [user?.server, user?.companyId, reload]) // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => {
    if (!user?.server) return
    const again = () => setReload(n => n + 1)
    window.addEventListener(FINANCE_CHANGED, again)
    return () => window.removeEventListener(FINANCE_CHANGED, again)
  }, [user?.server])
  const localYear = (() => { try { return (JSON.parse(edits['finance:form'] ?? 'null')?.years?.[FINANCE_YEAR] ?? {}) as Record<string, string> } catch { return {} } })()
  // 할 일로 볼지(매출액이 있으면 넣은 것으로 친다, 재무 탭 · 홈과 같은 기준). 서버 값을 아직 모르면 할 일로 띄우지 않는다
  const financeSaved = user?.server ? serverFinance === null || !!serverFinance.revenue : financeReady(edits['finance:form'])
  // 자료함 재무 줄(11-09 나안): '2025년 7칸 중 n칸 입력'. 모르면 null
  const yearValues = user?.server ? serverFinance : localYear
  const financeFilled = yearValues ? FINANCE_KEYS.filter(k => yearValues[k]).length : null

  const blocked = (rule: RegExp | null, question?: TaskId) => notices
    .filter(n => (question && !answers[question] && (n.pending === question || n.quals.some(q => q.pending === question && q.state === '정보 부족'))) || (!question && rule && n.quals.some(q => q.state === '정보 부족' && rule.test(q.name))))
    .sort(byDeadline)

  const confirms: DocTodo[] = uploaded.filter(waitsForConfirm).sort((a, b) => b.updatedAt.localeCompare(a.updatedAt)).map(file => {
    const word = file.kind === 'PROJECT_EVIDENCE' ? '실적' as const : '인증' as const
    const question = questionOf(file)
    const values = (file.extraction?.values ?? []).filter(v => !['사업명', '인증명', '업체명'].includes(v.label)).slice(0, 3).map(v => ({ label: v.label, value: v.value }))
    return { key: `doc:${file.id}`, file, type: 'confirm', word, name: shortName(pick(file, '사업명', '인증명', '등록 분야')), values, question, notices: blocked(qualRule(file), question), remoteCount: file.remote ? processingOf(file)?.candidateCount ?? undefined : undefined }
  })
  // 재무 자료가 있고 아직 최근 해 매출액이 없으면, 가장 최근에 올린 재무 자료 하나로 묻는다
  const financeFile = financeSaved ? undefined : uploaded.filter(f => f.kind === 'FINANCIAL').sort((a, b) => b.updatedAt.localeCompare(a.updatedAt))[0]
  const finance: DocTodo[] = financeFile ? [{ key: `doc:${financeFile.id}`, file: financeFile, type: 'finance', word: '재무', values: [], notices: blocked(FINANCE_RULE) }] : []
  const items = [...confirms, ...finance]
  // 다 하면 판정되는 공고(겹치는 공고는 한 번만)
  const gain = new Set(items.flatMap(t => t.notices.map(n => n.id))).size
  return { items, gain, financeSaved, financeFilled, financeTotal: FINANCE_KEYS.length, financeYear: FINANCE_YEAR, refreshFinance: () => setReload(n => n + 1) }
}
export type DocumentTodos = ReturnType<typeof useDocumentTodos>

/**
 * 확인할 자료를 '맞습니다'로 마친다(자료함 남색 카드 · 회사 정보 먼저 채울 정보가 같이 쓴다).
 * 시연 자료: 정하지 않은 값을 모두 '반영'으로 정하고 확인을 마친다. 같은 정보를 묻는 질문(ISMS 보유 등)에도 '있음'으로 답한다.
 * 서버 자료는 읽은 값을 상세에서 봐야 해서 여기서 바로 마치지 않는다(확인 창으로 보낸다). 마쳤으면 true
 */
export function useAcceptDocTodo() {
  const { save } = useDocuments()
  const { answer } = useStore()
  const { status } = useAccess()
  return async (item: DocTodo) => {
    if (status !== 'verified') { showToast(LOCKED_TOAST[status]); return false }
    const { file } = item
    if (file.remote || !file.extraction) return false
    const ex = file.extraction
    const ok = await save([{ ...file, extraction: { ...ex, values: ex.values.map(v => (v.decision ? v : { ...v, decision: 'accept' as const })), status: 'confirmed' }, reviewedAt: new Date().toISOString() }])
    if (ok && item.question) answer(item.question, 'yes')
    return ok
  }
}
/** 할 일 한 줄 이름(먼저 채울 정보 · 처리 뒤 안내가 같이 쓴다) */
export const docTodoName = (item: DocTodo) => (item.name ? `${item.name} ${item.word}` : item.word)
