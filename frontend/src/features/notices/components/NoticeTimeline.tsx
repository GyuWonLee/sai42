/**
 * 공고 일정표(11-10): 날짜 · 내용 · 상태 세 칸. 지난 일정은 흐리게 '지남', 마감 줄은 굵게 'D-n'.
 * 날짜는 「10. 26. (월)」처럼 숫자 폭을 맞추고 요일을 붙인다. 예시 · 서버 공고 화면이 함께 쓴다(날짜는 ms 값).
 */
export type TimelineEvent = { at: number; label: string }
const DAY = 86_400_000
const WEEK = ['일', '월', '화', '수', '목', '금', '토']
const dateText = (at: number) => { const d = new Date(at); return `${d.getMonth() + 1}. ${d.getDate()}. (${WEEK[d.getDay()]})` }
const dayOf = (at: number) => { const d = new Date(at); return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime() }

export default function NoticeTimeline({ events, deadline, today }: { events: TimelineEvent[]; deadline: TimelineEvent | null; today: number }) {
  const rows = [...events.filter(event => !deadline || event.at !== deadline.at || event.label !== deadline.label), ...(deadline ? [deadline] : [])].sort((a, b) => a.at - b.at)
  if (!rows.length) return <p className="notice-timeline-empty">세부 일정이 제공되지 않았습니다. 원문을 확인해 주세요.</p>
  const base = dayOf(today)
  return <table className="notice-timeline">
    <caption className="sr-only">공고 일정</caption>
    <tbody>{rows.map(row => {
      const left = Math.round((dayOf(row.at) - base) / DAY)
      const isDeadline = row === deadline
      const status = left < 0 ? '지남' : left === 0 ? '오늘' : `D-${left}`
      return <tr key={row.at + row.label} data-past={left < 0 || undefined} data-deadline={isDeadline || undefined} data-urgent={isDeadline && left >= 0 && left <= 5 || undefined}>
        <td className="notice-timeline-date"><time dateTime={new Date(row.at).toISOString()}>{dateText(row.at)}</time></td>
        <td>{row.label}</td>
        <td className="notice-timeline-status">{status}</td>
      </tr>
    })}</tbody>
  </table>
}
