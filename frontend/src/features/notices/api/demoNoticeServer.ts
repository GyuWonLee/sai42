import { demoStoreSnapshot } from '../../../app/store'
import { NOTICES, type Notice } from '../data/notices'
import { demoNoticeAnalysis, demoNoticeDetail } from '../lib/demoNoticeAdapter'
import { customNotices, reasonFor, recommendationGroup } from '../lib/recommendations'
import { daysLeft, nowMs } from '../lib/noticeFormat'
import { fitScore } from '../lib/fitScore'
import { taskFitOf } from '../lib/taskFit'
import { recommendationFactsOf } from '../lib/recommendationFacts'
import type { RecommendationCard, RecommendationPage } from './noticeAnalysisApi'
import { demoAnalysis, demoAnalysisSummary, type AnalysisSource } from '../model/noticeAnalysis'
import type { NoticeAnalysisDetail } from './noticeAnalysisApi'
import type { NoticeMemo, ReadState } from './noticeExtrasApi'

/*
 * 시연(dev:demo) 가짜 서버 · 공고 쪽(11-11). 화면은 서버와 같은 API 함수를 부르고, 응답만 여기서 예시 저장소로 만든다.
 * 공고 상세(7.2) · 분석 결과(8.2) · 분석 요청(8.4) · 작업 상태(8.5) · 변경 이력(8.3) · 분석 요약 · 팀 메모 · 읽음 상태
 */
const store = () => demoStoreSnapshot()
/** 예시 저장소의 공고(회사 정보 답에 따라 판정이 바뀐 값). 저장소가 아직 없으면 처음 예시 */
const notices = (): Notice[] => { const s = store(); return s && !s.user?.server ? s.notices : NOTICES }
/** 공고 ID 또는 신청 단위 ID(`n1-u1`)로 예시 공고를 찾는다 */
export const demoNoticeOf = (id: string) => { const key = id.replace(/-u\d+$/, ''); return notices().find(n => n.id === key) }

function source(): AnalysisSource {
  const s = store()
  return { notices: notices(), user: s?.user ?? null, judged: s?.judged ?? [], fields: s?.fields ?? [], forced: typeof location === 'undefined' ? null : new URLSearchParams(location.search).get('analysis') }
}

function analysisOf(n: Notice): NoticeAnalysisDetail {
  const s = store()
  const state = demoAnalysis.state(n, source())
  const versionId = `${n.id}-v${n.order || '0'}`
  const requestable = state.e.blocked || n.cancelled ? false : state.e.retryable === undefined ? true : state.e.retryable
  if (!state.hasResult) return { noticeId: n.id, jobStatus: state.job, currentValidity: state.validity, analysisId: null, noticeVersionId: versionId, reason: null, analysisRequestable: requestable }
  // 자동 분석된 공고도 판정한 공고로 센다(예전 시연 화면이 공고를 열 때 하던 일)
  if (state.kind === 'current' && s && !(s.judged ?? []).includes(n.id)) s.markJudged([n.id])
  const user = s?.user ?? null
  const result = demoNoticeAnalysis(state.shown, reasonFor(state.shown, user, s?.fields ?? []) || null, !(user && user.example !== false), true)
  return { ...result, jobStatus: state.job, currentValidity: state.validity, analysisRequestable: state.kind === 'failed' ? requestable : null }
}

/** 예시 저장소의 메모 시각('10월 21일 09:12' · '방금')을 API처럼 ISO 시각으로 */
function memoTime(at: string) {
  const m = at.match(/(\d+)월 (\d+)일(?: (\d+):(\d+))?/)
  if (!m) return new Date(nowMs()).toISOString()
  const pad = (v: string | undefined) => String(v ?? '0').padStart(2, '0')
  return `${new Date(nowMs()).getFullYear()}-${pad(m[1])}-${pad(m[2])}T${pad(m[3])}:${pad(m[4])}:00+09:00`
}

function memoList(noticeId: string): NoticeMemo[] {
  const s = store()
  return (s?.memos[noticeId] ?? []).map((m, i) => ({ memoId: String(i), noticeId, authorUserId: m.who, authorName: m.who, body: m.text, version: 0, createdAt: memoTime(m.at), updatedAt: memoTime(m.at), mine: m.who === s?.user?.name }))
}

const ELIGIBILITY: Record<Notice['status'], string> = { active: 'SATISFIED', conditional: 'ACTION_REQUIRED', check: 'COMPANY_INFO_REQUIRED', no: 'PARTICIPATION_RESTRICTED' }

