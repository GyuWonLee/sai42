import { CorrectionMark } from '../../notices/components/PendingCorrectionNote'
import { useState, type ReactNode } from 'react'
import { ChevronDown, ChevronUp, Files } from 'lucide-react'
import type { Notice, Qual } from '../../notices/data/notices'
import type { CompanyContract } from '../../company/data/company'
import { daysLeft, dday, isUrgent, won } from '../../notices/lib/noticeFormat'
import type { FitScore } from '../../notices/lib/fitScore'
import { formatFitScore } from '../../notices/lib/noticeFitScore'
import AgencyIdentity from '../../../shared/brand/AgencyIdentity'
import '../styles/home-interest-card.css'

/*
 * 먼저 볼 공고 카드 시안(11-02, 화면 위에 뜬 막대로 바꿔 본다). 목표: 숫자를 그림으로 보여 주고 차별점(자격 판정 · 실적 근거)을 드러낸다.
 * 모든 시안에 적합도 점수. 서버는 총점 하나만 줄 수 있다고 보고, 점수를 갈래로 쪼개지 않는다.
 * 카드 바깥 틀(article · 눌러서 상세 열기 · 저장)은 Home의 TodayCard가 만들고, 여기서는 안쪽 구성만 바꾼다.
 * 11-03: 배치는 '왼쪽 목록 없이 적합도 높은 두 장'으로 정했고, 시안 막대로는 카드 안 구성만 바꿔 본다
 * (1 · 7 · 8 · 11 · 16 · 31 · 33번. 41~43번은 11-03에 뺐다)
 */
export const CARD_VARIANTS = [
  { key: 'four', no: 1, label: '네 줄' },
  { key: 'qna', no: 7, label: '판단 질문' },
  { key: 'banner', no: 8, label: '색 배너' },
  { key: 'tiles', no: 11, label: '조건 칸' },
  { key: 'battery', no: 16, label: '채움 막대' },
  { key: 'bento', no: 31, label: '칸 나눈 판' },
  { key: 'answers', no: 33, label: '두 질문 큰 답' },
  { key: 'b-clean', no: '16-A', label: '정돈' },
  { key: 'b-why', no: '16-B', label: '이유 한 줄' },
  { key: 'b-proof', no: '16-D', label: '근거 두 칸' },
  { key: 'b-facts', no: '16-E', label: '사실 네 칸' },
  { key: 'b-money', no: '16-G', label: '예산 크게' },
  { key: 'b-lead', no: '16-H', label: '결론 먼저' },
  { key: 'b-pitch', no: '16-F', label: '문장이 제목' },
] as const
export type CardVariant = typeof CARD_VARIANTS[number]['key']
/** 16-A ~ F: 카드 위 '먼저 볼 이유' 탭 없이 카드 안에서 정리하는 시안 */
export const isTidy = (v: CardVariant) => v.startsWith('b-')

export type CardData = {
  notice: Notice
  title: ReactNode
  save: ReactNode
  group: string
  records: CompanyContract[]
  done?: CompanyContract
  quals: Qual[]
  met: number
  blocked?: Qual
  qualAction?: ReactNode
  score: FitScore
  /** 먼저 볼 이유(16-B · E에서 카드 안에 쓴다). 순위는 화면에 쓰지 않는다(11-03) */
  why?: { text: string; hot?: boolean }[]
  hasResult: boolean
  pending?: ReactNode
  /** 확정 전 정정이 있는지(11-08): 마감 옆에 '정정 예정' */
  correction?: boolean
}

