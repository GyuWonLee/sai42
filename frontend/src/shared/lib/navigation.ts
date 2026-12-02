/*
 * 직전 화면 기억하기: 공고 상세의 '뒤로'가 들어온 화면(홈, 공고 목록, 공고 찾기…)으로 돌아가게 한다.
 * Root가 화면이 바뀔 때마다 지금 주소를 적어 두고, 다음 화면은 처음 그릴 때 그 값을 '직전 화면'으로 읽는다.
 */
let current = ''

export const rememberPath = (path: string) => {
  current = path
}
export const lastPath = () => current

const LABELS: [RegExp, string][] = [
  [/^\/home/, '맞춤 공고'],
  [/^\/notices(\?|$)/, '전체 공고'],
  [/^\/search/, '전체 공고'],
  [/^\/prepare/, '참여 준비'],
  [/^\/company/, '회사 정보'],
  [/^\/settings/, '설정'],
  [/^\/documents/, '자료함'],
]

/** 직전 화면 이름. 모르는 곳이면 null */
export const backLabel = (path: string) => LABELS.find(([re]) => re.test(path))?.[1] ?? null
