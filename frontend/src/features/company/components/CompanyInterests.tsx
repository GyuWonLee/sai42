import { useEffect, useState } from 'react'
import { companyIdOf } from '../../../shared/api/companyScope'
import { AnimatePresence } from 'motion/react'
import Modal from '../../../shared/ui/Modal'
import { RECORD_FIELDS } from '../../notices/data/notices'
import { hasTechField, interestGroups } from '../data/businessFields'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { showToast } from '../../../shared/ui/Toast'
import { ApiError } from '../../../shared/api/httpClient'
import { putCompanyInterests } from '../api/interestApi'
import { btn } from '../../../shared/ui/controlStyles'
import { Button } from '../../../shared/ui/Button'
import { CheckBox } from '../../../shared/ui/Field'

/** 칩에서 빼는 분야: 예시 회사는 계약 이력에서 찾은 분야(RECORD_FIELDS)가 따로 있어 고르지 않는다. 새로 가입한 회사 · 서버 계정은 모두 고른다 */
export const recordFieldsOf = (user: { example?: boolean } | null | undefined) => (user && user.example !== false ? RECORD_FIELDS : [])

/**
 * 관심 분야 저장. 서버 계정은 PUT /interests로 목록 전체를 보내고 받은 목록으로 맞춘다(바뀌었으면 재분석 안내).
 * 돌려주는 값: 실패한 이유(서버 문장), 성공이면 null
 */
export function useSaveInterests() {
  const { user, setFields, loadFields } = useStore()
  return async (next: string[]): Promise<string | null> => {
    // 회사 ID는 데이터 통로가 정한다(시연이면 가짜 서버가 예시 저장소에 저장). 회사 연결 전이면 이 화면에만 둔다
    const companyId = companyIdOf(user)
    if (!companyId) { setFields(next); return null }
    try {
      const saved = await putCompanyInterests(companyId, next)
      loadFields(saved.fields, saved.meta)
      if (saved.changed) showToast('관심 분야를 저장했습니다. 바뀐 분야로 분석을 다시 하고 있습니다.')
      return null
    } catch (error) {
      return error instanceof ApiError ? error.message : '관심 분야를 저장하지 못했습니다. 다시 시도해 주십시오.'
    }
  }
}

/** 관심 분야 고르기: 묶음 이름 아래에 네모 버튼. 고르면 남색으로 칠할 뿐 체크 표시는 붙이지 않는다(너비가 바뀌지 않게). 홈·가입·회사 정보에서 같은 모양으로 쓴다 */
export function InterestChips({ picked, onToggle, compact = false }: { picked: string[]; onToggle: (v: string) => void; compact?: boolean }) {
  const [expanded, setExpanded] = useState(false)
  const { user } = useStore()
  const all = interestGroups(recordFieldsOf(user))
  const groups = compact && !expanded ? all.filter((group, index) => index < 2 || group.fields.some(field => picked.includes(field))) : all
  return (
    <div className="space-y-4">
      {groups.map((g) => (
        <div key={g.group}>
          <p className="text-[13px] text-faint">{g.group}</p>
          <div className="mt-1.5 flex flex-wrap gap-2">
            {g.fields.map((f) => {
              const on = picked.includes(f)
              return (
                <button
                  key={f}
                  type="button"
                  aria-pressed={on}
                  onClick={() => onToggle(f)}
                  className={`inline-flex min-h-10 items-center gap-1.5 rounded-xl border px-3.5 py-2 text-[14px] font-semibold transition-colors ${on ? 'border-indigo bg-indigo text-white' : 'border-line bg-white text-ink hover:border-ink'}`}
                >
                  {f}
                </button>
              )
            })}
          </div>
        </div>
      ))}
      {compact && <button type="button" aria-expanded={expanded} className="min-h-10 text-sm font-medium text-muted underline underline-offset-4" onClick={() => setExpanded(!expanded)}>{expanded ? '분야 접기' : '다른 분야도 보기'}</button>}
    </div>
  )
}

/**
 * 관심 분야: 고른 분야는 작은 회색 글씨로 늘어놓고 옆에 '바꾸기'. 고르기는 '설정하기'·'바꾸기'를 눌러 여는 창에서만.
 * 아직 고른 게 없으면 한 줄 안내와 '관심 분야 설정하기' 버튼만 둔다. 홈(관심 분야)과 회사 정보(분야 탭)에서 같이 쓴다
 */
