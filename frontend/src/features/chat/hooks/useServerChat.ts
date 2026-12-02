import { useEffect, useMemo, useSyncExternalStore } from 'react'
import type { Verification } from '../../auth/lib/verification'
import { chatApi } from '../api/chatApi'
import { chatAccessNotice, isConversationId } from '../lib/chatPresentation'
import { ServerChat } from '../model/serverChat'

export function useServerChat({ enabled, userId, companyId, accountStatus, pageKey, noticeId, title, open, requestedId }: {
  enabled: boolean; userId: string; companyId: string; accountStatus: Verification; pageKey: string; noticeId?: string; title?: string; open: boolean; requestedId: string | null
}) {
  const controller = useMemo(() => {
    const storageKey = `sai42:server-chat:v1:${userId}:${companyId}`
    let pointers: Record<string, string> = {}
    try { pointers = JSON.parse(sessionStorage.getItem(storageKey) ?? '{}') } catch { /* Storage can be unavailable. */ }
    return new ServerChat(chatApi, companyId, { pointers, remember: next => {
      // Store only conversation pointers. Messages, company facts and tokens are not persisted.
      try { sessionStorage.setItem(storageKey, JSON.stringify(next)) } catch { /* History is still on the server. */ }
    } })
  }, [userId, companyId, accountStatus])
  const snapshot = useSyncExternalStore(controller.subscribe, controller.getSnapshot, controller.getSnapshot)
  const current = snapshot.threads[snapshot.currentKey]
  useEffect(() => () => controller.dispose(), [controller, enabled])
  useEffect(() => {
    if (enabled && !isConversationId(requestedId)) controller.setContext({ noticeId, title })
    // Page identity changes the context; loading its title must not change a chosen history thread.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [controller, enabled, pageKey, noticeId])
  useEffect(() => { if (enabled && isConversationId(requestedId)) controller.open(requestedId) }, [controller, enabled, requestedId])
  useEffect(() => { if (enabled && open) void controller.loadList() }, [controller, enabled, open])
  useEffect(() => {
    if (enabled) void controller.refreshAccess()
  }, [controller, enabled, current.key, open])
  useEffect(() => {
    // Restore a remembered thread before the bottom composer is used, even when
    // the side panel is closed. Reopening also refreshes server permissions/status.
    if (enabled && current.id) void controller.load(current.key)
    // A failed read is retried explicitly, rather than looping on the loading state.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [controller, enabled, open, current.key])
  const accessNotice = snapshot.access ? chatAccessNotice(snapshot.access) : snapshot.accessError
  const accessPending = snapshot.access === null && snapshot.accessError === null
  return { controller, snapshot, current, accessNotice, accessPending }
}
export type RemoteChat = ReturnType<typeof useServerChat>
