import { AnimatePresence } from 'motion/react'
import { ChevronRight } from 'lucide-react'
import { useEffect, useRef, useState } from 'react'
import Modal from '../../../shared/ui/Modal'
import { Button } from '../../../shared/ui/Button'
import type { SignupConsents } from '../lib/signupConsent'
import type { PolicyDocument } from '../api/policyApi'
import PolicyModal from './PolicyModal'
import { Link as RouterLink } from 'react-router'

/** 처리방침은 동의받는 문서가 아니라 체크 없이 열람 링크만 둔다(BE1 11-11). 새 탭이라 가입 중 입력이 남는다 */
function PrivacyNote() {
  return <p className="mt-2 text-[14px] leading-relaxed text-muted">개인정보를 어떻게 처리하는지는 <RouterLink to="/privacy" target="_blank" rel="noopener" className="privacy-link underline">개인정보처리방침</RouterLink>에서 볼 수 있습니다.</p>
}

// Product review drafts. Replace with approved policies and operator details before production.
const POLICIES = [
  {
    id: 'service', title: '서비스 이용약관', required: true,
    sections: [
      { title: '서비스 이용', text: '사이42는 회사 정보와 공고를 바탕으로 맞춤 공고 탐색, 참여 자격 검토, 서류 준비를 돕습니다. 회원은 본인이 이용 권한을 가진 회사 정보와 자료를 등록해야 합니다.' },
      { title: '추천과 검토 결과', text: '추천과 검토 결과는 확인된 정보와 제공된 자료를 기준으로 합니다. 공고 분석과 검토는 자동 규칙으로 이루어지며, 운영자가 공고마다 확인한 결과가 아닙니다. 공고의 최종 신청 조건, 일정과 제출 내용은 발주기관의 원문을 확인해야 하며, 추천이 선정이나 계약을 보장하지는 않습니다.' },
      { title: '자료와 계정 관리', text: '회원은 계정을 안전하게 관리하고, 등록한 정보가 변경되면 수정해야 합니다. 다른 사람의 권리를 침해하거나 이용 권한이 없는 자료를 등록할 수 없습니다.' },
      { title: '작성과 제출', text: '대화를 바탕으로 정리한 공고 준비 메모는 회원이 확인한 후 활용합니다. 서류를 준비하는 것만으로 발주기관에 신청하거나 제출되지는 않습니다.' },
    ],
  },
  {
    id: 'privacy', title: '개인정보 수집·이용', required: true,
    sections: [
      { title: '수집 항목', text: '이름, 아이디, 비밀번호, 이메일과 가입 과정에서 입력한 회사 정보를 수집합니다.' },
      { title: '이용 목적', text: '회원 가입과 로그인, 기업 확인, 맞춤 공고 제공, 문의 응대와 서비스 이용에 필요한 안내에 사용합니다.' },
      { title: '보유 기간', text: '회원 탈퇴 시까지 보유합니다. 관계 법령에 따라 보관해야 하는 정보는 해당 기간 동안 분리 보관합니다.' },
      { title: '동의 거부', text: '개인정보 수집·이용에 동의하지 않을 수 있습니다. 다만 계정 생성과 서비스 제공에 필요한 정보이므로 동의하지 않으면 회원가입을 진행할 수 없습니다.' },
    ],
  },
  {
    id: 'updates', title: '서비스 소식 이메일 수신', required: false,
    sections: [
      { title: '받는 내용', text: '새로운 서비스 기능, 활용 안내와 이벤트 소식을 가입한 이메일로 받습니다.' },
      { title: '이용 항목과 기간', text: '이메일을 소식 발송에 이용하며, 동의 철회 또는 회원 탈퇴 시까지 보유합니다.' },
      { title: '선택 동의', text: '동의하지 않아도 회원가입과 모든 서비스를 이용할 수 있습니다. 가입 후 설정에서 언제든 수신 동의를 변경할 수 있습니다. 공고 알림 기능의 제공 여부는 설정에서 확인할 수 있습니다.' },
    ],
  },
] as const