export function InterestPicker({ showLabel = true, compact = false }: { showLabel?: boolean; compact?: boolean }) {
  const { fields, user } = useStore()
  const save = useSaveInterests()
  // 관심 분야는 회사에 연결된 회원이면 바꾼다(11-05 BE: 일반 회원도 변경). 관리자 후보 · 승인 대기는 보기만 한다
  const admin = useAccess().status === 'verified'
  const kept = fields.filter((f) => recordFieldsOf(user).includes(f))
  const interests = fields.filter((f) => !kept.includes(f))
  const [open, setOpen] = useState(false)

  return (
    <>
      {compact ? (
        admin ? <button type="button" onClick={() => setOpen(true)} className={`${btn.text} interest-picker-action`}>
          관심 분야 {interests.length === 0 ? '설정' : '수정'}
        </button> : null
      ) : interests.length === 0 ? (
        <div className="mb-5 flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-line bg-white px-5 py-4">
          <p className="text-[14px] text-muted">{admin ? '관심 분야를 고르면 그 분야 공고를 여기에 모아 드립니다.' : '관심 분야는 회사 확인을 마친 회원이 정합니다. 정해지면 그 분야 공고를 여기에 모아 드립니다.'}</p>
          {admin && <Button type="button" onClick={() => setOpen(true)} variant="line" size="md">
            관심 분야 설정하기
          </Button>}
        </div>
      ) : (
        // 고른 분야는 눈에 띄지 않게 작은 회색 글씨 한 줄로(넘치면 말줄임). 바꾸는 건 '바꾸기' 창에서
        <p className="mb-3 flex h-5 items-center gap-2 text-[13px] text-faint">
          <span className="min-w-0 truncate">
            {showLabel && <span className="mr-1.5">관심 분야</span>}
            {interests.join(' · ')}
          </span>
          {admin ? <button type="button" onClick={() => setOpen(true)} className={`${btn.text} shrink-0 text-[13px]`}>
            관심 분야 수정
          </button> : <span className="shrink-0">· 회사 확인을 마치면 바꿀 수 있습니다</span>}
        </p>
      )}
      <AnimatePresence>{open && (
        <InterestModal
          initial={interests}
          kept={kept}
          onClose={() => setOpen(false)}
          onSave={async (picked) => {
            const failed = await save([...kept, ...picked])
            if (!failed) setOpen(false)
            return failed
          }}
        />
      )}</AnimatePresence>
    </>
  )
}

/**
 * 관심 분야 바로 고르기(11-03): 회사 정보 '관심 분야' 탭은 '관심 분야 수정' 창을 열지 않고 창 안의 분야 칩을 탭에 바로 펼쳐 둔다.
 * 고른 것은 '저장'을 눌러야 반영되고, 바꾼 게 있을 때만 '되돌리기' · '저장'이 살아난다. 저장 규칙은 창과 같다(기술 분야 하나 이상)
 */
