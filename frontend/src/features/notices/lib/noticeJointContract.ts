/** BE2 provides source text here, not a company eligibility verdict. */
export function noticeJointContractFacts(value: Record<string, unknown> | null | undefined) {
  if (!value || value.available === false) return []
  const text = (key: string) => typeof value[key] === 'string' ? value[key].trim() : ''
  const methodName = [value.methodName, value.cmmnSpldmdMethdNm].find(
    (raw): raw is string => typeof raw === 'string' && raw.trim().length > 0,
  )
  const regions = Array.isArray(value.dutyRegions) ? value.dutyRegions.filter((region): region is string => typeof region === 'string' && !!region.trim()).join(' · ') : ''
  const regionLimit = text('memberRegionLimited')
  return [
    { label: '공동수급 방식', value: methodName ?? '' },
    { label: '협정서 접수 마감', value: text('agreementCloseAt') },
    { label: '협정서 접수 방식', value: text('agreementReceiptMethod') },
    { label: '공동수급 구성원 수', value: text('memberCount') },
    { label: '구성원 지역 제한', value: regionLimit === 'Y' ? '있음' : regionLimit === 'N' ? '없음' : regionLimit },
    { label: '의무 공동수급 지역', value: regions },
    { label: '지역 의무 비율', value: text('regionDutyRate') },
  ].filter(fact => fact.value)
}
