/**
 * 떠 있는 층(달력 · 고르기 메뉴)을 붙일 곳(11-13).
 * 열린 대화상자(dialog.showModal) 안에서는 대화상자 바깥이 눌리지 않아(inert) body에 붙이면 클릭 · 키보드가 막힌다.
 * 대화상자 안에서 팝오버까지 열었으면 가장 안쪽 팝오버에 붙여 목록을 눌러도 부모가 닫히지 않게 한다.
 */
export const layerRoot = (anchor: Element | null | undefined): HTMLElement =>
  anchor?.closest<HTMLElement>('dialog[open], [popover]') ?? document.body