const md = (iso: string) => {
  const d = new Date(`${iso}T00:00:00+09:00`)
  return `${d.getMonth() + 1}.${String(d.getDate()).padStart(2, '0')}(${'일월화수목금토'[d.getDay()]})`
}
const dueLabel = (n: Notice) => n.stage === '사전규격' ? '의견등록 마감' : '입찰 마감'
const DDay = ({ n }: { n: Notice }) => <b className={isUrgent(n.deadline) ? 'fv-hot' : undefined}>{n.deadline ? dday(n.deadline) : '미정'}</b>
const doneText = (r?: CompanyContract) => r ? `${r.year} ${r.agency} ${r.title}` : '아직 없음'
const qualText = (d: CardData) => !d.quals.length ? '원문 확인 필요' : !d.blocked ? `${d.quals.length}개 모두 충족` : `${d.blocked.name} ${d.blocked.state === '미충족' ? '충족하지 않음' : '확인 필요'}`
const QualValue = ({ d }: { d: CardData }) => <>{d.blocked && d.qualAction ? d.qualAction : qualText(d)}</>
const Score = ({ d, size = 'md' }: { d: CardData; size?: 'md' | 'lg' | 'xl' }) => <span className={`fv-score is-${size}`}><b>{formatFitScore(d.score.total)}</b><small>점</small></span>
const amountOf = (r: CompanyContract) => r.share ? r.share.attributed ?? 0 : r.amount
const LEVELS = ['매우 낮음', '낮음', '보통', '높음', '매우 높음']
const levelOf = (v: number) => Math.min(5, Math.max(1, Math.ceil(v / 20)))

/** 0~100 눈금 막대: 채운 길이 = 점수 */
function Meter({ value, light = false }: { value: number; light?: boolean }) {
  return <div className={light ? 'fv-meter is-light' : 'fv-meter'} role="img" aria-label={`적합도 ${formatFitScore(value)}점`}>
    <span className="fv-meter-track"><i style={{ width: `${Math.min(100, value)}%` }} /></span>
    <span className="fv-meter-ticks" aria-hidden><span>0</span><span>50</span><span>100</span></span>
  </div>
}
/** 칸 n개 중 채운 칸: 참가자격 · 실적 건수처럼 '몇 개 중 몇 개' */
function Squares({ filled, total, label }: { filled: number; total: number; label: string }) {
  return <span className="fv-squares" role="img" aria-label={label}>{Array.from({ length: total }, (_, k) => <i key={k} data-on={k < filled || undefined} />)}</span>
}

/**
 * 참가자격 충족률(11-12 한 갈래): 추천 카드 사실 값(notice.server.eligibility)만으로 그린다. 없으면 '확인 전'.
 * 예시 공고도 같은 값을 붙여서 넘긴다(lib/recommendationFacts)
 */
function QualificationGraphic({ d }: { d: CardData }) {
  const server = d.notice.server
  if (!server?.eligibility) return <span className="project-qual-graphic" title="참가자격 충족률 확인 전"><span className="project-qual-visual"><span className="project-qual-value"><span className="project-qual-note">확인 전</span></span></span></span>
  const { satisfied, total } = server.eligibility
  const pct = total > 0 ? satisfied >= total ? 100 : Math.min(99, Math.round(satisfied / total * 100)) : null
  const text = total > 0 ? `참가자격 충족률 ${pct}% · ${total}개 중 ${satisfied}개 충족` : '별도 참가 조건 없음'
  return <span className={`project-qual-graphic${server.eligibilityStatus === 'PARTICIPATION_RESTRICTED' ? ' is-restricted' : ''}`} title={text}>
    <span className="sr-only">{text}</span>
    <span className="project-qual-visual" aria-hidden><span className="project-qual-value">{pct !== null ? <><b>{pct}</b><small>%</small></> : <span className="project-qual-note">해당 없음</span>}</span></span>
  </span>
}

/** 유사 실적 건수(사실 값). 없으면 null → '확인 전' */
const relatedCount = (d: CardData) => d.notice.server?.relatedProjects ?? null