export default function SignupConsent({ value, onChange }: { value: SignupConsents; onChange: (value: SignupConsents) => void }) {
  const [opened, setOpened] = useState<keyof SignupConsents | null>(null)
  const all = value.service && value.privacy && value.updates
  const some = value.service || value.privacy || value.updates
  const allInput = useRef<HTMLInputElement>(null)
  const heading = useRef<HTMLHeadingElement>(null)
  useEffect(() => { if (allInput.current) allInput.current.indeterminate = some && !all }, [some, all])
  useEffect(() => { heading.current?.focus({ preventScroll: true }) }, [])
  const policy = POLICIES.find(item => item.id === opened)

  return <>
    <h1 ref={heading} tabIndex={-1} className="page-title">서비스 이용을 위한 동의</h1>
    <fieldset className="signup-consents mt-6">
      <legend className="sr-only">회원가입 약관 동의</legend>
      <label className="consent-all">
        <input ref={allInput} type="checkbox" checked={all} onChange={event => onChange({ service: event.target.checked, privacy: event.target.checked, updates: event.target.checked })} />
        <span><strong>전체 동의</strong><small>선택 항목 포함</small></span>
      </label>
      <div className="consent-items">
        {POLICIES.map(item => <div key={item.id} className="consent-row">
          <label>
            <input type="checkbox" checked={value[item.id]} onChange={event => onChange({ ...value, [item.id]: event.target.checked })} />
            <span><span className={item.required ? 'consent-required' : 'consent-optional'}>{item.required ? '[필수]' : '[선택]'}</span> {item.title}</span>
          </label>
          <button type="button" onClick={() => setOpened(item.id)} aria-label={`${item.title} 내용 보기`} aria-haspopup="dialog"><ChevronRight className="size-[18px]" aria-hidden /></button>
        </div>)}
      </div>
      <p className="mt-3 text-[14px] leading-relaxed text-muted">선택 항목은 동의하지 않아도 서비스를 이용할 수 있습니다.</p>
      <PrivacyNote />
    </fieldset>
    <AnimatePresence>{policy && <Modal key={policy.id} title={policy.title} onClose={() => setOpened(null)}>
      <div className="modal-scroll overflow-y-auto px-5 py-6 sm:px-7">
        <p className="mb-5 text-[13px] font-medium text-muted">약관 초안 · 2026년 10월 23일</p>
        <div className="space-y-6">{policy.sections.map(section => <section key={section.title}>
          <h3 className="text-[16px] font-semibold">{section.title}</h3>
          <p className="mt-2 text-[15px] leading-[1.8] text-muted">{section.text}</p>
        </section>)}</div>
      </div>
      <footer className="border-t border-line px-5 py-4"><Button type="button" onClick={() => setOpened(null)} variant="fill" size="lg" className="w-full">확인</Button></footer>
    </Modal>}</AnimatePresence>
  </>
}

/**
 * 서버 약관(API 6.23, 11-10): 지금 적용 중인 버전을 받아 그 목록으로 동의를 받는다. 고른 버전 ID를 가입 요청에 보낸다.
 * 필수 여부는 서버 값(required)을 따른다. 약관이 아직 하나도 없으면 가입 화면은 위 초안(SignupConsent)을 쓴다
 */
export function ServerSignupConsent({ policies, agreed, onChange }: { policies: PolicyDocument[]; agreed: string[]; onChange: (ids: string[]) => void }) {
  const [opened, setOpened] = useState<PolicyDocument | null>(null)
  const ids = policies.map(p => p.policyDocumentVersionId)
  const all = ids.every(id => agreed.includes(id))
  const some = ids.some(id => agreed.includes(id))
  const hasOptional = policies.some(p => !p.required)
  const allInput = useRef<HTMLInputElement>(null)
  const heading = useRef<HTMLHeadingElement>(null)
  useEffect(() => { if (allInput.current) allInput.current.indeterminate = some && !all }, [some, all])
  useEffect(() => { heading.current?.focus({ preventScroll: true }) }, [])
  const toggle = (id: string, on: boolean) => onChange(on ? [...agreed.filter(a => a !== id), id] : agreed.filter(a => a !== id))

  return <>
    <h1 ref={heading} tabIndex={-1} className="page-title">서비스 이용을 위한 동의</h1>
    <fieldset className="signup-consents mt-6">
      <legend className="sr-only">회원가입 약관 동의</legend>
      <label className="consent-all">
        <input ref={allInput} type="checkbox" checked={all} onChange={event => onChange(event.target.checked ? ids : [])} />
        <span><strong>전체 동의</strong>{hasOptional && <small>선택 항목 포함</small>}</span>
      </label>
      <div className="consent-items">
        {policies.map(item => <div key={item.policyDocumentVersionId} className="consent-row">
          <label>
            <input type="checkbox" checked={agreed.includes(item.policyDocumentVersionId)} onChange={event => toggle(item.policyDocumentVersionId, event.target.checked)} />
            <span><span className={item.required ? 'consent-required' : 'consent-optional'}>{item.required ? '[필수]' : '[선택]'}</span> {item.title}</span>
          </label>
          <button type="button" onClick={() => setOpened(item)} aria-label={`${item.title} 내용 보기`} aria-haspopup="dialog"><ChevronRight className="size-[18px]" aria-hidden /></button>
        </div>)}
      </div>
      {hasOptional && <p className="mt-3 text-[14px] leading-relaxed text-muted">선택 항목은 동의하지 않아도 서비스를 이용할 수 있습니다.</p>}
      <PrivacyNote />
    </fieldset>
    <AnimatePresence>{opened && <PolicyModal key={opened.policyDocumentVersionId} policyDocumentVersionId={opened.policyDocumentVersionId} title={opened.title} onClose={() => setOpened(null)} />}</AnimatePresence>
  </>
}

/**
 * 서버 약관 목록을 받는 중이거나 못 받았을 때. 초안 체크박스로 대신하지 않는다(동의한 버전 ID가 없으면 서버가 가입을 거절한다)
 */
export function PolicyLoadState({ failed, onRetry }: { failed: boolean; onRetry: () => void }) {
  return <>
    <h1 className="page-title">서비스 이용을 위한 동의</h1>
    {failed ? (
      <div role="alert" className="mt-6">
        <p className="text-[15px] leading-relaxed">약관을 불러오지 못했습니다. 약관에 동의해야 가입할 수 있습니다.</p>
        <Button type="button" onClick={onRetry} variant="line" size="md" className="mt-4">다시 불러오기</Button>
      </div>
    ) : <p role="status" className="mt-6 text-[15px] text-muted">약관을 불러오는 중입니다.</p>}
  </>
}
