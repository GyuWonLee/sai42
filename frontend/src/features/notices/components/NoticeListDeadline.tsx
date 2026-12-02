import { NOTICE_API_STATUS_LABEL, formatNoticeDate, noticeDeadlineLabel, type NoticeListItem } from '../api/noticeApi'

export default function NoticeListDeadline({ notice }: { notice: Pick<NoticeListItem, 'status' | 'representativeDeadline'> }) {
  const deadline = notice.representativeDeadline
  return <>
    <td className="bid-state">
      <strong className="notice-row-state" data-state={notice.status}>{NOTICE_API_STATUS_LABEL[notice.status]}</strong>
    </td>
    <td className="bid-due"><div className="notice-deadline-cell">
      {deadline ? <>
        <span className="notice-deadline-kind" data-standard={deadline.type === 'BID_CLOSE' && !deadline.provisional || undefined}>
          {noticeDeadlineLabel(deadline)}{deadline.provisional && <em>잠정</em>}
        </span>
        <time dateTime={deadline.at}>{formatNoticeDate(deadline.at)}</time>
      </> : <span>마감 확인 필요</span>}
    </div></td>
  </>
}