/** Browsing cards align facts on the left and the analysis result on a separate right rail. 11-10: pull 받은 모양으로 되돌림(사용자) */
export function CompactCardBody({ d, featured = false }: { d: CardData; featured?: boolean }) {
  const n = d.notice
  return <div className="home-compact-body">
    <div className="home-compact-head">
      {/* 11-10 B안: 추천 공고에도 나온 공고는 왼쪽 위에 남색 '추천 공고' 이름표(전체 맞춤 공고는 13건 그대로, 중복은 빼지 않음) */}
      <div className="home-compact-agency">{featured && <span className="home-compact-featured">추천 공고</span>}<AgencyIdentity name={n.agency} size="compact" /><span>{n.stage}</span></div>
      <span className={isUrgent(n.deadline) ? 'project-dday is-urgent' : 'project-dday'} title={`${dueLabel(n)}${n.deadline ? ` ${md(n.deadline)}` : ' 확인 필요'}`}><DDay n={n} />{d.correction && <CorrectionMark />}</span>
    </div>
    <div className="home-compact-title">{d.title}</div>
    <dl className="home-compact-facts">
      <div className="home-compact-budget"><dt>추정가격</dt><dd>{won(n.budget)}</dd></div>
      <div className="home-compact-qualification"><dt>참가자격</dt><dd>{d.hasResult ? <QualificationGraphic d={d} /> : <span className="home-compact-unknown">확인 필요</span>}</dd></div>
    </dl>
    <aside className="home-compact-analysis" aria-label="우리 회사 분석">
      {d.hasResult ? <>
        <div className="home-compact-score"><span>적합도</span>
          <p>{n.server?.score === null ? <span className="home-compact-unknown">확인 전</span> : <><b>{formatFitScore(d.score.total)}</b><small>점</small></>}</p>
          <small className="home-compact-group">{d.group}</small>
        </div>
        <span className="home-compact-records"><Files aria-hidden /><span>유사 실적 {relatedCount(d) === null ? <b>확인 전</b> : <><b>{relatedCount(d)}</b>건</>}</span></span>
      </> : <div className="home-compact-pending" role="status">{d.pending}</div>}
    </aside>
  </div>
}

export function InterestCardBody({ d, fields }: { d: CardData; fields: string[] }) {
  const n = d.notice
  // 11-09 A안: 왼쪽 분야 아이콘 칸을 빼고 다른 두 카드와 같은 위 줄(기관 · 공고 종류 · 분야 · D-day)로. 관심 분야 공고는 참가자격을 보여 주지 않는다(사용자 결정)
  return <div className="home-interest-body">
    {/* 11-10 C안: 어느 관심 분야인지 카드 맨 위 한 줄(위 줄 기관 옆에 두면 자리를 다퉈 겹쳤다) */}
    {fields.length ? <p className="home-interest-field-line">{fields.join(' · ')}</p> : null}
    <div className="home-interest-head">
      <div className="home-interest-agency"><AgencyIdentity name={n.agency} size="compact" />{/* 11-10: 공고 종류(사전규격 · 본공고)는 뺌(사용자). 좁은 카드에서 긴 기관 로고와 D-day 자리를 넉넉히 */}</div>
      <span className={`project-dday${isUrgent(n.deadline) ? ' is-urgent' : ''}`} title={`${dueLabel(n)}${n.deadline ? ` ${md(n.deadline)}` : ' 확인 필요'}`}><DDay n={n} />{d.correction && <CorrectionMark />}</span>
    </div>
    {/* 11-09: 사업 설명 한 줄은 뺐다(사용자 요청). 공고명만 */}
    <div className="home-interest-copy">{d.title}</div>
    {/* 11-10: '사업예산' 글자는 뺌(글이 많다는 사용자 의견). '억 원'이라 금액만으로 읽힘 · 화면 읽기용 이름표는 남김 */}
    <dl className="home-interest-facts"><div><dt className="sr-only">추정가격</dt><dd>{won(n.budget)}</dd></div></dl>
  </div>
}

