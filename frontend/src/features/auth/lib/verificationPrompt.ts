/*
 * 회사 확인 권하기 창(components/VerifyPrompt)을 여는 길. store가 잠긴 기능을 막을 때 부르므로
 * 화면 파일을 끌어오지 않게 여기에 따로 둔다(store ↔ 화면 순환 방지)
 */
let listener: ((what: string) => void) | null = null

/** 잠긴 기능 이름(예: '공고 저장')을 넘기면 창을 띄운다 */
export function showVerifyPrompt(what = '') {
  listener?.(what)
}
export function listenVerifyPrompt(next: ((what: string) => void) | null) {
  listener = next
}
