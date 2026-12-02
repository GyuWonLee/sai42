import { useAssistantPage } from '../../chat/components/Assistant'
import { Link } from '../../../shared/motion/NavigationMotion'
import PageHeader from '../../../shared/ui/PageHeader'
import { StatusBadge } from '../../notices/components/NoticeStatus'
import { qualificationLabel, STATUS_ORDER } from '../../notices/lib/noticeFormat'
import { GROUP_LABEL, type RecommendationGroup } from '../../notices/lib/recommendations'
import type { QualState, Status } from '../../notices/data/notices'

/*
 * 사용 안내: 처음 쓰는 순서 → 맞춤 공고의 추천 기준 → 판정의 뜻(서비스 용어집의 참여 자격 상태) → 내 상태에 따라 할 수 있는 일 → 자주 헷갈리는 것.
 * 11-12: 카드 격자 · 번호 동그라미 · 아이콘 타일을 없애고 가는 선으로 나눈 줄 목록으로(흔한 안내 화면처럼 보여서).
 * 11-12: 기능 이름 대신 자주 헷갈리는 것은 Q · A 형식으로(질문만 ‘~나요?’, 답은 ~합니다체. ‘~습니까?’는 번역체라 쓰지 않는다 · 사용자 결정), 답은 첫 문장에서 끝낸다. 표시에는 뜻과 함께 다음에 할 일을 적는다.
 * 내용을 바꾸면 실제 화면 동작 · 단추 이름과 맞는지 함께 확인한다
 */

// 11-11: 화면이 하나라 안내도 하나(시연 · 서버 같은 문구)
const STEPS: { body: string; to: string; action: string }[] = [
  { body: '홈에서 우리 회사에 맞는 공고를 봅니다.', to: '/home', action: '홈으로' },
  { body: '공고를 눌러 참여 자격과 일정, 원문을 확인합니다.', to: '/notices', action: '공고 찾기' },
  { body: '참여할 공고는 준비를 시작하고, 다시 볼 공고는 저장합니다.', to: '/prepare', action: '참여 준비로' },
  { body: '제출 항목을 원문과 대조하며 하나씩 준비합니다.', to: '/prepare', action: '준비 항목 확인' },
]

const HOME_GROUPS: { group: RecommendationGroup; desc: string }[] = [
  { group: 'PRIORITY_REVIEW', desc: '참여 자격을 갖췄고, 과업도 우리 회사의 경험과 잘 맞습니다.' },
  { group: 'FIT_REVIEW', desc: '참여 자격은 갖췄습니다. 공고의 과업과 우리 회사의 실적을 비교해 보세요.' },
  { group: 'CHECK_BEFORE_REVIEW', desc: '과업은 잘 맞습니다. 공고 상세에서 아직 확인되지 않은 참여 조건을 살펴보세요.' },
  { group: 'ENRICHMENT_REQUIRED', desc: '자격이나 과업을 판단할 정보가 부족합니다. 회사 정보의 ‘전체 질문’에서 빠진 항목을 확인하세요.' },
]

// 뜻 + 다음에 할 일. 배지 이름은 실제 화면과 같은 부품(StatusBadge)에서 온다
const STATUS_GUIDE: Record<Status, { desc: string; next: string }> = {
  active: { desc: '참여 자격을 갖췄고 유사 실적도 확인했습니다.', next: '참여하려면 준비를 시작합니다.' },
  conditional: { desc: '참여 자격은 갖췄지만, 과업과 관련된 실적을 확인할 자료가 부족합니다.', next: '회사 정보에 관련 실적을 추가해 주세요.' },
  check: { desc: '회사 정보나 발주기관에 확인해야 하는 조건이 있습니다. 참여할 수 없다는 뜻은 아닙니다.', next: '공고 상세에서 어떤 조건인지 확인합니다.' },
  no: { desc: '참여를 제한하는 조건이 근거와 함께 확인됐습니다.', next: '공고 상세에서 해당 조건을 볼 수 있습니다.' },
}

const QUAL_DESC: [QualState, string, string, string?][] = [
  ['충족', 'text-teal', '조건을 갖췄습니다.'],
  ['정보 부족', 'text-amber', '회사 정보가 없어 판단하지 못했습니다.', '알려 주시면 바로 다시 확인합니다.'],
  ['확인 필요', 'text-amber', '조건의 뜻이나 적용 범위가 분명하지 않습니다.', '공고 원문에서 직접 확인해 주세요.'],
  ['미충족', 'text-hot', '근거가 확인되어 이 조건으로는 참여할 수 없습니다.'],
]

