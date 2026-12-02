import { useEffect, useRef, useState } from 'react'
import { useSearchParams } from 'react-router'
import { useStore } from '../../../app/store'
import { companyIdOf } from '../../../shared/api/companyScope'
import { useAccess } from '../../auth/components/CompanyAccess'
import { showVerifyPrompt } from '../../auth/lib/verificationPrompt'
import { ApiError } from '../../../shared/api/httpClient'
import { showToast } from '../../../shared/ui/Toast'
import type { NoticeApiDetail } from '../api/noticeApi'
import { isJobDone, noticeAnalysisApi, type AnalysisChangeEvent, type AnalysisJobStatus, type NoticeAnalysisDetail } from '../api/noticeAnalysisApi'
import { noticeAnalysisTarget } from '../lib/noticeAnalysisState'

/** 요청한 작업은 짧게, 서버가 알려 준 진행 중 상태는 길게 다시 본다 */
const JOB_POLL_MS = 3_000
const DETAIL_POLL_MS = 10_000

const REQUEST_ERROR: Record<string, string> = {
  STATE_CONFLICT: '지금은 이 공고를 분석할 수 없습니다. 공고가 취소됐거나 아직 정리 중입니다.',
  AFFILIATION_VERIFICATION_REQUIRED: '회사 확인을 마치면 분석할 수 있습니다.',
  COMPANY_ACCESS_DENIED: '가입 승인 후 분석할 수 있습니다.',
}

