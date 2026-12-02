import type { NoticeApiDetail } from '../api/noticeApi'
import type { OriginalAccess } from '../api/noticeExtrasApi'
import { showToast } from '../../../shared/ui/Toast'

/** 나라장터 공고 상세 주소 규칙(원천 bidNtceDtlUrl과 같은 모양). 공고번호와 차수를 둘 다 알 때만 만든다 */
const g2bDetailUrl = (number: string, order: string) =>
  `https://www.g2b.go.kr/link/PNPE027_01/single/?bidPbancNo=${encodeURIComponent(number)}&bidPbancOrd=${encodeURIComponent(order)}`

/**
 * 원문(11-12, 11-13): 이 공고 나라장터 화면으로 가는 링크 + 직접 찾을 때 쓰는 검색 정보.
 * 링크는 원문 주소(source)가 있으면 그것, 없으면 공고번호 · 차수로 만든 주소. 차수를 모르면 다른 차수로 갈 수 있어 지어내지 않고 나라장터 첫 화면으로 보낸다.
 * 링크가 열리지 않을 때를 위해 공고번호 · 차수 · 공고명 · 기관을 남기고 공고번호는 복사할 수 있게 둔다
 */
export default function NoticeOriginalReference({ access, notice, source }: {
  access: Pick<OriginalAccess, 'bidNoticeNumber' | 'noticeOrder' | 'title' | 'organization'> | null
  notice: Pick<NoticeApiDetail, 'bidNoticeNumber' | 'currentOrder' | 'title' | 'organization'>
  source?: string | null
}) {
  const number = (access?.bidNoticeNumber ?? notice.bidNoticeNumber)?.trim() || null
  const order = (access?.noticeOrder ?? notice.currentOrder)?.trim() || null
  const href = source || (number && order ? g2bDetailUrl(number, order) : null)
  const fields = [
    ['공고번호', number], ['차수', order],
    ['공고명', access?.title ?? notice.title], ['기관', access?.organization ?? notice.organization],
  ]
  async function copyNumber() {
    if (!number) return
    try { await navigator.clipboard.writeText(number); showToast('공고번호를 복사했습니다.') }
    catch { showToast('공고번호를 선택해 복사해 주세요.') }
  }
  return <section className="notice-original-reference" aria-labelledby="notice-g2b-title">
    <h2 id="notice-g2b-title" className="notice-scene-title">원문</h2>
    <a className="notice-original-reference-link" href={href ?? 'https://www.g2b.go.kr/'} target="_blank" rel="noopener noreferrer">{href ? '이 공고 나라장터에서 열기' : '나라장터 열기'}</a>
    <div className="notice-original-reference-heading">
      <strong>나라장터에서 직접 찾을 때</strong>
      {number && <button type="button" onClick={() => void copyNumber()}>공고번호 복사</button>}
    </div>
    <dl>{fields.map(([label, value]) => <div key={label}><dt>{label}</dt><dd>{value?.trim() || '확인 필요'}</dd></div>)}</dl>
  </section>
}
