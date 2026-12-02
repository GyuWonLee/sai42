import type { Notice } from '../../notices/data/notices'
import { prepProgress } from '../lib/preparation'
import { preparationChecklistRows } from '../lib/preparationChecklistPreview'
import { useStore } from '../../../app/store'
import { useDocuments } from '../../documents/model/DocumentsProvider'
import PrepDocumentChecklist from './PreparationDocumentChecklist'

/** The example calendar's checklist; never used as a live API fallback. */
export default function PreparationChecklistPreview({ notice }: { notice: Notice }) {
  const { checks, customItems, reconfirmed, verifications, itemDocs, toggleCheck, reconfirmItem } = useStore()
  const { files, loaded, error } = useDocuments()
  const { pending } = prepProgress(notice, { checks, customItems, reconfirmed, verifications })
  const checked = checks[notice.id] ?? []
  const rows = preparationChecklistRows(notice, {
    checked, pending, custom: customItems[notice.id], files: loaded && !error ? files : [], links: itemDocs,
  })
  return <div className="prep-popup-checklist">
    <PrepDocumentChecklist rows={rows} onToggle={id => {
      if (pending.includes(id)) {
        reconfirmItem(notice.id, id)
        if (!checked.includes(id)) toggleCheck(notice.id, id)
      } else toggleCheck(notice.id, id)
    }} />
  </div>
}
