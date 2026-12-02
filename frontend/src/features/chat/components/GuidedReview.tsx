import { AnimatePresence, useReducedMotion } from 'motion/react'
import { REASON } from '../../notices/lib/reasonCodes'
import * as m from 'motion/react-m'
import { ArrowRight, Check, CheckCircle2, ChevronDown, FileUp, MessageCircle } from 'lucide-react'
import { useRef, useState } from 'react'
import { Link, useNavigate } from '../../../shared/motion/NavigationMotion'
import { QUESTIONS, type Notice, type TaskId } from '../../notices/data/notices'
import { EVIDENCE_UNAVAILABLE_TEXT, INFO_SUBJECT, NOT_AVAILABLE_LABEL, infoChoices, nextQuestion, replyAck, replyEffect, replyText, type InfoReply } from '../model/conversation'
import { useStore } from '../../../app/store'
import { LockedBanner, useAccess } from '../../auth/components/CompanyAccess'
import { Button, buttonClass } from '../../../shared/ui/Button'
import { useDocuments } from '../../documents/model/DocumentsProvider'
import { matchesQualificationDocument, qualificationDocument, qualificationDocumentPath } from '../../notices/lib/qualificationGuide'
import { receiptLabel } from '../../preparation/lib/preparation'
import { noConditionsFound } from '../../notices/lib/recommendations'
import { canOpenSource } from '../../notices/lib/evidenceAccess'