// 내 상태에 따라 할 수 있는 일: 막는 기준은 auth/components/CompanyAccess.tsx · auth/lib/verification.ts와 같아야 한다
const ACCESS: { name: string; desc: string; next?: string }[] = [
  { name: '관리자', desc: '모든 기능을 씁니다. 팀원 가입 승인과 내보내기, 관리자 넘기기도 합니다.' },
  { name: '팀원', desc: '관리자와 같은 화면을 씁니다. 팀원 관리만 하지 않습니다.' },
  { name: '관리자 후보', desc: '공개 자료로 만든 맞춤 공고와 전체 공고, 회사 정보를 볼 수 있습니다.', next: '입력과 저장, 참여 준비는 운영자가 회사 소속을 확인한 뒤에 쓸 수 있습니다.' },
  { name: '가입 승인 대기', desc: '전체 공고만 볼 수 있습니다.', next: '회사 관리자가 가입을 승인하면 나머지 화면을 쓸 수 있습니다.' },
  { name: '회사 연결 없음', desc: '전체 공고만 볼 수 있습니다.', next: '회사에 다시 가입을 요청해 승인받으면 나머지 화면을 쓸 수 있습니다.' },
]

// 궁금해할 만한 순서(판정이 왜 이런지 → 준비하다 막히는 것 → 세부 동작). 가입 · 권한은 위 표가 말하므로 여기 넣지 않는다. 주제로 묶지 않는다(11-12 사용자 결정)
// 답은 실제 화면 문구 · 동작에서 가져온다. 화면이 바뀌면 여기도 함께 고친다
const FAQ: { q: string; a: string }[] = [
  { q: '판정이 안 나온 공고는 어떻게 하나요?', a: '아직 분석하지 않았거나, 분석 중이거나, 분석에 실패했거나, 회사 정보가 모자란 공고입니다. 공고 상세에 어느 경우인지 나옵니다. 회사 정보가 모자라다고 나오면 회사 정보의 ‘전체 질문’에 답하고, ‘분석하기’ 단추가 보이면 눌러 분석을 요청합니다.' },
  { q: '전체 공고에는 왜 판정이 없나요?', a: '전체 공고는 미리 분석하지 않습니다. 공고 상세에서 ‘분석하기’를 누르면 그 공고를 분석합니다.' },
  { q: '회사 정보를 고치면 판정도 바뀌나요?', a: '바뀝니다. 고친 정보와 관련된 공고를 다시 분석하며, 끝날 때까지는 이전 결과가 보입니다.' },
  { q: '준비 완료로 바꾸면 접수까지 되나요?', a: '접수까지 된 것은 아닙니다. 준비가 끝났다는 표시이며, 실제 접수는 따로 하셔야 합니다.' },
  { q: '저장을 해제하면 준비한 것도 없어지나요?', a: '준비는 그대로 남습니다. 준비를 중단해도 항목은 보관되며, 취소된 공고가 아니라면 다시 시작할 수 있습니다.' },
  { q: '공고가 정정되면 어떻게 되나요?', a: '정정 내용이 확정되면 자동으로 다시 검토하며, 그 전까지는 정정 전 기준 결과가 보입니다. 준비 중이던 항목 가운데 재확인이 필요한 것은 따로 표시되니, 원문을 다시 확인한 뒤 준비 상태를 선택합니다.' },
  { q: '관심 없는 공고를 홈에서 빼려면 어떻게 하나요?', a: '공고 상세에서 ‘추천에서 숨기기’를 누릅니다. 홈 추천에서만 빠지고 저장과 준비는 그대로입니다. 숨긴 공고는 회사 정보의 ‘숨긴 공고’ 탭에 모이며, 같은 단추로 다시 보이게 할 수 있습니다.' },
  { q: '자료함에 올린 자료는 어디에 쓰이나요?', a: '자료에서 읽은 값 가운데 맞는 것만 골라 회사 정보에 넣을 수 있고, 넣으면 관련 공고를 다시 분석합니다. 참여 준비에서는 제출 항목에 연결해 씁니다.' },
  { q: '자료를 연결했는데 왜 준비됨으로 안 바뀌나요?', a: '자료 연결과 준비 체크는 따로입니다. 자료는 추천된 보관 자료에서 고르거나 직접 고를 수 있고, 준비 상태는 직접 선택합니다.' },
  { q: '‘필수 여부 확인 필요’ 항목은 꼭 준비해야 하나요?', a: '원문에서 직접 확인해 주세요. 이 항목은 필수 개수에 넣지 않았습니다. 그 밖의 항목은 필수, 선택, 조건부 필수, 조건부 선택으로 나누어 표시합니다.' },
  { q: '신청 단위가 여러 개인 공고는 어떻게 준비하나요?', a: '준비를 시작할 때 준비할 단위를 고릅니다.' },
  { q: '항목 담당자는 어떻게 정하나요?', a: '항목의 ‘내가 담당’을 누르면 본인이 담당자가 됩니다. ‘담당 해제’로 없앨 수 있습니다.' },
  { q: '회사 정보에 우리 회사 것이 아닌 항목이 있으면 어떻게 하나요?', a: '그 항목을 판정 근거에서 뺄 수 있습니다. 한 번 빼면 다시 넣을 수 없습니다.' },
  { q: '참여 준비 메뉴 옆 숫자는 뭔가요?', a: '지금 회사에서 준비 중인 건수입니다. 완료하거나 중단한 것은 세지 않으며, 같은 공고라도 신청 단위가 다르면 따로 셉니다.' },
]

