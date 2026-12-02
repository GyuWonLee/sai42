import { useRef, useState } from 'react'
import { useSearchParams } from 'react-router'
import { useAssistantPage } from '../../chat/components/Assistant'
import NoticeDetailDeck from '../components/NoticeDetailDeck'
import NoticeListHead from '../components/NoticeListHead'
import { isNoticeApiPreview } from '../api/noticeRuntime'
import NoticeApiList from './NoticeApiListPage'
import PreNoticeList from './PreNoticeListPage'
import { NOTICE_KINDS, noticeKind, type NoticeKind } from '../lib/preNoticePresentation'
import '../styles/notice-detail-cards.css'
import '../../documents/pages/documents-deck.css'

function noticeReadingRows(content: HTMLElement) {
  const top = content.getBoundingClientRect().top
  return Array.from(content.querySelectorAll('.notice-row, .notice-api-state, [role="alert"]'), row => {
    const bounds = row.getBoundingClientRect()
    return { top: bounds.top - top, bottom: bounds.bottom - top }
  })
}

export default function Notices() {
  const [params, setParams] = useSearchParams()
  const kind = noticeKind(params.get('kind'))
  const root = useRef<HTMLDivElement>(null)
  const [toolbar, setToolbar] = useState<HTMLDivElement | null>(null)
  const saved = useRef(new Map<NoticeKind, URLSearchParams>())
  const label = NOTICE_KINDS.find(tab => tab.value === kind)!.label
  useAssistantPage(kind === 'bid'
    ? { key: 'notice-api-list', label: '공고 목록', suggestions: [] }
    : { key: `pre-notice-list-${kind}`, label: `전체 공고 · ${label}`, suggestions: [] })
  const choose = (value: NoticeKind) => {
    if (value === kind) return
    saved.current.set(kind, new URLSearchParams(params))
    const next = new URLSearchParams(saved.current.get(value))
    for (const key of ['chat', 'thread', 'dev', 'scenario', 'keyword', 'q', 'page', 'cursor']) next.delete(key)
    for (const key of ['chat', 'thread', 'dev', 'scenario']) if (params.has(key)) next.set(key, params.get(key)!)
    const keyword = (params.get('keyword') ?? params.get('q') ?? '').trim()
    if (keyword) next.set('keyword', keyword)
    if (value !== 'bid') next.set('kind', value)
    setParams(next, { replace: true, preventScrollReset: true })
  }
  return <div ref={root} className="workspace-page notices-page notice-api-list document-deck-page mx-auto max-w-6xl">
    <header className="document-page-header"><h1 className="page-name">전체 공고</h1><div ref={setToolbar} className="notice-list-tools" /></header>
    <div className="document-deck-root">
      <NoticeDetailDeck root={root} tabs={NOTICE_KINDS} active={kind} onChange={choose} overviewHeader={null}
        panelHeader={tab => <NoticeListHead kind={tab} preview={isNoticeApiPreview(params)} />}
        rowListLabel="공고 종류" pageLabel="공고" readingRows={noticeReadingRows} slidePages rememberReadingPage
        blockGestures={() => !!root.current?.querySelector('[data-active] .notice-list-rows[aria-busy=true]')}
        panels={Object.fromEntries(NOTICE_KINDS.map(({ value }) => {
          const active = value === kind
          const query = active ? params : new URLSearchParams(saved.current.get(value))
          if (!active) {
            const keyword = params.get('keyword') ?? params.get('q')
            query.delete('q')
            if (keyword) query.set('keyword', keyword)
            else query.delete('keyword')
          }
          const props = { active, params: query, toolbar: active ? toolbar : null }
          return [value, value === 'bid' ? <NoticeApiList {...props} /> : <PreNoticeList kind={value} {...props} />]
        }))} />
    </div>
  </div>
}
