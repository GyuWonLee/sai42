/** Never report success before the browser confirms the clipboard write. */
export async function copyText(text: string, clipboard: Pick<Clipboard, 'writeText'> | undefined = globalThis.navigator?.clipboard) {
  if (!clipboard) throw new Error('복사를 사용할 수 없습니다. 아래 문장을 선택해 직접 복사할 수 있습니다.')
  try { await clipboard.writeText(text) }
  catch { throw new Error('복사하지 못했습니다. 다시 시도하거나 아래 문장을 선택해 복사할 수 있습니다.') }
}