/** One analysis request shared by the overview and review cards. Fixtures never fall back into live data. */
export function useNoticeAnalysis(notice: NoticeApiDetail, preview: boolean, example: NoticeAnalysisDetail | null) {
  const { user } = useStore()
  const { status, locked, note } = useAccess()
  const companyId = !preview && (status === 'verified' || status === 'candidate') ? companyIdOf(user) : null
  const [params, setParams] = useSearchParams()
  const selected = params.get('unit') ?? ''
  function setSelected(id: string) {
    setParams(current => {
      const next = new URLSearchParams(current)
      if (id) next.set('unit', id)
      else next.delete('unit')
      return next
    }, { replace: true, preventScrollReset: true })
  }
  const [attempt, retry] = useState(0)
  const pendingRequest = useRef<AbortController | null>(null)
  const [submittingKey, setSubmittingKey] = useState<string | null>(null)
  const [result, setResult] = useState<{ key: string; data: NoticeAnalysisDetail | null; error: Error | null } | null>(null)
  const [job, setJob] = useState<{ key: string; id: string; status: AnalysisJobStatus } | null>(null)
  const [changes, setChanges] = useState<{ key: string; items: AnalysisChangeEvent[] } | null>(null)
  const target = noticeAnalysisTarget(notice, selected)
  const targetId = target?.noticeId
  const key = [companyId, targetId, target?.versionId].join(':')
  useEffect(() => {
    setSubmittingKey(null)
    return () => { pendingRequest.current?.abort(); pendingRequest.current = null }
  }, [key])
  useEffect(() => {
    if (!companyId || !targetId) return
    const controller = new AbortController()
    // 같은 공고를 다시 부를 때(작업 끝 · 진행 중 다시 보기)는 지난 결과를 둔 채로 바꾼다
    setResult(previous => previous?.key === key ? previous : null)
    noticeAnalysisApi.detail(companyId, targetId, controller.signal).then(data => {
      if (!data) throw new Error('분석 결과를 불러오지 못했습니다.')
      if (!controller.signal.aborted) {
        setResult({ key, data, error: null })
        setJob(previous => previous?.key === key && isJobDone(previous.status) ? null : previous)
      }
    }).catch(error => {
      if (!controller.signal.aborted) setResult({ key, data: null, error: error instanceof Error ? error : new Error('분석 상태 확인 필요') })
    })
    return () => controller.abort()
  }, [companyId, targetId, key, attempt])
  // 8.3 판정 변경 이력: 회사 연결 사용자만(후보는 403이라 부르지 않는다). 못 받아도 화면은 그대로
  const connected = status === 'verified'
  useEffect(() => {
    if (!companyId || !targetId || !connected) return
    const controller = new AbortController()
    noticeAnalysisApi.changes(companyId, targetId, controller.signal)
      .then(items => { if (!controller.signal.aborted) setChanges({ key, items }) })
      .catch(() => { /* 이력은 보조 정보 */ })
    return () => controller.abort()
  }, [companyId, targetId, key, connected, attempt])
  const current = result?.key === key ? result : null
  const activeJob = job?.key === key && !isJobDone(job.status) ? job : null
  // 8.5 요청한 작업 상태: 끝나면 상세를 다시 부른다
  useEffect(() => {
    if (!companyId || !activeJob) return
    const controller = new AbortController()
    const timer = window.setTimeout(() => {
      noticeAnalysisApi.job(companyId, activeJob.id, controller.signal).then(next => {
        if (controller.signal.aborted) return
        setJob(previous => previous && previous.id === activeJob.id ? { ...previous, status: next.jobStatus } : previous)
        if (isJobDone(next.jobStatus)) retry(value => value + 1)
      }).catch(() => {
        if (controller.signal.aborted) return
        // 작업을 못 찾으면 상세 상태로 돌아간다
        setJob(null); retry(value => value + 1)
      })
    }, JOB_POLL_MS)
    return () => { window.clearTimeout(timer); controller.abort() }
  }, [companyId, activeJob])
  // 요청하지 않았어도 서버가 진행 중이라고 하면(자동 재분석 등) 상세를 다시 본다
  const serverRunning = !activeJob && (current?.data?.jobStatus === 'QUEUED' || current?.data?.jobStatus === 'PROCESSING')
  useEffect(() => {
    if (!serverRunning) return
    const timer = window.setTimeout(() => retry(value => value + 1), DETAIL_POLL_MS)
    return () => window.clearTimeout(timer)
  }, [serverRunning, current])
  const data = preview ? example : current?.data ?? null
  const analysis = data && activeJob ? { ...data, jobStatus: activeJob.status } : data
  const submitting = submittingKey === key
  const unitCancelled = notice.applicationUnits.some(unit => unit.applicationUnitId === targetId && unit.cancelled)
  // 8.4 분석 요청. 관리자 후보는 회사 확인 안내, 승인 대기는 막는다(서버도 403)
  const canRequest = !!companyId && !!targetId && !!analysis && notice.status !== 'CANCELLED' && !unitCancelled
    && job?.key !== key && isJobDone(analysis.jobStatus)
    && (analysis.jobStatus === 'FAILED' ? connected && analysis.analysisRequestable === true : (!locked || status === 'candidate') && analysis.analysisRequestable !== false)
  const request = () => {
    if (!canRequest || !companyId || !targetId || pendingRequest.current) return
    if (status === 'candidate') return showVerifyPrompt('분석하기')
    const controller = new AbortController()
    pendingRequest.current = controller
    setSubmittingKey(key)
    noticeAnalysisApi.request(companyId, targetId, controller.signal).then(accepted => {
      if (controller.signal.aborted) return
      setJob({ key, id: accepted.analysisJobId, status: accepted.jobStatus })
      if (isJobDone(accepted.jobStatus)) retry(value => value + 1)
    }).catch(error => {
      if (controller.signal.aborted) return
      showToast(error instanceof ApiError && Object.hasOwn(REQUEST_ERROR, error.code) ? REQUEST_ERROR[error.code] : '분석을 요청하지 못했습니다. 잠시 후 다시 시도해 주세요.')
    }).finally(() => {
      if (pendingRequest.current === controller) { pendingRequest.current = null; setSubmittingKey(null) }
    })
  }
  return {
    analysis, selected, setSelected,
    available: preview ? !!example : !!companyId,
    loading: !!companyId && !!target && !current,
    error: current?.error ?? null,
    stale: !!analysis?.noticeVersionId && analysis.noticeVersionId !== target?.versionId,
    retry: () => retry(value => value + 1),
    /** 요청한 작업이 진행 중이면 그 상태(상세 응답보다 먼저 바뀐다) */
    changes: preview ? [] : changes?.key === key ? changes.items : [],
    canRequest, request, submitting,
    /** 누를 수 없는 이유(승인 대기 · 조회 전용) */
    lockedNote: notice.status === 'CANCELLED' ? '취소된 공고는 분석하지 않습니다.' : locked && status !== 'candidate' ? note : '',
  }
}
