import { ApiError } from '../api/httpClient'
import { problemPresentation } from '../api/problemPresentation'

export default function ApiProblem({ error, retry, fallbackMessage }: { error: Error | null; retry?: () => void; fallbackMessage?: string }) {
  if (!error) return null
  const copy = fallbackMessage ? problemPresentation(error, fallbackMessage) : {
    message: error instanceof ApiError && error.status === 412 ? '다른 변경 사항이 있습니다. 최신 내용을 확인한 뒤 다시 시도해 주세요.' : error.message,
    details: error instanceof ApiError ? error.fieldErrors.map(field => field.reason) : [],
  }
  return <div className="api-problem" role="alert">
    <p>{copy.message}</p>
    {copy.details.length > 0 && <ul>{copy.details.map((reason, i) => <li key={i}>{reason}</li>)}</ul>}
    {retry && <button type="button" onClick={retry}>다시 불러오기</button>}
  </div>
}