/** 추천 목록(8.1): 예시 저장소의 맞춤 공고를 추천 카드 모양으로. 순서는 적합도 높은 순 → 마감 가까운 순(서버 정렬 흉내) */
function recommendations(): RecommendationPage {
  const s = store()
  const user = s?.user ?? null
  const fields = s?.fields ?? []
  const src = source()
  const evidence = !!user && user.example !== false
  // 11-12: 사전규격 단계 예시는 추천하지 않는다(서버 추천은 입찰공고만)
  const cards = customNotices(notices().filter(n => n.stage !== '사전규격'), user, fields)
    .map(n => ({ n, score: fitScore(n).total }))
    .sort((a, b) => b.score - a.score || daysLeft(a.n.deadline) - daysLeft(b.n.deadline))
    .map(({ n, score }): RecommendationCard => {
      const state = demoAnalysis.state(n, src)
      const shown = state.shown
      const group = recommendationGroup(shown)
      const facts = recommendationFactsOf(shown, evidence)
      return {
        recommendationId: `reco-${n.id}`, noticeId: n.id, parentNoticeId: null, noticeVersionId: `${n.id}-v${n.order || '0'}`, title: n.title, organization: n.agency,
        group: group !== 'EXCLUDED' ? group : shown.status === 'no' ? 'EXCLUDED_ELIGIBILITY' : 'EXCLUDED_TASK_FIT',
        eligibilityStatus: ELIGIBILITY[shown.status], taskFit: taskFitOf(shown).fit, representativeReason: reasonFor(shown, user, fields) || null,
        needsCompanyInput: shown.status === 'check', needsSourceReview: shown.quals.some(q => q.state === '확인 필요'),
        representativeDeadline: n.deadline ? { type: n.stage === '사전규격' ? 'PRE_SPEC_OPINION' : 'BID_SUBMISSION', at: `${n.deadline}T18:00:00+09:00` } : null,
        jobStatus: state.job === 'NOT_REQUESTED' ? 'SUCCEEDED' : state.job, currentValidity: state.hasResult ? state.validity : 'CURRENT',
        dataBasis: evidence ? 'COMPANY_SHARED' : 'PUBLIC_ONLY', analysisVersion: 1,
        pendingNoticeCorrection: n.pendingCorrection ? { order: n.pendingCorrection.order || null, detectedAt: n.pendingCorrection.detectedAt, changedFields: n.pendingCorrection.changedFields } : null,
        score: { official: score, bonus: 0, total: score },
        amount: Number.isFinite(n.budget) ? { value: n.budget, currency: 'KRW' } : null,
        eligibilitySummary: facts.eligibility,
        relatedProjectCount: facts.relatedProjects,
      }
    })
  return { items: cards, nextCursor: null, hasNext: false, analysisState: { queued: 0, processing: 0, interestConfigured: fields.length > 0 } }
}

