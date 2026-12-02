import { useEffect, useState } from 'react'
import Modal from '../../../shared/ui/Modal'
import { Button } from '../../../shared/ui/Button'
import { ApiError } from '../../../shared/api/httpClient'
import LegalMarkdown from '../../legal/components/LegalMarkdown'
import { getPolicy, type PolicyDocumentContent } from '../api/policyApi'

/*
 * 서버 약관 본문(API 6.23) 보기. 본문은 마크다운이라 처리방침 화면과 같은 LegalMarkdown으로 그린다(제목 · 목록 · 표 · 굵게 · 링크).
 * 11-12: 자체 변환기가 **굵게**를 글자 그대로 보여 바꿨다
 */
const dateKo = (iso: string) => new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', year: 'numeric', month: 'long', day: 'numeric' }).format(new Date(iso))

export default function PolicyModal({ policyDocumentVersionId, title, onClose }: { policyDocumentVersionId: string; title: string; onClose: () => void }) {
  const [doc, setDoc] = useState<PolicyDocumentContent | null>(null)
  const [failed, setFailed] = useState<string | null>(null)
  useEffect(() => {
    getPolicy(policyDocumentVersionId).then(setDoc).catch((e) => setFailed(e instanceof ApiError ? e.message : '약관을 불러오지 못했습니다.'))
  }, [policyDocumentVersionId])
  return (
    <Modal title={title} onClose={onClose}>
      <div className="modal-scroll overflow-y-auto px-5 py-6 sm:px-7">
        {failed ? <p role="alert" className="text-[15px] text-hot">{failed}</p>
          : !doc ? <p className="text-[15px] text-muted">불러오는 중입니다.</p>
          : <>
            <p className="mb-5 text-[13px] font-medium text-muted">{doc.version} · {dateKo(doc.effectiveAt)}부터 적용</p>
            <div className="policy-modal-body"><LegalMarkdown text={doc.content} /></div>
          </>}
      </div>
      <footer className="border-t border-line px-5 py-4"><Button type="button" onClick={onClose} variant="fill" size="lg" className="w-full">확인</Button></footer>
    </Modal>
  )
}
