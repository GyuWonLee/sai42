/**
 * 서버 모드(npm run dev)에서 아직 API를 붙이지 않은 자리(11-06).
 * 시연 데이터를 보여 주지 않고 비워 두되, 연결할 일이 남았다는 것을 점선 상자로 남긴다.
 * API를 붙이면 이 상자를 지우고 실제 데이터를 넣는다. 시연 모드(npm run dev:demo)에서는 쓰지 않는다
 */
export default function NotConnected({ title, api, className = '' }: { title: string; api: string; className?: string }) {
  return (
    <div className={`not-connected ${className}`} data-not-connected={api}>
      <p className="not-connected-title">{title}</p>
      <p className="not-connected-desc">아직 서버와 연결하지 않았습니다 · {api}</p>
    </div>
  )
}
