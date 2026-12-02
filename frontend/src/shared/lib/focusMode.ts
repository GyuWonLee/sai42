// 11-10: 초점 테두리는 Tab 키로 옮겨 다닐 때만 보인다.
// Tab을 누르면 <html data-focus-key="tab">을 켜고, 마우스 · 터치로 누르면 끈다.
// 브라우저 기준(:focus-visible)만 쓰면 클릭한 뒤 방향키 · 글자 키만 눌러도 테두리가 생겨서 이 표시로 한 번 더 거른다(global.css).
const root = document.documentElement

window.addEventListener('keydown', (event) => {
  if (event.key === 'Tab') root.dataset.focusKey = 'tab'
}, true)

window.addEventListener('pointerdown', () => {
  delete root.dataset.focusKey
}, true)
