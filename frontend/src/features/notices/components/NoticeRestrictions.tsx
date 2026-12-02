import React from 'react'
import { ArrowUpRight, CircleHelp } from 'lucide-react'
import { originalNoticeUrl, type NoticeRestriction, type NoticeRestrictionItem } from '../api/noticeApi'

const TYPE_LABEL = { LICENSE: '면허·업종 제한', REGION: '참가 가능 지역' } as const

function needsReview(group: NoticeRestriction) {
  return group.reviewRequired || group.operatorWithinGroup !== 'OR' || !group.items.length
    || group.items.some(item => item.parseStatus !== 'SUCCEEDED' || !item.name?.trim())
}

function RestrictionItem({ item }: { item: NoticeRestrictionItem }) {
  if (item.parseStatus !== 'SUCCEEDED' || !item.name?.trim()) {
    return <span className="notice-restriction-raw">{item.raw?.trim() ? item.raw : '확인 필요'}</span>
  }
  return <span className="notice-restriction-item"><span>{item.name}</span>{item.code && <small>코드 {item.code}</small>}</span>
}

/** Preserve each server group. Never flatten multiple LICENSE groups into one OR list. */
export default function NoticeRestrictions({ restrictions, originalUrl, showOriginalLink = true }: {
  restrictions: readonly NoticeRestriction[]
  originalUrl: string | null
  showOriginalLink?: boolean
}) {
  const source = originalNoticeUrl(originalUrl)
  const missingTypes = (['LICENSE', 'REGION'] as const).filter(type => !restrictions.some(group => group.type === type))
  return <section id="detail-restrictions" className="notice-restrictions" aria-labelledby="notice-restrictions-title">
    <header className="notice-restrictions-heading">
      <div><h3 id="notice-restrictions-title">참가 제한 조건</h3></div>
      {showOriginalLink && source && <a href={source} target="_blank" rel="noopener noreferrer">공고 원문<ArrowUpRight size={14} aria-hidden /></a>}
    </header>
    <div className="notice-restriction-groups">
      {restrictions.map((group, index) => {
        const review = needsReview(group)
        const sameTypeCount = restrictions.filter(item => item.type === group.type).length
        const sameTypeIndex = restrictions.slice(0, index + 1).filter(item => item.type === group.type).length
        const label = `${TYPE_LABEL[group.type]}${sameTypeCount > 1 ? ` ${sameTypeIndex}` : ''}`
        return <React.Fragment key={group.groupId}>
          {index > 0 && <p className="notice-restriction-join">
            <span>{review || needsReview(restrictions[index - 1]) ? '결합 확인 필요' : '그리고'}</span>
          </p>}
          <div className="notice-restriction-group" role="group" aria-label={label}>
            <h4>{label}</h4>
            <div className="notice-restriction-body">
              {review && <p className="notice-restriction-review"><CircleHelp size={15} aria-hidden />원문 확인 필요</p>}
              {group.items.length > 0 ? <ul className={`notice-restriction-items${review ? ' is-review' : ''}`}>
                {group.items.map((item, itemIndex) => <li key={`${item.limitNo ?? ''}:${itemIndex}`}>
                  {itemIndex > 0 && !review && <span className="notice-restriction-or">또는</span>}
                  <RestrictionItem item={item} />
                </li>)}
              </ul> : <p className="notice-api-missing">확인 필요</p>}
            </div>
          </div>
        </React.Fragment>
      })}
      {missingTypes.map(type => <div className="notice-restriction-group is-missing" key={type}>
        <h4>{TYPE_LABEL[type]}</h4><p className="notice-api-missing">확인 필요</p>
      </div>)}
    </div>
  </section>
}
