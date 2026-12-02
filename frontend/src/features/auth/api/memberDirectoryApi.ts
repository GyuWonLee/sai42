import { api } from '../../../shared/api/httpClient'

export type MemberDirectoryEntry = { userId: string; name: string; companyRole: 'ADMIN' | 'MEMBER'; me: boolean }

/** API 6.8B: all connected members can read this array. This is not the administrator-only /members API. */
export function createMemberDirectoryApi(fetcher?: typeof fetch) {
  return {
    list: (companyId: string, signal?: AbortSignal) => api<MemberDirectoryEntry[]>('GET', `/companies/${encodeURIComponent(companyId)}/member-directory`, { signal, fetcher }).then(result => result.data),
  }
}
export const memberDirectoryApi = createMemberDirectoryApi()
