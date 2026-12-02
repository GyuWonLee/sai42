import '../styles/preparation.css'
import ServerPreparationPage from './ServerPreparationPage'

/** 참여 준비(11-11): 시연 · 서버 모두 이 화면 하나. 시연은 가짜 서버(api/demoPreparationServer)가 같은 응답을 준다 */
export default function Prepare() {
  return <ServerPreparationPage />
}
