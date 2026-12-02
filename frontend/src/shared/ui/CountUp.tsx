import { AnimatePresence, useReducedMotion } from 'motion/react'
import * as m from 'motion/react-m'

/** The real value is available immediately; only the changed digit transitions. */
export function CountUp({ to }: { to: number }) {
  const reduced = useReducedMotion()
  return <span className="relative inline-flex tabular-nums"><span className="sr-only">{to}</span><span aria-hidden className="relative inline-block"><AnimatePresence mode="popLayout" initial={false}><m.span key={to} className="inline-block" initial={{ opacity: 0, y: reduced ? 0 : 6 }} animate={{ opacity: 1, y: 0 }} exit={{ opacity: 0, y: reduced ? 0 : -6 }} transition={{ duration: reduced ? 0 : .2 }}>{to}</m.span></AnimatePresence></span></span>
}
