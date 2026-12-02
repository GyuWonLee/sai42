export type SavedSearch = { query: string; savedAt: string }

export function readSavedSearches(raw?: string): SavedSearch[] {
  try {
    const value: unknown = JSON.parse(raw ?? '[]')
    if (!Array.isArray(value)) return []
    const seen = new Set<string>()
    return value.filter((item): item is SavedSearch => {
      if (!item || typeof item.query !== 'string' || !item.query.trim() || typeof item.savedAt !== 'string' || !Number.isFinite(Date.parse(item.savedAt))) return false
      const key = item.query.trim().replace(/\s+/g, ' ')
      if (seen.has(key)) return false
      seen.add(key)
      return true
    }).map(item => ({ ...item, query: item.query.trim().replace(/\s+/g, ' ') })).slice(0, 20)
  } catch { return [] }
}

export function saveSearch(items: SavedSearch[], query: string, savedAt = new Date().toISOString()): SavedSearch[] {
  const normalized = query.trim().replace(/\s+/g, ' ')
  if (!normalized) return items
  return [{ query: normalized, savedAt }, ...items.filter(item => item.query !== normalized)].slice(0, 20)
}
