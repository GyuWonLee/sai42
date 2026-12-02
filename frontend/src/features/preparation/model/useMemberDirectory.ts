import { useEffect, useState } from 'react'
import { memberDirectoryApi, type MemberDirectoryEntry } from '../../auth/api/memberDirectoryApi'

export type MemberDirectory = { members: MemberDirectoryEntry[]; loaded: boolean; loading: boolean; error: Error | null; reload: () => void }

/** One request per preparation dialog, shared by its items. Never reuse another company/account's entries. */
export function useMemberDirectory(companyId: string, userId: string | undefined, enabled: boolean): MemberDirectory {
  const key = `${companyId}:${userId}`
  const allowed = enabled && !!companyId && !!userId
  const [attempt, retry] = useState(0)
  const [result, setResult] = useState<{ key: string; members: MemberDirectoryEntry[]; loaded: boolean; error: Error | null } | null>(null)
  useEffect(() => {
    if (!allowed) return
    const controller = new AbortController()
    setResult({ key, members: [], loaded: false, error: null })
    memberDirectoryApi.list(companyId, controller.signal).then(members => {
      if (!controller.signal.aborted) setResult({ key, members, loaded: true, error: null })
    }).catch(cause => {
      if (!controller.signal.aborted) setResult({ key, members: [], loaded: false, error: cause instanceof Error ? cause : new Error('회원 목록을 불러오지 못했습니다.') })
    })
    return () => controller.abort()
  }, [companyId, key, allowed, attempt])
  const current = allowed && result?.key === key ? result : null
  return { members: current?.members ?? [], loaded: current?.loaded ?? false, loading: allowed && !current?.loaded && !current?.error, error: current?.error ?? null, reload: () => retry(value => value + 1) }
}
