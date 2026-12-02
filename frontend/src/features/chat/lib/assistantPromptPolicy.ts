type PromptMemo = { pages: string[]; prompts: string[]; lastShownAt: number; quietUntil: number }
type PromptStorage = Pick<Storage, 'getItem' | 'setItem'>
export const PROMPT_IDLE_MS = 5000
export const PROMPT_VISIBLE_MS = 10_000
export const PROMPT_COOLDOWN_MS = 60_000
export const PROMPT_DISMISS_MS = 120_000
export const PROMPTS_PER_SESSION = 3

/** Remounting the dock, changing a tab, or refreshing must not replay the same suggestion. */
export function createAssistantPromptPolicy(storage: () => PromptStorage | undefined) {
  const fallback = new Map<string, PromptMemo>()
  const storageKey = (viewer: string) => `sai42.prompts.v1:${viewer}`
  const read = (viewer: string): PromptMemo => {
    const cached = fallback.get(viewer)
    if (cached) return cached
    try {
      const raw = JSON.parse(storage()?.getItem(storageKey(viewer)) ?? 'null')
      if (raw && Array.isArray(raw.pages) && raw.pages.every((key: unknown) => typeof key === 'string')
        && Array.isArray(raw.prompts) && raw.prompts.every((key: unknown) => typeof key === 'string')
        && Number.isFinite(raw.lastShownAt) && Number.isFinite(raw.quietUntil)) {
        fallback.set(viewer, raw)
        return raw
      }
    } catch { /* Session storage can be unavailable; keep the same policy in memory. */ }
    return fallback.get(viewer) ?? { pages: [], prompts: [], lastShownAt: 0, quietUntil: 0 }
  }
  const write = (viewer: string, memo: PromptMemo) => {
    fallback.set(viewer, memo)
    try { storage()?.setItem(storageKey(viewer), JSON.stringify(memo)) } catch { /* In-memory fallback. */ }
  }
  const canShow = (viewer: string, page: string, prompt: string, now: number) => {
    const memo = read(viewer)
    return memo.pages.length < PROMPTS_PER_SESSION && !memo.pages.includes(page) && !memo.prompts.includes(prompt)
      && now >= memo.quietUntil && (!memo.pages.length || now - memo.lastShownAt >= PROMPT_COOLDOWN_MS)
  }
  return {
    canShow,
    shown(viewer: string, page: string, prompt: string, now: number) {
      if (!canShow(viewer, page, prompt, now)) return false
      const memo = read(viewer)
      write(viewer, { ...memo, pages: [...memo.pages, page], prompts: [...memo.prompts, prompt], lastShownAt: now })
      return true
    },
    dismiss(viewer: string, now: number) {
      write(viewer, { ...read(viewer), quietUntil: now + PROMPT_DISMISS_MS })
    },
  }
}

export const assistantPromptPolicy = createAssistantPromptPolicy(() => typeof window === 'undefined' ? undefined : window.sessionStorage)