// 글자 링크: 화살표 · 밑줄 없이 남색 글자만
const LINK = 'shrink-0 text-[14px] font-semibold text-indigo hover:underline'
const LEGEND_ROW = 'grid gap-x-4 gap-y-1.5 border-t border-line py-3.5 sm:grid-cols-[188px_minmax(0,1fr)] sm:items-baseline'

function Meaning({ desc, next }: { desc: string; next?: string }) {
  return (
    <dd className="text-[14px] leading-relaxed">
      <p className="text-muted">{desc}</p>
      {next && <p className="mt-0.5 font-medium text-ink">{next}</p>}
    </dd>
  )
}

export default function Guide() {
  useAssistantPage({ key: 'guide', label: '사용 안내', suggestions: ['자격 확인 필요는 왜 생깁니까?', '할 일에 답하면 무엇이 달라집니까?'] })
  return (
    <div className="workspace-page mx-auto max-w-6xl px-5 pb-32 pt-10 sm:px-8">
      <PageHeader name="사용 안내" />

      {/* 읽는 글이라 줄이 너무 길어지지 않게 폭을 줄인다(왼쪽 끝은 다른 화면과 같은 선) */}
      <div className="max-w-[760px]">
        <section className="mt-8">
          <h2 className="section-title">처음이라면 이 순서로</h2>
          <ol className="mt-3 border-b border-line">
            {STEPS.map((s, i) => (
              <li key={s.body} className="flex items-baseline gap-4 border-t border-line py-3.5">
                <span className="w-4 shrink-0 text-[15px] font-bold tabular-nums text-faint">{i + 1}</span>
                <p className="min-w-0 flex-1 text-[15px] leading-relaxed">{s.body}</p>
                <Link to={s.to} className={LINK}>{s.action}</Link>
              </li>
            ))}
          </ol>
        </section>

        <section className="mt-12">
          <h2 className="section-title">맞춤 공고의 추천 기준</h2>
          <dl className="mt-3 border-b border-line">
            {HOME_GROUPS.map((g) => (
              <div key={g.group} className={LEGEND_ROW}>
                <dt data-group={g.group} className="text-[14px] font-bold text-[color:var(--tone)]">
                  {GROUP_LABEL[g.group]}
                </dt>
                <Meaning desc={g.desc} />
              </div>
            ))}
          </dl>
        </section>

        <section className="mt-12">
          <h2 className="section-title">참여 자격 판정 보는 법</h2>
          <h3 className="mt-4 text-[15px] font-bold">공고마다 붙는 판정</h3>
          <dl className="mt-2 border-b border-line">
            {STATUS_ORDER.map((st) => (
              <div key={st} className={LEGEND_ROW}>
                <dt><StatusBadge status={st} /></dt>
                <Meaning {...STATUS_GUIDE[st]} />
              </div>
            ))}
          </dl>
          <h3 className="mt-8 text-[15px] font-bold">공고 상세에서 자격 조건마다 붙는 판정</h3>
          <dl className="mt-2 border-b border-line">
            {QUAL_DESC.map(([state, color, desc, next]) => (
              <div key={state} className={LEGEND_ROW}>
                <dt className={`text-[14px] font-bold ${color}`}>{qualificationLabel(state)}</dt>
                <Meaning desc={desc} next={next} />
              </div>
            ))}
          </dl>
        </section>

        <section className="mt-12">
          <h2 className="section-title">내 상태에 따라 할 수 있는 일</h2>
          <dl className="mt-3 border-b border-line">
            {ACCESS.map((r) => (
              <div key={r.name} className={LEGEND_ROW}>
                <dt className="text-[14px] font-bold">{r.name}</dt>
                <Meaning desc={r.desc} next={r.next} />
              </div>
            ))}
          </dl>
        </section>

        <section className="mt-12">
          <h2 className="section-title">자주 헷갈리는 것</h2>
          <dl className="mt-3 border-b border-line">
            {FAQ.map((t) => (
              <div key={t.q} className="border-t border-line py-4">
                <dt className="flex gap-3 text-[15px] font-bold leading-relaxed"><span aria-hidden="true" className="w-4 shrink-0 text-indigo">Q</span>{t.q}</dt>
                <dd className="mt-1.5 flex gap-3 text-[14px] leading-relaxed text-muted"><span aria-hidden="true" className="w-4 shrink-0 text-[15px] font-bold text-faint">A</span>{t.a}</dd>
              </div>
            ))}
          </dl>
        </section>
      </div>
    </div>
  )
}
