import { useState } from 'react'
import { Navigate, useSearchParams } from 'react-router'
import { newThreadKey } from '../api/chatSource'

/** 기존 검색 링크는 대화 화면으로 연결하고 검색어는 초안으로 보존한다. */
export default function Search() {
  const [params] = useSearchParams()
  const [thread] = useState(newThreadKey)
  const next = new URLSearchParams(thread ? { chat: 'full', thread } : { chat: 'full' })
  const query = params.get('q')
  if (query) next.set('ask', query)
  return <Navigate to={`/home?${next}`} replace />
}
