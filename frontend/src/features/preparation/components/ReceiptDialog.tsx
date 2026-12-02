import { useState } from 'react'
import type { Notice } from '../../notices/data/notices'
import { useStore } from '../../../app/store'
import { validateReceipt, type Receipt } from '../../chat/model/conversation'
import Modal from '../../../shared/ui/Modal'
import { input } from '../../../shared/ui/controlStyles'
import { Button } from '../../../shared/ui/Button'
import { receiptLabel } from '../lib/preparation'

export default function ReceiptDialog({ notice, onClose, onSaved }: { notice: Notice; onClose: () => void; onSaved: () => void }) {
  const { receipts, recordReceipt } = useStore()
  const today = new Date().toLocaleDateString('sv-SE', { timeZone: 'Asia/Seoul' })
  const [draft, setDraft] = useState<Receipt>(receipts[notice.id] ?? { date: today, number: '', note: '' }), [error, setError] = useState('')
  return <Modal title={receiptLabel(notice)} onClose={onClose}><form onSubmit={event => { event.preventDefault(); const issue = validateReceipt(draft, today); if (issue) { setError(issue); return } recordReceipt(notice.id, { ...draft, number: draft.number.trim(), note: draft.note.trim() }); onSaved() }}>
    <div className="modal-scroll space-y-5 px-5 py-5"><p className="font-semibold">{notice.title}</p><p className="text-sm text-muted">기관에 접수한 내용을 직접 기록합니다.</p><label className="block text-sm font-semibold">접수일<input required type="date" max={today} value={draft.date} onChange={event => setDraft({ ...draft, date: event.target.value })} className={`${input} mt-2`} /></label><label className="block text-sm font-semibold">접수번호 <span className="font-normal text-muted">선택</span><input maxLength={100} value={draft.number} onChange={event => setDraft({ ...draft, number: event.target.value })} className={`${input} mt-2`} /></label><label className="block text-sm font-semibold">메모<textarea maxLength={1000} rows={3} value={draft.note} onChange={event => setDraft({ ...draft, note: event.target.value })} className="form-textarea mt-2" /></label>{error && <p role="alert" className="text-sm text-hot">{error}</p>}</div>
    <footer className="flex justify-end gap-2 border-t border-line p-4"><Button type="button" variant="line" size="md" onClick={onClose}>취소</Button><Button type="submit" variant="fill" size="md">기록 저장</Button></footer>
  </form></Modal>
}