/** Keep the next decision next to the summary; a company answer is not documentary verification. */
export default function GuidedReview({ notice }: { notice: Notice }) {
  const { locked } = useAccess()
  const { notices, answers, deferred, answer, answerTexts, appendMessages, reviewNotes, preparing, submitted, togglePrepare } = useStore()
  const navigate = useNavigate()
  const { files } = useDocuments()
  const reduced = useReducedMotion()
  const heading = useRef<HTMLHeadingElement>(null)
  const moveFocus = useRef(false)
  const [receipt, setReceipt] = useState<{ tone: 'teal' | 'amber'; title: string; body: string } | null>(null)
  // '나중에'는 회사 정보를 바꾸지 않는다(API 6.16 LATER). 이 화면에서만 다음 질문으로 넘어간다
  const [later, setLater] = useState<TaskId[]>([])
  const question = nextQuestion(notice, answers, [...deferred, ...later])
  const questionQual = question && notice.quals.find(q => q.pending === question.id)
  const relevant = QUESTIONS.filter(q => notice.quals.some(qual => qual.pending === q.id))
  const answered = relevant.filter(q => answers[q.id] || deferred.includes(q.id))
  const missing = notice.quals.filter(q => q.state !== '충족' && q.state !== '해당 없음')
  const blocked = missing.some(q => q.state === '미충족') || notice.status === 'no'
  const deferredQuestion = relevant.find(q => deferred.includes(q.id))
  const needsAgency = missing.some(q => q.state === '확인 필요')
  // 조건 0건(FE-02)은 '다 맞음'이 아니다: 준비로 넘어가지 않고 원문 확인을 안내한다
  const noConditions = noConditionsFound(notice)
  const ready = !noConditions && !missing.length && !blocked
  const documentQual = missing.find(q => q.state === '정보 부족' && !q.pending)
  const guide = documentQual && qualificationDocument(documentQual)
  const attached = documentQual ? files.filter(file => matchesQualificationDocument(file, documentQual)) : []
  const currentKey = `${notice.id}-${question?.id ?? documentQual?.name ?? (ready ? 'ready' : blocked ? 'blocked' : 'waiting')}`

  // 정보 요청에 답하기: 보유 · 미보유만 판정을 바꾸고, 나머지는 정보 부족(또는 입력 필요)으로 남긴다. 답은 이 공고의 대화에도 남긴다
  const reply = (r: InfoReply) => {
    if (!question) return
    appendMessages(notice.id, [{ role: 'user', text: replyText(r) }, { role: 'ai', text: replyAck(r) }])
    if (r.type === 'DOCUMENT') return
    moveFocus.current = true
    if (r.type === 'LATER') {
      setLater([...later, question.id])
      setReceipt({ tone: 'amber', title: '나중에 확인합니다', body: '바꾼 내용은 없습니다. 입력이 필요한 정보로 남아 있습니다.' })
      return
    }
    const effect = replyEffect(question, r)
    if (!effect) return
    answer(question.id, effect.value, effect.text)
    const count = notices.filter(n => n.quals.some(q => q.pending === question.id)).length
    const noEvidence = r.type === 'NOT_AVAILABLE' && r.reason === 'EVIDENCE_UNAVAILABLE'
    setReceipt(effect.value === 'unknown'
      ? { tone: 'amber', title: noEvidence ? '증빙 없음으로 남겼습니다' : '정보 부족으로 남겼습니다', body: noEvidence ? '보유 여부는 바꾸지 않았습니다. 확인 후 언제든 답변을 바꿀 수 있습니다.' : '저장하지 않았습니다. 확인 후 언제든 답할 수 있습니다.' }
      : { tone: 'teal', title: '회사 정보에 저장했습니다', body: r.type === 'NOT_AVAILABLE' ? `오늘 기준 보유하지 않음으로 저장하고 관련 공고 ${count}건의 검토에 반영했습니다.` : `관련 공고 ${count}건의 검토에 반영했습니다. 증빙은 아직 확인 전입니다.` })
  }
  const editAnswer = (id: TaskId) => {
    moveFocus.current = true
    setReceipt(null)
    answer(id, null)
  }
  const continuePreparation = () => {
    if (!preparing.includes(notice.id) && !submitted.includes(notice.id)) togglePrepare(notice.id)
    navigate(`/prepare?notice=${notice.id}`)
  }
  const title = question?.question ?? (noConditions ? REASON.ELIGIBILITY_ZERO_CONDITIONS_UNVERIFIED.text.replace(/\.$/, '') : ready ? notice.stage === '사전규격' ? '의견 검토에 필요한 자료를 준비합니다' : '이제 제출할 서류를 준비합니다' : blocked ? '먼저 살펴볼 자격 조건이 있습니다' : guide ? attached.length ? '등록한 자료를 함께 확인합니다' : `${guide.label}를 확인할 수 있습니까?` : needsAgency ? '실적 인정 범위를 확인해야 합니다' : '확인 전으로 남겨 두었습니다')

  if (locked) return <LockedBanner what="회사 정보 답하기와 준비 시작" className="mt-6" />
  return <section data-review-state={blocked ? 'blocked' : ready ? 'ready' : 'pending'} className={`guided-review mt-6 rounded-[10px] border px-5 py-5 sm:px-6 sm:py-6 ${ready ? 'border-teal bg-mist' : 'border-indigo/15 bg-indigo-soft/55'}`} aria-label="다음 검토 단계">
    <AnimatePresence initial={false}>{receipt && <m.div key={`${receipt.title}-${receipt.body}`} initial={{ opacity: 0, height: 0 }} animate={{ opacity: 1, height: 'auto' }} exit={{ opacity: 0, height: 0 }} transition={{ duration: reduced ? 0 : .24 }} className="overflow-hidden" role="status">
      <div className="mb-4 flex items-start gap-2.5 border-b border-line pb-4"><span className={`answer-receipt grid size-7 shrink-0 place-items-center rounded-full ${receipt.tone === 'amber' ? 'bg-amber-soft text-amber' : 'bg-mist text-teal'}`}><Check className="size-4" /></span><div><p className="text-sm font-semibold">{receipt.title}</p><p className="mt-1 text-[13px] text-muted">{receipt.body}</p></div></div>
    </m.div>}</AnimatePresence>
    <AnimatePresence mode="wait" initial={false}>
      <m.div key={currentKey} initial={{ opacity: 0, y: reduced ? 0 : 10 }} animate={{ opacity: 1, y: 0 }} exit={{ opacity: 0, y: reduced ? 0 : -5 }} transition={{ duration: reduced ? 0 : .2, ease: [.22, 1, .36, 1] }} onAnimationComplete={definition => { if (typeof definition === 'object' && 'opacity' in definition && definition.opacity === 1 && moveFocus.current) { heading.current?.focus({ preventScroll: true }); moveFocus.current = false } }}>
        <p className={`flex items-center gap-2 text-[13px] font-semibold ${blocked ? 'text-hot' : ready ? 'text-teal' : 'text-indigo'}`}>{ready ? <CheckCircle2 className="size-4" /> : <MessageCircle className="size-4" />}{question ? '이것만 알려 주시면 됩니다' :ready ? '자격 검토 다음 단계' : '참여 자격 확인'}</p>
        <h2 ref={heading} tabIndex={-1} className="mt-2 text-[21px] font-bold leading-snug tracking-[-0.025em] outline-none sm:text-[23px]">{title}</h2>
        {question ? <>
          <p className="mt-2 text-[14px] leading-relaxed text-muted">{question.why}</p>
          <InfoReplyChoices key={question.id} question={question} documentPath={questionQual ? qualificationDocumentPath(notice, questionQual) : `/documents?notice=${notice.id}&from=review`} documentLabel={questionQual ? `${qualificationDocument(questionQual).label} 제출` : undefined} onReply={reply} className="mt-5" />
        </> : <>
          <p className="mt-2 text-[14px] leading-relaxed text-muted">{noConditions ? REASON.ELIGIBILITY_ZERO_CONDITIONS_UNVERIFIED.next : ready ? (notice.stage === '사전규격' ? '의견 제출은 선택입니다. 필요한 근거를 미리 정리할 수 있습니다.' : '자격 검토와 별도로, 서류 내용과 유효기간을 확인해야 합니다.') : guide && !blocked ? attached.length ? `${guide.label} ${attached.length}개 등록 · 자격에 맞는 내용인지 확인이 필요합니다.` : '자료를 연결하면 이 조건을 확인할 때 함께 볼 수 있습니다.' : missing[0] ? `${missing[0].name} · ${missing[0].evidence}` : notice.reason}</p>
          <div className="mt-5">{noConditions ? canOpenSource(notice) && <Link replace to={`/notices/${notice.id}?tab=files#notice-details`} className={buttonClass('fill', 'md')}>원문 보기<ArrowRight className="size-4" /></Link> : ready ? <Button type="button" variant="fill" size="md" onClick={continuePreparation}>{submitted.includes(notice.id) ? `${receiptLabel(notice)} 보기` : preparing.includes(notice.id) ? '참여 준비 이어가기' : '참여 준비 시작'}<ArrowRight className="size-4" /></Button> : documentQual && !blocked ? <Link to={qualificationDocumentPath(notice, documentQual)} className={buttonClass('fill', 'md')}>{attached.length ? '등록한 자료 확인' : '자료 등록하기'}<ArrowRight className="size-4" /></Link> : deferredQuestion && !blocked ? <Button type="button" variant="line" size="md" onClick={() => editAnswer(deferredQuestion.id)}>답변 수정<ArrowRight className="size-4" /></Button> : <Link replace to={`/notices/${notice.id}?tab=quals#notice-details`} className="inline-flex min-h-10 items-center gap-1 text-sm font-semibold text-indigo">조건과 확인 방법 보기<ArrowRight className="size-4" /></Link>}</div>
        </>}
      </m.div>
    </AnimatePresence>
    {answered.length > 0 && <details className="review-answers mt-5 border-t border-line pt-3"><summary className="flex cursor-pointer list-none items-center justify-between gap-3 py-1 text-sm font-medium text-muted"><span>정리된 답변 {answered.length}개</span><ChevronDown className="size-4" /></summary><ul className="mt-3 space-y-3">{answered.map(q => <li key={q.id} className="flex items-start justify-between gap-4 text-sm"><div><p>{q.question}</p><p className="mt-1 font-semibold">{answerTexts[q.id] ?? '회사 답변'}<span className="ml-2 font-normal text-muted">· {deferred.includes(q.id) ? answerTexts[q.id] === EVIDENCE_UNAVAILABLE_TEXT ? '증빙 없음' : '정보 부족' : '증빙 확인 필요'}</span></p></div><button type="button" aria-label={`${q.question} 답변 수정`} className="min-h-9 shrink-0 px-2 text-indigo underline underline-offset-4" onClick={() => editAnswer(q.id)}>수정</button></li>)}</ul></details>}
    {!!reviewNotes[notice.id]?.length && <details className="mt-3 text-sm"><summary className="fold-summary">추가 설명 {reviewNotes[notice.id].length}개<ChevronDown className="size-4" aria-hidden /></summary><ul className="mt-2 space-y-2">{reviewNotes[notice.id].map(note => <li className="whitespace-pre-wrap" key={note.id}>{note.text}</li>)}</ul></details>}
  </section>
}

