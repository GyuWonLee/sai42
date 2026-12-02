// 11-12: 브라우저 기본 입력 오류 말풍선('이 입력란을 작성하세요', 이메일 형식 등) 대신 사이42 모양 안내를 칸 바로 아래에 띄운다.
// 폼마다 고치지 않고 한곳에서: 제출할 때 브라우저가 보내는 invalid 이벤트를 가로채 기본 말풍선을 막고(preventDefault),
// 처음 걸린 칸 하나에만 안내를 띄운 뒤 그 칸으로 초점을 옮긴다. 칸을 고치거나 다른 곳을 누르면 사라진다. 모양은 global.css의 .field-error-tip
import { layerRoot } from '../ui/layerRoot'

type Field = HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement

let tip: HTMLDivElement | null = null
let owner: Field | null = null
let shownAt = 0
let firstAt = 0

function messageOf(field: Field) {
  const v = field.validity
  const type = field instanceof HTMLInputElement ? field.type : ''
  if (v.valueMissing) return type === 'checkbox' ? '확인란을 선택해 주세요.' : type === 'file' ? '파일을 골라 주세요.' : '꼭 입력해야 하는 칸입니다.'
  if (v.typeMismatch) return type === 'email' ? '이메일 주소 형식으로 입력해 주세요. (예: sample-35d973d9@example.invalid)' : type === 'url' ? '주소 형식으로 입력해 주세요. (예: https://…)' : '형식이 맞지 않습니다.'
  if (v.tooShort) return `${field.getAttribute('minlength')}자 이상 입력해 주세요.`
  if (v.tooLong) return `${field.getAttribute('maxlength')}자까지 입력할 수 있습니다.`
  if (v.rangeUnderflow) return `${field.getAttribute('min')} 이상으로 입력해 주세요.`
  if (v.rangeOverflow) return `${field.getAttribute('max')} 이하로 입력해 주세요.`
  if (v.patternMismatch) return field.title || '형식이 맞지 않습니다.'
  if (v.stepMismatch || v.badInput) return '입력한 값을 다시 확인해 주세요.'
  return field.validationMessage
}

function hide() {
  tip?.remove()
  tip = null
  owner?.removeAttribute('data-field-error')
  owner = null
}

function show(field: Field) {
  const rect = field.getBoundingClientRect()
  if (!rect.width && !rect.height) return // 숨긴 칸(파일 고르기 등)은 자리가 없어 띄우지 않는다
  hide()
  owner = field
  field.setAttribute('data-field-error', '')
  tip = document.createElement('div')
  tip.className = 'field-error-tip'
  tip.setAttribute('role', 'alert')
  tip.textContent = messageOf(field)
  // 열린 창(dialog) 안의 칸이면 안내도 그 창 안에 붙인다(11-13: body에 붙이면 창 뒤에 깔려 안 보였다). 창 안에서는 화면 기준 좌표(fixed)
  const root = layerRoot(field)
  const inDialog = root !== document.body
  if (inDialog) tip.style.position = 'fixed'
  tip.style.left = `${Math.max(12, Math.min(rect.left, window.innerWidth - 332)) + (inDialog ? 0 : window.scrollX)}px`
  tip.style.top = `${rect.bottom + 6 + (inDialog ? 0 : window.scrollY)}px`
  root.append(tip)
  shownAt = Date.now()
}

document.addEventListener('invalid', (event) => {
  event.preventDefault()
  const field = event.target as Field
  // 한 번 제출에 걸린 칸이 여럿이면 invalid가 연달아 온다. 처음 걸린 칸만 안내한다
  if (Date.now() - firstAt < 100) return
  firstAt = Date.now()
  hide()
  // 칸으로 초점 · 스크롤을 옮긴 뒤 자리를 재서 띄운다(창 안 스크롤 영역에서도 칸 바로 아래에)
  field.focus({ preventScroll: false })
  // requestAnimationFrame은 숨긴 탭에서 멈추므로 타이머로 한 박자 뒤에 잰다
  window.setTimeout(() => show(field), 0)
}, true)

document.addEventListener('input', (event) => { if (event.target === owner) hide() }, true)
document.addEventListener('change', (event) => { if (event.target === owner) hide() }, true)
document.addEventListener('pointerdown', (event) => { if (tip && event.target !== owner && Date.now() - shownAt > 100) hide() }, true)
window.addEventListener('resize', hide)
window.addEventListener('scroll', () => { if (tip && Date.now() - shownAt > 300) hide() }, true)
window.addEventListener('hashchange', hide)
window.addEventListener('popstate', hide)
