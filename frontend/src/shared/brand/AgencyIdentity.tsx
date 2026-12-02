import { Building2 } from 'lucide-react'
import { useState, type CSSProperties } from 'react'
import { AGENCY_LOGOS } from './agencies'

/** Use the actual issuing agency, never substitute its parent ministry's identity. */
export default function AgencyIdentity({ name, className = '', size = 'card', style }: { name: string; className?: string; size?: 'card' | 'detail' | 'compact'; style?: CSSProperties }) {
  const src = AGENCY_LOGOS[name]
  const [failed, setFailed] = useState<string>()
  return <span style={style} className={`agency-identity agency-${size} ${className}`}>
    {src && failed !== src ? <img src={src} alt={name} title={name} decoding="async" onError={() => setFailed(src)} /> : <span className="inline-flex items-center gap-2 text-[13px] font-semibold text-muted"><Building2 className="size-4 shrink-0" aria-hidden />{name}</span>}
  </span>
}
