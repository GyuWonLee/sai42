import { useState } from 'react'
import { Code2, X } from 'lucide-react'
import { devScene } from '../store'

// 묶음 이름 줄(href 없음) 아래에 그 묶음의 시나리오. API v3 상태(가입 실패 · 분석 상태 · 확인 요청)를 바로 열어 본다
const SCENARIOS: [string, string?][] = [
  ['가입'],
  ['처음 가입', '/signup?dev=first-visit'],
  ['사업자 · 휴업', '/signup?dev=first-visit&lookup=suspended'],
  ['사업자 · 폐업', '/signup?dev=first-visit&lookup=closed'],
  ['사업자 · 국세청 미등록', '/signup?dev=first-visit&lookup=empty'],
  ['사업자 · 국세청 조회 오류', '/signup?dev=first-visit&lookup=error'],
  ['사업자 · 조회 지연', '/signup?dev=first-visit&lookup=slow'],
  ['이미 가입된 이메일', '/signup?dev=first-visit&signup=taken'],
  ['인증 코드 빨리 만료(30초)', '/signup?dev=first-visit&signup=fast-expiry'],
  ['자동 로그인 실패', '/signup?dev=first-visit&signup=autologin-fail'],
  ['확인 요청 (정민수 · 관리자 후보로 로그인)'],
  ['운영자 재제출 요청', '/verify?verify=resubmit'],
  ['반려', '/verify?verify=rejected'],
  ['기한 만료', '/verify?verify=expired'],
  ['다른 직원이 관리자로 확정', '/verify?verify=superseded'],
  ['가입 요청 (박지훈 · 승인 대기로 로그인)'],
  ['가입 요청 반려', '/verify?verify=join-rejected'],
  ['맞춤 공고가 빈 이유 (analysisState)'],
  ['회사 정보 모으는 중 (20초 뒤 목록이 나옴)', '/home?reco=collecting'],
  ['관심 분야 없음', '/home?reco=no-interest'],
  ['추천 준비 중 (20초 뒤 목록이 나옴)', '/home?reco=preparing'],
  ['회사 정보가 모자라 판정 못 함 · 판정에 필요한 정보', '/home?reco=needs-info'],
  ['맞는 공고 없음 · 판정에 필요한 정보', '/home?reco=none'],
  ['분석 상태'],
  ['분석 실패 (홈 성남시 공고)', '/home?dev=recommendations&analysis=failed:n1'],
  ['분석 실패 · 다시 시도 불가', '/notices/n2?analysis=failed-fixed'],
  ['분석 실패 · 다시 시도 여부 모름', '/notices/n2?analysis=failed-unknown'],
  ['다시 분석 실패 · 기존 결과 유효', '/notices/n2?analysis=failed-current'],
  ['참가 조건 0건 · 확인 끝남 (충족)', '/notices/n17'],
  ['원문을 열 수 없는 공고 ([원문 보기] 없음)', '/notices/n16?source=none'],
  ['참가 조건 · 핵심 과업 0건 (수원시)', '/notices/n16'],
  ['다시 분석 중', '/notices/n2?analysis=pending'],
  ['다시 분석 중 · 공고 내용이 바뀜 (채택 변경)', '/notices/n2?analysis=notice-changed'],
  ['공고 정리 중 (분류 미준비)', '/notices/n2?analysis=preparing'],
  ['판정 확인 중 (사람 검토 대기)', '/notices/n2?analysis=reviewing'],
  ['판정 확인 중 · 이전 결과 있음', '/notices/n2?analysis=reviewing-previous'],
  ['회사 정보가 없어 판정 멈춤 (pendingEligibility)', '/notices/n2?analysis=stopped'],
  ['재분석 전달 대기', '/notices/n2?analysis=waiting'],
  ['결과 무효 (회사 자료 변경 · 정보 보완)', '/notices/n2?analysis=invalid'],
  ['공고문을 읽을 수 없음 (차단)', '/notices/n2?analysis=blocked'],
  ['분석 전', '/notices/n2?analysis=none'],
  ['취소 공고 (부산항)', '/notices/n11'],
  ['마감 미확정 공고 (국가기록원)', '/notices/n15'],
  ['볼 수 없는 근거 · 사용 금지 (국가기록원 실적 조건)', '/notices/n15?tab=quals#notice-details'],
  ['근거 조회 실패 (서울특별시 · 모든 근거)', '/notices/n2?evidence=failed&tab=quals#notice-details'],
  ['정정 공고 (성남시 001차)', '/notices/n1'],
  ['정정 공고 확인 중 (확정 전 · 결과 유지)', '/notices/n2?correction=pending'],
  ['공고 · 준비'],
  ['추천', '/home?dev=recommendations'],
  ['관심 분야 좁음 → 분야 추가 제안', '/home?dev=narrow-interests'],
  ['먼저 볼 공고 없음 → 그 자리에 할 일 띠', '/home?dev=no-featured'],
  ['실적 1건 · 지역 자격 미충족', '/notices/n4?dev=evidence-one'],
  ['실적 2건 → 참여 준비', '/notices/n1?dev=evidence-two'],
  ['실적 0건 · 회사소개서만 있음', '/notices/n10?dev=evidence-missing'],
  ['공동수급 실적 · 핵심 과업 미확인', '/notices/n9?dev=evidence-joint'],
  ['실적 인정 범위 → 기관 문의', '/notices/n8?dev=agency-review'],
  ['질문 → 답변 → 자격 갱신', '/notices/n6?dev=review'],
  ['자료 → 공고 준비 메모', '/documents?dev=documents&notice=n6'],
  ['준비 → 접수 기록', '/prepare?dev=preparation&notice=n5'],
  ['운영자 로그인 (sample-625e7e65@example.invalid · 비밀번호 sai42-demo)', '/login?switch'],
]
export default function DevBar() {
  const [open, setOpen] = useState(false)
  return <aside className="dev-tools z-40 text-[12px]" aria-label="개발 시나리오">
    <button type="button" aria-label="개발 검토" title="개발 검토" aria-expanded={open} onClick={() => setOpen(!open)} className="dev-tools-trigger ml-auto flex min-h-9 items-center gap-1.5 rounded-full border border-line bg-white px-3 text-muted shadow-sm"><Code2 className="size-4" /><span>개발 검토</span>{open && <X className="dev-tools-close size-3" />}</button>
    {open && <div className="dev-tools-panel mt-2 max-h-[75svh] w-72 overflow-auto rounded-xl border border-line bg-white p-4 shadow-xl">
      <p className="mb-3 font-semibold text-ink">로컬 검토 · 예시 공고/기업 자료</p>
      <nav className="grid gap-1">{SCENARIOS.map(([label, href]) => href
        ? <a key={label} href={href} className="rounded px-3 py-2 text-muted hover:bg-indigo-soft hover:text-indigo">{label}</a>
        : <p key={label} className="mt-2 px-3 pt-2 text-[11px] font-semibold text-faint first:mt-0 first:pt-0">{label}</p>)}</nav>
      <a href="/?dev=off" className="mt-2 block px-3 py-2 text-muted underline">일반 작업으로 돌아가기</a>
      <p className="mt-3 border-t border-line pt-3 leading-relaxed text-muted">시나리오별로 답변·문서가 분리됩니다. API·인증·AI는 서버 연결 전입니다.</p>
      {devScene && <button type="button" onClick={() => { localStorage.removeItem(`sai42-wireframe2.review.${devScene}`); location.reload() }} className="mt-3 w-full rounded border border-line px-3 py-2 text-indigo">이 시나리오 답변·선택 초기화</button>}
    </div>}
  </aside>
}
