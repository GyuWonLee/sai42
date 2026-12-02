import { useEffect, useState } from 'react'
import { useStore } from '../../../app/store'
import { loadProfile, type ProfileView } from '../../company/api/profileApi'
import { won } from '../../notices/lib/noticeFormat'
import { processingOf, type WorkspaceDocument } from '../lib/documents'

/** 자료가 회사 정보에 넣은 항목 하나. detail은 '발주처 · 금액'처럼 펼친 목록에 함께 쓰는 말, to는 그 항목이 있는 회사 정보 탭 */
export type AppliedItem = { key: string; title: string; year?: string; detail?: string; to: string }
/** 자료 하나가 지금 회사 정보에 남긴 항목들. edited는 이 자료에서 왔지만 회원이 회사 정보에서 고친 항목 수 */
export type Applied = { word: string; items: AppliedItem[]; edited: number }

const WORD: Partial<Record<WorkspaceDocument['kind'], string>> = { PROJECT_EVIDENCE: '실적', CERTIFICATE: '인증' }
const TAB: Partial<Record<WorkspaceDocument['kind'], string>> = { PROJECT_EVIDENCE: '/company?tab=records', CERTIFICATE: '/company?tab=procurement' }
const yearOf = (date?: string | null) => date?.match(/\d{4}/)?.[0]
/** 유효기간은 회사 정보와 같은 말로: '2027-03-31' → '2027년 3월 31일까지'(날짜가 아니면 그대로) */
const untilText = (raw: string) => { const m = raw.match(/(\d{4})[-.]\s?(\d{1,2})[-.]\s?(\d{1,2})/); return m ? `${m[1]}년 ${Number(m[2])}월 ${Number(m[3])}일까지` : `유효기간 ${raw}` }
const amountText = (raw?: string) => { const digits = raw?.replace(/\D/g, ''); return digits ? won(Number(digits)) : undefined }

/** 회사 정보(6.9)에서 항목 번호로 찾는 자세한 값: 실적은 연도 · 발주처 · 금액. 인증은 이름만 */
function profileDetails(profile: ProfileView) {
  const map = new Map<string, Omit<AppliedItem, 'key' | 'to'>>()
  for (const record of [...profile.performance.procurement, ...profile.performance.rnd, ...profile.performance.other]) {
    const detail = { title: record.title, year: yearOf(record.endDate ?? record.startDate), detail: [record.agencyName, record.amount ? won(record.amount) : null].filter(Boolean).join(' · ') || undefined }
    map.set(record.recordId, detail)
    if (record.memberItem) map.set(record.memberItem.itemId, detail)
  }
  return map
}

/**
 * 자료함 오른쪽 칸 · 펼친 목록: 확인을 마친(CONFIRMED) 자료가 회사 정보에 넣은 항목.
 * 서버 자료는 목록 응답의 appliedItems(이 문서에서 확인해 지금 회사 정보에 남아 있는 항목)와 editedItemCount를 쓴다(11-12: 예전엔 문서마다 삭제 영향 API를 불렀다).
 * 연도 · 발주처 · 금액은 회사 정보(6.9 performance)에서 항목 번호로 찾는다. 이 브라우저의 자료(시연)는 반영 · 수정한 읽은 값에서 꺼낸다
 */
export function useAppliedItems(files: WorkspaceDocument[]) {
  const { user } = useStore()
  const [details, setDetails] = useState<Map<string, Omit<AppliedItem, 'key' | 'to'>>>(new Map())
  // 넣은 항목이 있는 서버 자료가 있을 때만 회사 정보를 한 번 불러 자세한 값을 찾는다(항목이 바뀌면 다시)
  const signature = files.filter(file => processingOf(file)?.status === 'CONFIRMED').flatMap(file => file.remote?.appliedItems?.map(item => item.itemId) ?? []).join('|')
  useEffect(() => {
    if (!signature || !user?.companyId) return
    let active = true
    loadProfile(user).then(profile => { if (active) setDetails(profileDetails(profile)) }).catch(() => { /* 자세한 값 없이 이름만 */ })
    return () => { active = false }
  }, [signature, user?.companyId]) // eslint-disable-line react-hooks/exhaustive-deps
  return (file: WorkspaceDocument): Applied | undefined => {
    if (processingOf(file)?.status !== 'CONFIRMED') return undefined
    const word = WORD[file.kind] ?? '값'
    const to = TAB[file.kind] ?? '/company'
    if (file.remote) {
      const items = file.remote.appliedItems ?? []
      return { word, edited: file.remote.editedItemCount ?? 0, items: items.map(item => ({ key: item.itemId, to, title: item.label ?? '이름 없는 항목', ...details.get(item.itemId) })) }
    }
    const values = file.extraction?.values ?? []
    const pick = (...labels: string[]) => { const v = values.find(x => labels.includes(x.label) && x.decision !== 'reject'); return v && (v.decision === 'correct' ? v.corrected ?? v.value : v.value) }
    const title = pick('사업명', '인증명', '등록 분야')
    if (!title) return { word, items: [], edited: 0 }
    const period = pick('수행 기간')
    return { word, edited: 0, items: [{ key: file.id, to, title, year: period?.match(/\d{4}(?=[-.]\d)/g)?.at(-1), detail: [pick('발주처'), amountText(pick('계약금액'))].filter(Boolean).join(' · ') || (pick('유효기간') ? untilText(pick('유효기간')!) : undefined) }] }
  }
}
