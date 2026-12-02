import type { ItemChanged, PreparationItem } from '../api/preparationApi'

export type DocumentSelection = { itemId: string; documentId: string }
export type DocumentLinkBatch = {
  linked: (DocumentSelection & { change: ItemChanged })[]
  failed: (DocumentSelection & { error: Error })[]
}

export const documentSelectionKey = (selection: DocumentSelection) => JSON.stringify([selection.itemId, selection.documentId])

/** Skip already linked files, removed/excluded items, and duplicate selections. */
export function pendingDocumentSelections(items: PreparationItem[], selected: DocumentSelection[]) {
  const byId = new Map(items.map(item => [item.itemId, item]))
  const seen = new Set<string>()
  return selected.filter(selection => {
    const item = byId.get(selection.itemId)
    const key = documentSelectionKey(selection)
    if (!item || item.notApplicable || seen.has(key) || item.documents.some(document => document.documentId === selection.documentId && document.linkStatus === 'CONFIRMED')) return false
    seen.add(key)
    return true
  })
}

/** Existing per-item API; sequential writes avoid racing the same preparation. No checklist PATCH. */
export async function linkSelectedDocuments(selected: DocumentSelection[], link: (selection: DocumentSelection) => Promise<ItemChanged>): Promise<DocumentLinkBatch> {
  const result: DocumentLinkBatch = { linked: [], failed: [] }
  const seen = new Set<string>()
  for (const selection of selected) {
    const key = documentSelectionKey(selection)
    if (seen.has(key)) continue
    seen.add(key)
    try { result.linked.push({ ...selection, change: await link(selection) }) }
    catch (cause) { result.failed.push({ ...selection, error: cause instanceof Error ? cause : new Error('자료 연결 실패') }) }
  }
  return result
}
