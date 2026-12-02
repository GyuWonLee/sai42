import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from 'react'
import { useStore } from '../../../app/store'
import { DEMO_MODE } from '../../../shared/api/httpClient'
import { useAccess } from '../../auth/components/CompanyAccess'
import { preparationApi, type PreparationSummary } from '../api/preparationApi'
import { savedNoticeApi, type SavedNotice } from '../../notices/api/savedNoticeApi'

type Workspace = {
  enabled: boolean; companyId: string; preparations: PreparationSummary[]; saved: SavedNotice[]
  loading: boolean; loaded: boolean; error: Error | null; revision: number
  reload: () => Promise<void>; changed: (summary?: PreparationSummary) => void
  removed: (preparationId: string) => void
}
const Context = createContext<Workspace | null>(null)

/** Mounted with a user/company/permission key so no previous company state can leak. */
export function ServerPreparationProvider({ children }: { children: ReactNode }) {
  const { user } = useStore()
  const { locked } = useAccess()
  // 11-11: 시연도 같은 통로(가짜 서버). 시연 회사 번호는 'demo'
  const companyId = user?.companyId ?? (DEMO_MODE && user ? 'demo' : '')
  const enabled = (!!user?.server || DEMO_MODE) && !!companyId && !locked
  const canReadSaved = !!user?.server || (DEMO_MODE && !!user)
  const [preparations, setPreparations] = useState<PreparationSummary[]>([])
  const [saved, setSaved] = useState<SavedNotice[]>([])
  const [loading, setLoading] = useState(canReadSaved)
  const [loaded, setLoaded] = useState(false)
  const [error, setError] = useState<Error | null>(null)
  const [revision, setRevision] = useState(0)
  const current = useRef<AbortController | null>(null)
  const active = useRef(true)
  const reload = useCallback(async () => {
    if (!canReadSaved || !active.current) return
    current.current?.abort()
    const controller = new AbortController()
    current.current = controller
    setLoading(true)
    setError(null)
    try {
      const [nextPreparations, nextSaved] = await Promise.all([enabled ? preparationApi.list(companyId, controller.signal) : Promise.resolve([]), savedNoticeApi.list(controller.signal)])
      if (controller.signal.aborted) return
      setPreparations(nextPreparations); setSaved(nextSaved); setLoaded(true)
    } catch (cause) {
      if (!controller.signal.aborted) setError(cause instanceof Error ? cause : new Error('준비 현황을 불러오지 못했습니다.'))
    } finally { if (!controller.signal.aborted) setLoading(false) }
  }, [companyId, enabled, canReadSaved])
  useEffect(() => {
    active.current = true
    void reload()
    const focus = () => { void reload() }
    window.addEventListener('focus', focus)
    return () => { active.current = false; current.current?.abort(); window.removeEventListener('focus', focus) }
  }, [reload])
  const changed = useCallback((summary?: PreparationSummary) => {
    if (!active.current) return
    if (summary) setPreparations(items => items.some(p => p.preparationId === summary.preparationId) ? items.map(p => p.preparationId === summary.preparationId ? summary : p) : [...items, summary])
    setRevision(value => value + 1)
    void reload()
  }, [reload])
  const removed = useCallback((preparationId: string) => {
    if (!active.current) return
    setPreparations(items => items.filter(p => p.preparationId !== preparationId))
    setSaved(items => items.map(item => ({
      ...item, preparations: item.preparations.filter(p => p.preparationId !== preparationId),
    })))
    changed()
  }, [changed])
  return <Context.Provider value={{ enabled, companyId, preparations, saved, loading, loaded, error, revision, reload, changed, removed }}>{children}</Context.Provider>
}

export function useServerPreparation() {
  const value = useContext(Context)
  if (!value) throw new Error('ServerPreparationProvider가 필요합니다.')
  return value
}
