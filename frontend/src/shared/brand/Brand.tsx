import './brand.css'

const WORDMARK = `${import.meta.env.BASE_URL}brand/sai42-wordmark.webp`
const SYMBOL_SOURCE = `${import.meta.env.BASE_URL}brand/sai42-door.webp`

/** Use the approved logo asset for both the full wordmark and compact doorway. */
export function BrandMark({ className = 'size-8' }: { className?: string }) {
  return <span className={`brand-mark ${className}`} role="img" aria-label="사이42">
    <img src={SYMBOL_SOURCE} width="800" height="316" alt="" />
  </span>
}

export function BrandWordmark({ dark = false }: { dark?: boolean }) {
  return <span className={`brand-wordmark${dark ? ' is-dark' : ''}`} role="img" aria-label="사이42">
    <img className="brand-wordmark-image" src={WORDMARK} width="1000" height="395" alt="" />
    <BrandMark className="brand-wordmark-compact" />
  </span>
}
