import type { NoticeKind } from '../lib/preNoticePresentation'
import { NoticePreviewLabel } from './NoticeApiState'

export function BidNoticeHead() {
  return <thead><tr className="notice-head">
    <th scope="col" className="bid-issuer">발주<wbr />기관</th>
    <th scope="col" className="bid-title">공고명</th>
    <th scope="col" className="bid-analysis">적합 분석 / 결과</th>
    <th scope="col" className="bid-budget">추정<wbr />가격</th>
    <th scope="col" className="bid-state">공고 상태</th>
    <th scope="col" className="bid-due">마감 일시</th>
    <th scope="col" className="bid-save"><span className="sr-only">저장</span></th>
  </tr></thead>
}

export default function NoticeListHead({ kind, preview }: { kind: NoticeKind; preview: boolean }) {
  return <div className="notice-list-head">
    {kind === 'bid' && preview && <NoticePreviewLabel />}
    {kind === 'bid' ? <div className="notice-bid-table" aria-hidden="true"><table><BidNoticeHead /></table></div>
      : <div className="pre-notice-table"><div className="notice-head" aria-hidden>{kind === 'pre-spec'
          ? <><span>사전규격</span><span>배정예산</span><span>의견등록 마감</span><span>본공고</span></>
          : <><span>발주계획</span><span>발주 예정</span><span>총액</span><span>본공고</span></>}</div></div>}
  </div>
}
