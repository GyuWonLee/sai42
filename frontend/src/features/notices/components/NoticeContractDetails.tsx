import { formatNoticeDate, type NoticeApiDetail } from '../api/noticeApi'
import { NoticeAmountText } from './NoticeApiState'
import { noticeJointContractFacts } from '../lib/noticeJointContract'
import NoticeRestrictions from './NoticeRestrictions'

/** Source notice facts remain separate from the company's qualification verdict. */
export default function NoticeContractDetails({ notice }: { notice: NoticeApiDetail }) {
  const facts = [
    { label: '계약방법', value: notice.basicSummary?.contractMethod },
    { label: '제출방식', value: notice.basicSummary?.submissionMethod },
    ...noticeJointContractFacts(notice.jointContract),
  ].filter(fact => fact.value?.trim())
  return <div data-reading-scene="입찰 정보" className="notice-contract-reading">
    {!!facts.length && <section className="notice-contract-scene">
      <h2>입찰·계약 조건</h2>
      <dl className="notice-contract-grid">{facts.map(fact => <div key={fact.label}><dt>{fact.label}</dt><dd>{fact.value}</dd></div>)}</dl>
    </section>}
    {!!notice.baseAmounts?.length && <section className="notice-contract-scene" data-reading-block>
      <h2>기초금액</h2>
      <div className="notice-base-amounts">{notice.baseAmounts.map((item, index) => <section key={`${item.classificationNo}:${index}`} data-reading-block>
        <header><span>{item.classificationNo ? `${item.classificationNo} 분류` : '기초금액'}</span><strong><NoticeAmountText amount={item.amount} /></strong></header>
        {!item.amount && item.raw && <p className="notice-source-text">{item.raw}</p>}
        <dl>{item.openedAt && <div><dt>공개 일시</dt><dd>{formatNoticeDate(item.openedAt)}</dd></div>}
          {item.reservePriceRange && (item.reservePriceRange.minRate != null || item.reservePriceRange.maxRate != null) && <div><dt>예비가격 범위</dt><dd>{item.reservePriceRange.minRate != null ? `${item.reservePriceRange.minRate}%` : '확인 필요'} ~ {item.reservePriceRange.maxRate != null ? `${item.reservePriceRange.maxRate}%` : '확인 필요'}</dd></div>}
        </dl>
      </section>)}</div>
    </section>}
    <section className="notice-contract-scene"><NoticeRestrictions restrictions={notice.restrictions ?? []} originalUrl={notice.originalUrl} showOriginalLink={false} /></section>
  </div>
}
