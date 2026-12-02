import { useParams } from 'react-router'
import NoticeApiDetail from './NoticeApiDetailPage'

/**
 * 공고 상세 주소(/notices/:id). 시연(dev:demo)과 서버 모두 같은 화면(NoticeApiDetail) 하나로 그린다(11-11).
 * 시연 공고(n1…)도 공고 상세 API로 받고, 요청은 가짜 서버가 예시 데이터로 답한다
 */
export default function NoticeDetailDesign() {
  const { id } = useParams()
  return <NoticeApiDetail key={id} noticeId={id ?? ''} />
}
