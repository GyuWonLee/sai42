import privacy20261111 from '../content/privacy-2026-11-11.md?raw'

/*
 * 개인정보 처리방침 버전(BE1 11-11 요청). 처리방침은 동의받는 문서가 아니라 공개 문서라 서버가 내려주지 않고 화면에 둔다.
 * 개정하면 새 파일을 content에 넣고 이 목록 맨 앞에 추가한다. 옛 버전은 지우지 않고 /privacy/{시행일}로 계속 볼 수 있게 한다
 */
export type PrivacyVersion = { effective: string; label: string; content: string }

export const PRIVACY_VERSIONS: PrivacyVersion[] = [
  { effective: '2026-11-11', label: '2026년 11월 11일', content: privacy20261111 },
]

export const CURRENT_PRIVACY = PRIVACY_VERSIONS[0]