/** 요청 하나. 공고 쪽 주소가 아니면 undefined(다른 가짜 서버 처리로 넘긴다) */
export function handleNoticeDemo(method: string, path: string, body: Record<string, unknown>): unknown {
  let m: RegExpMatchArray | null
  const s = store()
  if (method === 'GET' && path === '/notices') return undefined
  // 숨긴 공고 목록: 예시 저장소에서 숨긴 공고(숨기기 · 다시 보기는 화면이 저장소를 바로 바꾼다)
  if (method === 'GET' && path === '/users/me/hidden-notices') return {
    items: Object.keys(s?.hidden ?? {}).map(id => demoNoticeOf(id)).filter((n): n is Notice => !!n).map(n => {
      const detail = demoNoticeDetail(n)
      return { noticeId: n.id, hiddenAt: new Date(nowMs()).toISOString(), accessible: true, notice: { bidNoticeNumber: detail.bidNoticeNumber, currentVersionId: detail.currentVersionId, title: n.title, cancelled: !!n.cancelled, organization: detail.organization, status: detail.status, statusReason: null, representativeDeadline: detail.representativeDeadline } }
    }),
    nextCursor: null, hasNext: false,
  }
  if (method === 'GET' && /^\/companies\/[^/]+\/recommendations$/.test(path)) return recommendations()
  if (method === 'GET' && (m = path.match(/^\/notices\/([^/?]+)$/))) { const n = demoNoticeOf(decodeURIComponent(m[1])); return n ? demoNoticeDetail(n) : undefined }
  // 원문 · 첨부 · 공고 버전 · 정정 내용(11-12): 예시 공고의 파일 목록과 정정 기록을 API 모양으로.
  // 시연은 '파일을 다 받아 둔 상태'를 보여 준다: 보기 = 시연용 미리보기 그림, 다운로드 = 시연용 PDF 한 장
  if (method === 'GET' && (m = path.match(/^\/notices\/([^/]+)\/original-access$/))) {
    const n = demoNoticeOf(decodeURIComponent(m[1]))
    if (!n) return undefined
    return {
      noticeId: n.id, noticeVersionId: `${n.id}-v${n.order || '0'}`, sourceUrl: null,
      bidNoticeNumber: n.bidNoticeNumber || null, noticeOrder: n.order || null, title: n.title, organization: n.agency,
      attachments: n.files.map((file, i) => ({
        documentId: `${n.id}-f${i}`, role: i === 0 ? 'STANDARD_NOTICE' : 'ATTACHMENT', originalName: file.name, mimeType: demoMimeType(file.name), byteSize: demoByteSize(file.size),
        sourceUrl: null, available: true, downloadUrl: `${location.origin}/demo/attachment.pdf`, expiresAt: null, unavailableReason: null, failureReason: null, sameContentAs: null, viewStatus: 'READY',
      })),
    }
  }
  if (method === 'GET' && (m = path.match(/^\/notices\/([^/]+)\/attachments\/([^/]+)\/content$/))) {
    const n = demoNoticeOf(decodeURIComponent(m[1]))
    const file = n?.files[Number(decodeURIComponent(m[2]).split('-f').at(-1))]
    return n && file ? demoAttachmentImage(n.title, file.name, file.points) : undefined
  }
  if (method === 'GET' && (m = path.match(/^\/notices\/([^/]+)\/versions$/))) {
    const n = demoNoticeOf(decodeURIComponent(m[1]))
    if (!n) return undefined
    // 11-12: 최초 공고(게시일) → 정정마다 한 차수, 마지막 정정이 현재 차수
    const corrections = n.corrections ?? []
    return [{ order: '000', date: n.posted }, ...corrections.map(c => ({ order: c.order, date: c.date }))].map((v, i) => ({
      versionId: demoVersionId(n, i), revisionNo: i + 1, order: v.order, title: n.title, publishedAt: null, finalizedAt: `${v.date}T09:00:00+09:00`, current: i === corrections.length,
    })).reverse()
  }
  if (method === 'GET' && (m = path.match(/^\/notices\/([^/]+)\/changes$/))) {
    const n = demoNoticeOf(decodeURIComponent(m[1]))
    if (!n) return undefined
    return (n.corrections ?? []).map((c, i) => ({
      fromVersionId: demoVersionId(n, i), toVersionId: demoVersionId(n, i + 1), fromOrder: i === 0 ? '000' : n.corrections![i - 1].order, toOrder: c.order, finalizedAt: `${c.date}T09:00:00+09:00`,
      fields: c.changes.map((change, j) => ({ itemId: `${n.id}-c${i}-${j}`, label: change.field, before: change.before, after: change.after })),
    }))
  }
  // 분석 결과 · 요청 · 작업 상태 · 변경 이력
  if (method === 'GET' && (m = path.match(/^\/companies\/[^/]+\/notices\/([^/]+)\/analysis$/))) { const n = demoNoticeOf(decodeURIComponent(m[1])); return n ? analysisOf(n) : undefined }
  if (method === 'GET' && /^\/companies\/[^/]+\/notices\/[^/]+\/analysis\/changes$/.test(path)) return { items: [], nextCursor: null, hasNext: false }
  if (method === 'POST' && (m = path.match(/^\/companies\/[^/]+\/notices\/([^/]+)\/analysis-jobs$/))) {
    const n = demoNoticeOf(decodeURIComponent(m[1]))
    if (!n) return undefined
    demoAnalysis.request(n, source(), () => store()?.markJudged([n.id]))
    return { analysisJobId: `job-${n.id}`, jobStatus: 'QUEUED', dataBasis: 'COMPANY_SHARED' }
  }
  if (method === 'GET' && (m = path.match(/^\/companies\/[^/]+\/analysis-jobs\/job-([^/]+)$/))) {
    const n = demoNoticeOf(decodeURIComponent(m[1]))
    if (!n) return undefined
    const job = demoAnalysis.state(n, source()).job
    return { analysisJobId: `job-${n.id}`, jobStatus: job === 'NOT_REQUESTED' ? 'SUCCEEDED' : job, trigger: 'MANUAL', dataBasis: 'COMPANY_SHARED', affectedNoticeCount: 1, completedNoticeCount: job === 'QUEUED' || job === 'PROCESSING' ? 0 : 1, error: null }
  }
  if (method === 'POST' && /^\/companies\/[^/]+\/notice-analysis-summaries\/batch$/.test(path)) {
    const src = source()
    return ((body.noticeIds ?? []) as string[]).flatMap(noticeId => {
      const notice = demoNoticeOf(noticeId)
      return notice ? [{ ...demoAnalysisSummary(notice, src), noticeId }] : []
    })
  }
  // 팀 메모: 예시 저장소의 메모(순서가 곧 ID)
  if ((m = path.match(/^\/companies\/[^/]+\/notices\/([^/]+)\/memos(?:\/(\d+))?$/))) {
    const noticeId = decodeURIComponent(m[1])
    const index = m[2] === undefined ? null : Number(m[2])
    if (method === 'GET') return memoList(noticeId)
    if (method === 'POST') { s?.addMemo(noticeId, String(body.body ?? '')); return { ...memoList(noticeId).at(-1), body: String(body.body ?? '') } }
    if (method === 'PATCH' && index !== null) { s?.editMemo(noticeId, index, String(body.body ?? '')); return memoList(noticeId)[index] }
    if (method === 'DELETE' && index !== null) { s?.removeMemo(noticeId, index); return null }
  }
  // 읽음 상태: 예시 저장소의 본 공고
  if (method === 'GET' && (m = path.match(/^\/notices\/([^/]+)\/read-state$/))) {
    const id = decodeURIComponent(m[1])
    return { noticeId: id, companyId: null, latestRevisionNo: 1, lastSeenRevisionNo: s?.seen.includes(id) ? 1 : null, lastOpenedAt: null, unread: !s?.seen.includes(id) } satisfies ReadState
  }
  if (method === 'POST' && (m = path.match(/^\/notices\/([^/]+)\/views$/))) { s?.markSeen(decodeURIComponent(m[1])); return null }
  return undefined
}