export function InterestInline() {
  const { fields, user } = useStore()
  const save = useSaveInterests()
  const kept = fields.filter((f) => recordFieldsOf(user).includes(f))
  const saved = fields.filter((f) => !kept.includes(f))
  const [picked, setPicked] = useState(saved)
  // 서버 저장 중 · 서버가 거절한 이유(저장 줄에 한 줄)
  const [pending, setPending] = useState(false)
  const [failed, setFailed] = useState<string | null>(null)
  // 서버에서 받은 목록이 바뀌면(로그인 · 저장 뒤) 고르던 것을 그 목록으로 맞춘다
  const savedKey = saved.join('|')
  useEffect(() => { setPicked(saved) }, [savedKey]) // eslint-disable-line react-hooks/exhaustive-deps
  const changed = picked.length !== saved.length || picked.some((f) => !saved.includes(f))
  const techOk = hasTechField([...kept, ...picked])
  const toggle = (v: string) => { setFailed(null); setPicked(picked.includes(v) ? picked.filter((x) => x !== v) : [...picked, v]) }
  const groups = interestGroups(recordFieldsOf(user))
  const everyField = groups.flatMap((g) => g.fields)
  const allOn = everyField.every((f) => picked.includes(f))
  const submit = async () => { setPending(true); setFailed(await save([...kept, ...picked])); setPending(false) }
  // 11-05: 회사 정보 탭 안에서는 고른 단추 · 저장 단추 색을 다른 탭과 같은 남색(#23284a)으로(.company-interest, design-system.css)
  return (
    <div className="company-interest" data-company-editing={changed || pending || undefined}>
      {/* 11-05: 다른 회사 정보 탭처럼 왼쪽에 묶음 이름, 오른쪽에 분야 단추(묶음 사이는 같은 가는 선) */}
      <div className="company-groups">
        {groups.map((g) => (
          <section key={g.group} className="company-group">
            <header className="company-group-head"><h3>{g.group}</h3></header>
            <div className="flex min-w-0 flex-wrap gap-2">
              {g.fields.map((f) => <button key={f} type="button" aria-pressed={picked.includes(f)} onClick={() => toggle(f)}>{f}</button>)}
            </div>
          </section>
        ))}
      </div>
      <div className="mt-6 flex flex-wrap items-center justify-between gap-3 border-t border-line pt-4">
        <span className="flex items-center gap-3">
          <button type="button" onClick={() => setPicked(allOn ? [] : everyField)} className="inline-flex items-center gap-2 text-[14px] font-semibold text-ink">
            <CheckBox on={allOn} />
            전체 선택
          </button>
          <span className={`text-[13px] tabular-nums ${techOk ? 'text-muted' : 'text-amber'}`}>{techOk ? `${picked.length}개 골랐습니다` : '기술 분야를 하나 이상 골라 주십시오'}</span>
        </span>
        {/* 11-09: items-center로 두 단추가 서로 키를 늘리지 않게(예전엔 되돌리기 40px에 맞춰 저장도 늘어났다) */}
        <div className="flex items-center gap-2">
          {changed && <button type="button" onClick={() => { setFailed(null); setPicked(saved) }} className="company-interest-revert">되돌리기</button>}
          <button type="button" disabled={!changed || !techOk || pending} onClick={() => void submit()} className="company-interest-save">{pending ? '저장 중' : '저장'}</button>
        </div>
      </div>
      {failed && <p role="alert" className="mt-3 text-right text-[13px] text-hot">{failed}</p>}
    </div>
  )
}

/** 관심 분야 고르는 창: 고른 것은 '저장'을 눌러야 반영된다. 바깥을 누르거나 Esc를 누르면 그대로 닫힌다 */
// 저장하는 목록 전체(실적에서 온 분야 kept 포함)에 기술 분야가 하나 이상 있어야 한다(PUT /interests, 422)
// onSave: 실패한 이유를 돌려주면 창을 닫지 않고 아래에 보인다(null이면 성공)
function InterestModal({ initial, kept, onClose, onSave }: { initial: string[]; kept: string[]; onClose: () => void; onSave: (picked: string[]) => Promise<string | null> }) {
  const { user } = useStore()
  const [picked, setPicked] = useState(initial)
  const [pending, setPending] = useState(false)
  const [failed, setFailed] = useState<string | null>(null)
  const techOk = hasTechField([...kept, ...picked])
  const toggle = (v: string) => { setFailed(null); setPicked(picked.includes(v) ? picked.filter((x) => x !== v) : [...picked, v]) }
  // 전체 선택: 이미 다 골랐으면 같은 자리에서 전체 해제
  const everyField = interestGroups(recordFieldsOf(user)).flatMap((g) => g.fields)
  const allOn = everyField.every((f) => picked.includes(f))
  const submit = async () => { setPending(true); setFailed(await onSave(picked)); setPending(false) }
  return <Modal title="관심 분야 설정" onClose={onClose}>
        <div className="modal-scroll px-6 py-5">
          <InterestChips picked={picked} onToggle={toggle} />
          {failed && <p role="alert" className="mt-4 text-[13px] text-hot">{failed}</p>}
        </div>
        <footer className="modal-actions flex flex-wrap items-center justify-between gap-3 border-t border-line px-6 py-4">
          <span className="flex items-center gap-3">
            <button type="button" onClick={() => setPicked(allOn ? [] : everyField)} className="inline-flex items-center gap-2 text-[14px] font-semibold text-ink">
              <CheckBox on={allOn} />
              전체 선택
            </button>
            <span className={`text-[13px] tabular-nums ${techOk ? 'text-muted' : 'text-amber'}`}>{techOk ? `${picked.length}개 골랐습니다` : '기술 분야를 하나 이상 골라 주십시오'}</span>
          </span>
          <div className="flex gap-2">
            <Button type="button" onClick={onClose} variant="line" size="md">
              취소
            </Button>
            <Button type="button" disabled={!techOk || pending} onClick={() => void submit()} variant="fill" size="md">
              {pending ? '저장 중' : '저장'}
            </Button>
          </div>
        </footer>
  </Modal>
}
