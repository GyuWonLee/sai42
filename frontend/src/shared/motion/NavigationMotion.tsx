import { useCallback, useEffect, type CSSProperties, type ReactNode } from 'react'
import { AnimatePresence, LazyMotion, MotionConfig, useReducedMotion } from 'motion/react'
import * as m from 'motion/react-m'
import { Link as RouterLink, NavLink as RouterNavLink, useLocation, useNavigate as useRouterNavigate, useResolvedPath, useViewTransitionState, type LinkProps, type NavLinkProps, type NavigateFunction, type NavigateOptions, type To } from 'react-router'

export const spring = { type: 'spring', stiffness: 330, damping: 34, mass: 0.88 } as const
const loadFeatures = () => import('./motionFeatures').then(module => module.default)

export function MotionProvider({ children }: { children: ReactNode }) {
  return <LazyMotion features={loadFeatures} strict><MotionConfig reducedMotion="user" transition={spring}>{children}</MotionConfig></LazyMotion>
}

/** Use the router's native snapshots: navigation remains a normal link, including modifier keys. */
export function Link(props: LinkProps) {
  const reduced = useReducedMotion()
  const { pathname } = useLocation()
  const target = useResolvedPath(props.to, { relative: props.relative })
  return <RouterLink {...props} viewTransition={props.viewTransition ?? (!reduced && target.pathname !== pathname)} />
}

export function NavLink(props: NavLinkProps) {
  const reduced = useReducedMotion()
  const { pathname } = useLocation()
  const target = useResolvedPath(props.to, { relative: props.relative })
  return <RouterNavLink {...props} viewTransition={props.viewTransition ?? (!reduced && target.pathname !== pathname)} />
}

export function useNavigate(): NavigateFunction {
  const navigate = useRouterNavigate()
  const reduced = useReducedMotion()
  return useCallback((to: To | number, options?: NavigateOptions) => {
    if (typeof to === 'number') return navigate(to)
    return navigate(to, { viewTransition: !reduced, ...options })
  }, [navigate, reduced]) as NavigateFunction
}

export function useRouteMotion() {
  const reduced = useReducedMotion()
  useEffect(() => {
    const onAnchor = (event: MouseEvent) => {
      if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return
      const link = (event.target as Element).closest<HTMLAnchorElement>('a[href^="#"]')
      if (!link || link.target || link.hasAttribute('download')) return
      let target: HTMLElement | null
      try { target = document.getElementById(decodeURIComponent(link.hash.slice(1))) } catch { return }
      if (!target) return
      event.preventDefault()
      target.scrollIntoView({ behavior: reduced ? 'auto' : 'smooth', block: 'start' })
    }
    document.addEventListener('click', onAnchor)
    return () => document.removeEventListener('click', onAnchor)
  }, [reduced])
}

/** The card travels as one surface. Text and logos never stretch or fly independently. */
export function useNoticeTransition(id: string) {
  const transitioning = useViewTransitionState(`/notices/${id}`)
  const fromHome = useViewTransitionState('/home')
  const reduced = useReducedMotion()
  const active = transitioning && fromHome && !reduced
  return {
    active,
    style: active ? { viewTransitionName: 'notice-card' } as CSSProperties : undefined,
    surfaceStyle: active ? { viewTransitionName: 'notice-surface' } as CSSProperties : undefined,
  }
}

export function Collapse({ open, children, className = '', id }: { open: boolean; children: ReactNode; className?: string; id?: string }) {
  const reduced = useReducedMotion()
  return <m.div id={id} initial={false} animate={{ height: open ? 'auto' : 0, opacity: open ? 1 : 0 }} transition={reduced ? { duration: 0 } : spring}
    aria-hidden={!open} inert={!open} className={`overflow-hidden ${className}`}>
    {children}
  </m.div>
}

export function SwitchContent({ value, children, className = '', direction = 1 }: { value: string | number; children: ReactNode; className?: string; direction?: number }) {
  const reduced = useReducedMotion()
  return <AnimatePresence mode="wait" initial={false}>
    <m.div key={value} className={className} initial={{ opacity: 0, y: reduced ? 0 : 8, x: reduced ? 0 : direction * 6 }} animate={{ opacity: 1, y: 0, x: 0 }} exit={{ opacity: 0, y: reduced ? 0 : -4 }} transition={{ duration: reduced ? 0 : 0.18, ease: [0.22, 1, 0.36, 1] }}>
      {children}
    </m.div>
  </AnimatePresence>
}

/** Reveal once, when the section approaches the viewport; no scroll-jacking. */
export function Reveal({ children, className = '' }: { children: ReactNode; className?: string }) {
  const reduced = useReducedMotion()
  return <m.div className={className} initial={{ opacity: 0, y: reduced ? 0 : 16 }} whileInView={{ opacity: 1, y: 0 }} viewport={{ once: true, margin: '0px 0px -24px 0px', amount: 0.08 }} transition={{ duration: reduced ? 0 : 0.45, ease: [0.22, 1, 0.36, 1] }}>{children}</m.div>
}