/** 시연 차수 id: 마지막 차수는 공고 상세의 currentVersionId와 같게 */
function demoVersionId(n: { id: string; order?: string; corrections?: unknown[] }, index: number) {
  return index === (n.corrections?.length ?? 0) ? `${n.id}-v${n.order || '0'}` : `${n.id}-v-prev${index}`
}

/** 시연 첨부 형식: 공고문 · 규격서는 PDF, 요청서 · 지시서는 한글(HWP), 평가표는 엑셀, 서식 묶음은 ZIP(실제 나라장터에서 흔한 조합) */
function demoMimeType(name: string) {
  if (name.includes('평가표')) return 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'
  if (name.includes('서식')) return 'application/zip'
  if (name.includes('요청서') || name.includes('지시서')) return 'application/x-hwp'
  return 'application/pdf'
}

/** 시연 첨부 크기: 예시 데이터의 쪽수 · 종수로 그럴듯한 바이트 수를 만든다(시연 전용) */
function demoByteSize(size: string) {
  const count = Number(size.match(/\d+/)?.[0] ?? 1)
  return size.includes('종') ? count * 96 * 1024 : count * 184 * 1024
}

/** 시연 첨부 미리보기: 서버의 '파일 보기'가 주는 PNG 자리에, 파일 이름 · 공고명 · 주요 내용을 적은 한 장짜리 그림 */
async function demoAttachmentImage(title: string, name: string, points: readonly string[]): Promise<Blob | undefined> {
  const canvas = document.createElement('canvas')
  canvas.width = 1240; canvas.height = 1754
  const ctx = canvas.getContext('2d')
  if (!ctx) return undefined
  const font = (size: number, weight = 400) => `${weight} ${size}px Pretendard, 'Noto Sans KR', sans-serif`
  ctx.fillStyle = '#fff'; ctx.fillRect(0, 0, canvas.width, canvas.height)
  ctx.fillStyle = '#6d6d71'; ctx.font = font(30); ctx.fillText(title, 120, 180)
  ctx.fillStyle = '#111'; ctx.font = font(64, 700); ctx.fillText(name, 120, 290)
  ctx.fillStyle = '#d9d9dc'; ctx.fillRect(120, 340, 1000, 2)
  ctx.fillStyle = '#111'; ctx.font = font(34)
  points.forEach((point, i) => ctx.fillText(`${i + 1}. ${point}`, 120, 440 + i * 70))
  ctx.fillStyle = '#ededef'
  for (let i = 0; i < 14; i++) ctx.fillRect(120, 700 + i * 60, i % 4 === 3 ? 620 : 1000, 18)
  ctx.fillStyle = '#9c9ca0'; ctx.font = font(26); ctx.fillText('시연용 미리보기 · 실제 공고 파일이 아닙니다', 120, 1640)
  return new Promise(resolve => canvas.toBlob(blob => resolve(blob ?? undefined), 'image/png'))
}