/**
 * 추가 정보 요청에 답하는 선택지(API 6.16). 공고 상세의 검토 상자, 묻기 패널의 정보 요청, 검색 내역이 같이 쓴다.
 * 값은 바로 고르고(직접 입력), 문서 제출은 자료함으로, 해당 정보 없음은 이유를 고르고, 나중에는 아무것도 바꾸지 않는다.
 * '보유하지 않음'만 한 줄 확인을 거친다: 이 항목 · 오늘 기준으로만 저장하고 회사 전체 역량으로 넓혀 읽지 않는다
 */
export function InfoReplyChoices({ question, documentPath, documentLabel, onReply, compact = false, className = '' }: {
  question: (typeof QUESTIONS)[number]
  documentPath: string
  documentLabel?: string
  onReply: (reply: InfoReply) => void
  /** 묻기 패널 · 검색 내역처럼 좁은 곳: 버튼을 작게 */
  compact?: boolean
  className?: string
}) {
  const [confirming, setConfirming] = useState(false)
  const { direct, notAvailable } = infoChoices(question)
  const main = buttonClass('line', compact ? 'sm' : 'md')
  const quiet = `rounded-md px-2 font-medium text-muted transition-colors hover:bg-white hover:text-ink ${compact ? 'min-h-8 text-[13px]' : 'min-h-9 text-sm'}`
  if (confirming)
    return (
      <div role="group" aria-label="보유하지 않음 확인" className={`rounded-lg bg-white px-3.5 py-3 ${className}`}>
        <p className={compact ? 'text-[13px] leading-relaxed' : 'text-sm leading-relaxed'}><b className="font-semibold">{INFO_SUBJECT[question.id]}</b> 항목을 오늘 기준 보유하지 않음으로 저장합니다. 이 항목에만 쓰고 회사 전체의 역량 판단에는 쓰지 않습니다.</p>
        <div className="mt-2.5 flex flex-wrap gap-2">
          <button type="button" className={main} onClick={() => { setConfirming(false); onReply({ type: 'NOT_AVAILABLE', reason: 'CONFIRMED_NOT_HELD' }) }}>보유하지 않음으로 저장</button>
          <button type="button" className={quiet} onClick={() => setConfirming(false)}>취소</button>
        </div>
      </div>
    )
  return (
    <div className={className}>
      <div className="flex flex-wrap gap-2">
        {direct.map(option => <button type="button" key={option.value} className={main} onClick={() => onReply({ type: 'DIRECT_INPUT', value: option.value, label: option.label })}>{option.label}</button>)}
        <Link to={documentPath} className={main} onClick={() => onReply({ type: 'DOCUMENT' })}><FileUp className="size-4" />{documentLabel ?? '문서 제출'}</Link>
      </div>
      <div className="mt-2 flex flex-wrap items-center gap-x-0.5 gap-y-1">
        <span className={`mr-1 text-faint ${compact ? 'text-[12px]' : 'text-[13px]'}`}>해당 정보 없음</span>
        {notAvailable.map(reason => <button type="button" key={reason} className={quiet} onClick={() => reason === 'CONFIRMED_NOT_HELD' ? setConfirming(true) : onReply({ type: 'NOT_AVAILABLE', reason })}>{NOT_AVAILABLE_LABEL[reason]}</button>)}
        <span aria-hidden className="mx-1 h-3.5 w-px bg-line-strong" />
        <button type="button" className={quiet} onClick={() => onReply({ type: 'LATER' })}>나중에</button>
      </div>
    </div>
  )
}
