import { BrandMark, BrandWordmark } from './Brand'

/** Legacy entry point retained so service surfaces share the same brand asset. */
export function Mark42({ className = 'size-8 text-[13px]' }: { className?: string }) {
  return <BrandMark className={className} />
}

export function DoorMark({ size = 24 }: { size?: number }) {
  return <span className="inline-flex shrink-0" aria-hidden="true" style={{ width: size, height: size }}>
    <BrandMark className="size-full" />
  </span>
}

export function Logo({ dark = false }: { dark?: boolean }) {
  return <BrandWordmark dark={dark} />
}