export function CardBody({ variant, d }: { variant: CardVariant; d: CardData }) {
  const n = d.notice
  if (!d.hasResult) return <div className="fv fv-four">
    <div className="fv-top">{d.title}{variant !== 'b-facts' && d.save}</div>
    <p className="fv-meta">{won(n.budget)} · <DDay n={n} /></p>
    <p className="fv-pending">{d.pending}</p>
  </div>
  const left = n.deadline ? daysLeft(n.deadline) : null
  const biggest = d.records.reduce((m, r) => Math.max(m, amountOf(r)), 0)
  const lv = LEVELS[levelOf(d.score.total) - 1]
  const shownScore = formatFitScore(d.score.total)
  const why = d.why ?? []
  const pitch = n.pitch ?? n.why.split('. ')[0]
  const Head = <>
    <div className="fv-top">{d.title}{d.save}</div>
    <p className="fv-meta">{won(n.budget)} · <DDay n={n} /></p>
  </>
  const Rows = <dl className="fv-rows">
    <div><dt>유사 실적</dt><dd className={d.done ? undefined : 'is-empty'}>{doneText(d.done)}{d.records.length > 1 && <small> 외 {d.records.length - 1}건</small>}</dd></div>
    <div><dt>참가자격</dt><dd className={d.blocked ? 'is-empty' : undefined}><QualValue d={d} /></dd></div>
  </dl>
  /** 채움 막대: 막대 안 끝에 '적합도 n점 · 단계' */
  const Fill = ({ className = '' }: { className?: string }) => <div className={`fv-fill ${className}`} role="img" aria-label={`적합도 ${shownScore}점, ${lv}`}>
    <i style={{ width: `${Math.min(100, d.score.total)}%` }}><span>적합도 <b>{shownScore}</b>점</span></i>
    <em>{lv}</em>
  </div>

  switch (variant) {
    /* 1. 네 줄: 오른쪽 위에 점수와 짧은 막대. 유사 실적 · 참가자격 두 줄은 그대로, 자격은 칸으로도 */
    case 'four': return <div className="fv fv-four">
      <div className="fv-top">
        {d.title}
        <div className="fv-four-score"><Score d={d} size="lg" /><Meter value={d.score.total} /></div>
        {d.save}
      </div>
      <p className="fv-meta">{won(n.budget)} · <DDay n={n} /></p>
      <dl className="fv-rows">
        <div><dt>유사 실적</dt><dd className={d.done ? undefined : 'is-empty'}>{doneText(d.done)}{d.records.length > 1 && <small> 외 {d.records.length - 1}건</small>}</dd></div>
        <div><dt>참가자격</dt><dd className={d.blocked ? 'is-empty' : undefined}><Squares filled={d.met} total={d.quals.length} label={`${d.quals.length}개 중 ${d.met}개 충족`} /><QualValue d={d} /></dd></div>
      </dl>
    </div>

    /* 7. 판단 질문: 답마다 작은 그림(실적 칸 · 자격 칸 · 남은 날 칸 · 규모 막대) */
    case 'qna': return <div className="fv fv-qna">
      <div className="fv-top">{d.title}<span className="fv-corner"><span className="fv-label">적합도</span><Score d={d} size="lg" /></span>{d.save}</div>
      <dl className="fv-qna-list">
        <div><dt>유사 실적이 있나</dt><dd><b className={d.done ? undefined : 'is-empty'}>{d.records.length}건</b><Squares filled={d.records.length} total={Math.max(3, d.records.length)} label={`유사 실적 ${d.records.length}건`} /><span>{d.done ? `${d.done.short} (${d.done.year})` : '유사 실적 없음'}</span></dd></div>
        <div><dt>낼 수 있나</dt><dd><b className={d.blocked ? 'is-empty' : undefined}>{d.met}/{d.quals.length}</b><Squares filled={d.met} total={d.quals.length} label={`참가자격 ${d.quals.length}개 중 ${d.met}개 충족`} /><span><QualValue d={d} /></span></dd></div>
        <div><dt>준비할 시간은</dt><dd><b className={isUrgent(n.deadline) ? 'fv-hot' : undefined}>{left === null ? '미정' : `${left}일`}</b>{left !== null && <span className="fv-days" role="img" aria-label={`마감까지 ${left}일`}>{Array.from({ length: 14 }, (_, k) => <i key={k} data-on={k < Math.min(left, 14) || undefined} data-hot={isUrgent(n.deadline) || undefined} />)}</span>}<span>{n.deadline ? `${md(n.deadline)} ${dueLabel(n)}` : '마감일 미확정'}</span></dd></div>
        <div><dt>규모는 맞나</dt><dd><b>{won(n.budget)}</b><span className="fv-mini-bars" role="img" aria-label={`사업예산 ${won(n.budget)}, 우리 최대 실적 ${won(biggest)}`}><i style={{ width: '100%' }} /><i className="is-ours" style={{ width: `${Math.min(100, biggest / n.budget * 100)}%` }} /></span><span>{biggest ? `우리 최대 ${won(biggest)}` : '비교할 실적 없음'}</span></dd></div>
      </dl>
    </div>

    /* 8. 색 배너: 그룹 색 바탕에 점수 크게 + 흰 눈금 막대, 아래 자격 · 실적 · 마감 숫자 */
    case 'banner': return <div className="fv fv-banner">
      <div className="fv-banner-head"><p className="fv-eyebrow">{d.group} · {n.agency}</p>{d.save}</div>
      <div className="fv-banner-main">
        <div className="fv-banner-score"><Score d={d} size="xl" /><Meter value={d.score.total} light /></div>
        {d.title}
      </div>
      <dl className="fv-banner-facts">
        <div><dt>참가자격</dt><dd>{d.met}/{d.quals.length} 충족</dd></div>
        <div><dt>유사 실적</dt><dd>{d.records.length}건</dd></div>
        <div><dt>{dueLabel(n)}</dt><dd>{n.deadline ? dday(n.deadline) : '미정'}</dd></div>
        <div><dt>사업예산</dt><dd>{won(n.budget)}</dd></div>
      </dl>
    </div>

    /* 11. 조건 칸: 공고의 참가자격 조건마다 한 칸. 충족은 그룹 색, 남은 것은 빈 칸 → '조건 한 줄까지 맞춰 봤다' */
    case 'tiles': return <div className="fv fv-tiles">
      <div className="fv-top">{d.title}<span className="fv-corner"><span className="fv-label">적합도</span><Score d={d} size="lg" /></span>{d.save}</div>
      <p className="fv-meta">{won(n.budget)} · <DDay n={n} /></p>
      <div className="fv-tiles-body">
        <p className="fv-label">참가자격 {d.quals.length}개를 하나씩 맞춰 봤습니다 <b>{d.met}/{d.quals.length}</b></p>
        <ul>{d.quals.map(q => <li key={q.name} data-on={q.state === '충족' || undefined}><span>{q.name}</span><b>{q.state === '충족' ? '충족' : q.state}</b></li>)}</ul>
        <p className="fv-tiles-done"><span>유사 실적</span>{doneText(d.done)}</p>
      </div>
    </div>

    /* 16. 채움 막대: 카드 아래 전체 폭을 점수만큼 그룹 색으로 채운다. 막대 안에 점수, 남은 칸에 단계 이름 */
    case 'battery': return <div className="fv fv-battery">
      {Head}
      {/* 11-03 가운데 빈 곳: 왜 맞는지 한 문장(카드의 주인공)과 무슨 사업인지 두 줄 */}
      <div className="fv-battery-why">
        <p className="fv-battery-pitch">{n.pitch ?? n.why.split('. ')[0]}</p>
        <p className="fv-battery-summary">{n.summary}</p>
      </div>
      {Rows}
      <Fill className="is-bottom" />
    </div>

    /* 31. 칸 나눈 판(벤토): 큰 점수 칸 하나와 참가자격 · 유사 실적 · 마감 작은 칸 셋. 칸마다 숫자 하나 */
    case 'bento': return <div className="fv fv-bento">
      <div className="fv-top">{d.title}{d.save}</div>
      <p className="fv-meta">{n.agency} · {n.stage} · {won(n.budget)}</p>
      <div className="fv-bento-grid">
        <div className="fv-bento-score">
          <p>적합도</p>
          <b>{shownScore}<small>점</small></b>
          <span>{lv}</span>
        </div>
        <div><p>참가자격</p><b className={d.blocked ? 'is-empty' : undefined}>{d.met}<small>/{d.quals.length}</small></b><Squares filled={d.met} total={d.quals.length} label={`${d.quals.length}개 중 ${d.met}개 충족`} /></div>
        <div><p>유사 실적</p><b className={d.records.length ? undefined : 'is-empty'}>{d.records.length}<small>건</small></b><span className="fv-bento-note">{d.done ? d.done.short : '아직 없음'}</span></div>
        <div><p>{dueLabel(n)}</p><b className={isUrgent(n.deadline) ? 'fv-hot' : undefined}>{n.deadline ? dday(n.deadline) : '미정'}</b><span className="fv-bento-note">{n.deadline ? md(n.deadline) : '마감일 미확정'}</span></div>
      </div>
    </div>

    /* 33. 두 질문 큰 답: '낼 수 있나' · '유사 실적이 있나'에 큰 글자로 예 · 아니오. 숫자는 그 아래 근거로 */
    case 'answers': return <div className="fv fv-answers">
      <div className="fv-top">{d.title}<span className="fv-corner"><span className="fv-label">적합도</span><Score d={d} size="lg" /></span>{d.save}</div>
      <p className="fv-meta">{won(n.budget)} · <DDay n={n} /></p>
      <div className="fv-answers-grid">
        <section data-ok={!d.blocked || undefined}>
          <p>낼 수 있나</p>
          <b>{d.blocked ? '확인 필요' : '예'}</b>
          <span><Squares filled={d.met} total={d.quals.length} label={`${d.quals.length}개 중 ${d.met}개 충족`} />참가자격 {d.quals.length}개 중 {d.met}개 충족</span>
          {d.blocked && d.qualAction}
        </section>
        <section data-ok={d.records.length > 0 || undefined}>
          <p>유사 실적이 있나</p>
          <b>{d.records.length ? '예' : '아니오'}</b>
          <span>{d.done ? <>{d.done.year} {d.done.agency} {d.done.title}{d.records.length > 1 ? ` 외 ${d.records.length - 1}건` : ''}</> : '관련 계약을 찾지 못했습니다'}</span>
        </section>
      </div>
    </div>


    /*
     * 16-A ~ 16-F(11-03): 16번 채움 막대는 그대로 두고 나머지만 정리한 시안. 카드 위 '먼저 볼 이유' 탭은 쓰지 않는다(Home).
     * 공통 규칙 — 색은 그룹 색 한 가지(막대 · 그룹 이름)와 마감 임박 빨강만, D-day는 한 번만, 글자 굵기 세 단계
     */
    /* 16-A 정돈: 그룹 · 마감 한 줄 / 공고명 / 기관 · 예산 / 왜 맞는지 / 근거 두 줄 / 막대. 먼저 볼 이유는 넣지 않는다(순서 = 점수) */
    case 'b-clean': return <div className="fv fv-battery fv-b">
      <p className="fv-b-top"><span className="fv-b-group">{d.group}</span><span className="fv-b-due">{dueLabel(n)}{n.deadline ? ` ${md(n.deadline)}` : ''} <DDay n={n} /></span></p>
      <div className="fv-top">{d.title}{d.save}</div>
      <p className="fv-b-meta">{n.agency} · 사업예산 {won(n.budget)}</p>
      <p className="fv-b-pitch">{pitch}</p>
      <dl className="fv-b-rows">
        <div><dt>유사 실적</dt><dd className={d.done ? undefined : 'is-empty'}>{doneText(d.done)}{d.records.length > 1 && <small> 외 {d.records.length - 1}건</small>}</dd></div>
        <div><dt>참가자격</dt><dd className={d.blocked ? 'is-empty' : undefined}><QualValue d={d} /></dd></div>
      </dl>
      <Fill className="is-bottom" />
    </div>

    /* 16-B 이유 한 줄: 16-A에서 그룹 줄 자리에 먼저 볼 이유(마감 임박이면 빨강). D-day는 이유 줄에만 */
    case 'b-why': return <div className="fv fv-battery fv-b">
      <p className="fv-b-top"><span className={why[0]?.hot ? 'fv-b-reason is-hot' : 'fv-b-reason'}>{why[0]?.text ?? '마감일 미확정'}</span>{why.slice(1).map(w => <span key={w.text} className="fv-b-reason-rest">{w.text}</span>)}</p>
      <div className="fv-top">{d.title}{d.save}</div>
      <p className="fv-b-meta">{d.group} · {n.agency} · 사업예산 {won(n.budget)}</p>
      <p className="fv-b-pitch">{pitch}</p>
      <dl className="fv-b-rows">
        <div><dt>유사 실적</dt><dd className={d.done ? undefined : 'is-empty'}>{doneText(d.done)}{d.records.length > 1 && <small> 외 {d.records.length - 1}건</small>}</dd></div>
        <div><dt>참가자격</dt><dd className={d.blocked ? 'is-empty' : undefined}><QualValue d={d} /></dd></div>
      </dl>
      <Fill className="is-bottom" />
    </div>

    /* 16-D 근거 두 칸: 가운데를 유사 실적 · 참가자격 두 칸이 차지(숫자 크게). 문장은 빼고 숫자로 */
    case 'b-proof': return <div className="fv fv-battery fv-b">
      <p className="fv-b-top"><span className="fv-b-group">{d.group}</span><span className="fv-b-due"><DDay n={n} /></span></p>
      <div className="fv-top">{d.title}{d.save}</div>
      <p className="fv-b-meta">{n.agency} · 사업예산 {won(n.budget)}</p>
      <div className="fv-b-proof">
        <section><p>유사 실적</p><b className={d.records.length ? undefined : 'is-empty'}>{d.records.length}<small>건</small></b><span>{d.done ? `${d.done.year} ${d.done.short}` : '아직 없음'}</span></section>
        <section><p>참가자격</p><b className={d.blocked ? 'is-empty' : undefined}>{d.met}<small>/{d.quals.length}</small></b><span>{d.blocked ? <QualValue d={d} /> : '모두 충족'}</span></section>
      </div>
      <Fill className="is-bottom" />
    </div>

    /* 위는 공고 사실, 아래는 추천 이유와 그 근거. 점수는 승인된 하단 막대에 둔다. */
    case 'b-facts': return <div className="fv fv-project">
      <div className="project-overview">
        <div className="project-identity">
          <div className="project-brand"><AgencyIdentity name={n.agency} size="compact" /><span>{n.stage}</span></div>
          <div className="project-head-actions">
            <span className={isUrgent(n.deadline) ? 'project-dday is-urgent' : 'project-dday'} title={`${dueLabel(n)}${n.deadline ? ` ${md(n.deadline)}` : ' 확인 필요'}`}><DDay n={n} />{d.correction && <CorrectionMark />}</span>
          </div>
        </div>
        <div className="project-main">
          <div className="fv-top">{d.title}</div>
          <dl className="project-offer">
            <div><dt>추정가격</dt><dd className="project-budget">{won(n.budget)}</dd></div>
            <div className="project-qual-offer"><dt>참가자격 충족률</dt><dd><QualificationGraphic d={d} /></dd></div>
          </dl>
        </div>
      </div>
      <div className="project-match">
        <p className="project-match-label">추천 이유</p>
        <p className="project-reason" title={pitch}>{pitch}</p>
        <div className="project-records">
          <p className="project-records-label"><Files aria-hidden /><span>유사 실적</span><b>{relatedCount(d) === null ? '확인 전' : `${relatedCount(d)}건`}</b></p>
        </div>
      </div>
      {n.server?.score === null ? <p className="fv-pending">적합도 확인 전</p>
        : <div className="project-fit" data-low={d.score.total < 40 || undefined} role="img" aria-label={`적합도 ${shownScore}점, ${lv}${d.score.partial ? ', 일부 항목 미확인' : ''}`}><i style={{ width: `${Math.min(100, d.score.total)}%` }}><span>적합도 <b>{shownScore}</b>점</span></i></div>}
    </div>

    /*
     * 16-G 예산 크게(11-03 다듬음): 위 묶음(공고명 · 얼마 · 언제 · 근거)과 아래 묶음(추천 이유 · 점수 막대) 둘로만 나눈다.
     * 공고 사실(예산 · 마감)과 우리 근거(유사 실적 · 참가자격)는 줄로 나눠 섞여 읽히지 않게. 글씨 크기는 공고명 22 · 큰 숫자 32 · 나머지 15 세 단계만
     */
    case 'b-money': return <div className="fv fv-battery fv-b fv-b-money">
      <div className="fv-top">{d.title}{d.save}</div>
      {/* 11-03: 근거(유사 실적 · 참가자격)가 잘 안 보여 다시 두 칸 격자로 — 예산 · 마감과 같은 세로줄, 값도 크게.
          두 줄 사이는 가는 선 하나(회색 상자 없음) */}
      <dl className="fv-b-money-grid">
        <div><dt>사업예산</dt><dd className="is-big">{won(n.budget)}</dd></div>
        <div><dt>{dueLabel(n)}{n.deadline ? ` · ${md(n.deadline)}` : ''}</dt><dd className="is-big"><DDay n={n} /></dd></div>
        <div className="is-proof"><dt>유사 실적</dt><dd className={d.records.length ? undefined : 'is-empty'}>{d.records.length}건</dd></div>
        <div className="is-proof"><dt>참가자격</dt><dd className={d.blocked ? 'is-empty' : undefined}>{d.met}/{d.quals.length} 충족</dd></div>
      </dl>
      <div className="fv-b-score">
        <p className="fv-b-money-why"><span>추천 이유</span>{pitch}</p>
        <Fill className="is-bottom" />
      </div>
    </div>

    /*
     * 16-H 결론 먼저(11-03): 16-E와 같은 내용을 역피라미드 순서로 — 공고명 → 추천 이유 · 적합도 막대(결론) → 예산 · 마감 · 근거 네 칸.
     * 카드는 첫 화면을 채우려 늘리지 않고 내용 높이만큼만 둔다(카드 안 빈칸이 정보를 끊어서). 남는 높이는 카드 밖 아래로 간다
     */
    case 'b-lead': return <div className="fv fv-b fv-b-lead">
      <div className="fv-top">{d.title}{d.save}</div>
      <p className="fv-b-lead-why"><span>추천 이유</span>{pitch}</p>
      <Fill className="is-inline" />
      <dl className="fv-b-grid">
        <div><dt>사업예산</dt><dd>{won(n.budget)}</dd></div>
        <div><dt>{dueLabel(n)}</dt><dd><DDay n={n} /></dd></div>
        <div><dt>유사 실적</dt><dd className={d.records.length ? undefined : 'is-empty'}>{d.records.length}건</dd></div>
        <div><dt>참가자격</dt><dd className={d.blocked ? 'is-empty' : undefined}>{d.met}/{d.quals.length} 충족</dd></div>
      </dl>
    </div>

    /* 16-F 문장이 제목: 왜 맞는지를 가장 크게, 공고명은 그 아래 작게. 근거 한 줄과 막대 */
    case 'b-pitch': return <div className="fv fv-battery fv-b fv-b-pitchy">
      <p className="fv-b-top"><span className="fv-b-group">{d.group}</span><span className="fv-b-due"><DDay n={n} /></span></p>
      <p className="fv-b-hero">{pitch}</p>
      <div className="fv-top">{d.title}{d.save}</div>
      <p className="fv-b-meta">{n.agency} · 사업예산 {won(n.budget)}</p>
      <p className="fv-b-line"><span>유사 실적</span>{doneText(d.done)}<span>참가자격</span><QualValue d={d} /></p>
      <Fill className="is-bottom" />
    </div>
  }
}

/** 시안 고르기: 화면 아래 가운데에 떠 있고, 접으면 오른쪽 아래 작은 단추로(예전 카드 색 막대와 같은 자리 · 모양) */
const OPEN_KEY = 'sai42.home.cardVariantOpen'
export function VariantBar({ value, onChange }: { value: CardVariant; onChange: (v: CardVariant) => void }) {
  const [open, setOpen] = useState(() => { try { return localStorage.getItem(OPEN_KEY) !== 'false' } catch { return true } })
  const toggle = () => setOpen(v => { try { localStorage.setItem(OPEN_KEY, String(!v)) } catch { /* 기억 못 해도 접힌다 */ } return !v })
  const current = CARD_VARIANTS.find(c => c.key === value) ?? CARD_VARIANTS[0]
  return (
    <div role="radiogroup" aria-label="카드 시안" className={open ? 'variant-bar' : 'variant-bar is-folded'}>
      <button type="button" className="variant-bar-toggle" aria-expanded={open} onClick={toggle} title={open ? '시안 막대 접기' : '시안 막대 펼치기'}>
        카드 시안{!open && <span className="variant-bar-current">{current.no} {current.label}</span>}
        {open ? <ChevronDown className="size-3.5" /> : <ChevronUp className="size-3.5" />}
      </button>
      {open && CARD_VARIANTS.map(c => (
        <button key={c.key} type="button" role="radio" aria-checked={c.key === value} onClick={() => onChange(c.key)}>
          <span>{c.no}</span>{c.label}
        </button>
      ))}
    </div>
  )
}
