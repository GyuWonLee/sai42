import type { AnalysisTaskMatch } from '../api/noticeAnalysisApi'

const hasWord = /[\p{L}\p{N}]/u
const extractionMarks = /[\p{Cc}\p{Co}\p{Cs}\uFFFC\uFFFD\u2500-\u257F⌜⌝⌞⌟]+/gu
const invisibleMarks = /[\u00AD\u200B\u200E\u200F\u202A-\u202E\u2060\u2066-\u2069\uFEFF]/gu
const leadingBullets = /^(?:[○●◎◇◆□■▣▪▫◦•·ㆍ※▶►▷▸★☆]+\s*|\*\s+|[-–—]\s+(?!\d))+/u
const sectionNumber = /^(?:제\s*\d+\s*[장절편]\s*[.:-]?|(?:\d+(?:\.\d+)*|[IVXLCDM]+|[가나다라마바사아자차카타파하])(?:[.)\]:]|\s+))\s*/iu
const nonTaskLabels = new Set([
  '목차', '차례', '개요', '사업개요', '사업내용', '사업배경및목적', '추진일정', '과업개요', '과업범위', '과업내용',
  '일반사항', '기능공통사항', '시스템구축기본사항', '개발환경및기능공통사항', '제약사항',
  '입찰일시및장소', '입찰개찰일시및장소', '입찰유의사항', '문의처', '참가자격', '평가절차',
  '제안배경', '제안목적', '제안범위', '제안서의효력', '제안서작성유의사항', '제안서목차및작성지침',
  '제안서평가항목및배점', '세부평가기준', '과업지시서참조', '제안요청서참조',
  '제안서작성안내', '제안요청사항', '세부작성지침', '입찰참가자격', '구분', '비고', 'ID', '항목', '항목수',
  '번호', '주요설명', '주요내용', '내용', '설명', '평가항목', '평가부문', '적용계획/결과', '부분적용', '미적용', '해당없음',
  '사업명', '회사명', '업체명', '사업자등록번호', '성명', '대표자성명', '생년월일', '직위', '서약자', '서약자업체명',
  '세부내용', '상세내용', '상세설명', '세부설명', '정의', '산출정보', '관련요구사항',
  '보안위규방지및교육', '교내연구교수협의피드백결과보고서', '진행중인업무자료를책상등에방치퇴근',
])
const requirementColumn = /^요구사항(?:ID|고유(?:번호|ID)|번호|식별(?:자|번호)|명(?:칭)?|분류|정의|내용|설명|상세(?:설명|내용)|출처|수|목록(?:표)?|총괄표)$/u
const requirementCategory = /^(?:공통|일반|상세|기술|(?:시스템)?기능|성능|보안|데이터|시스템(?:환경|장비구성)|클라우드전환|(?:시스템|사용자)?인터페이스|테스트|품질|제약|프로젝트(?:관리|지원))?요구사항$/u
const categoryGloss = /\s*\((?:[A-Z]{3}\s*,\s*)?(?:Equipment Composition|Cloud Transformation|System (?:Function|Interface)|Performance|Security|Data|Test|Quality|Constraints?|Project (?:Management|Support)) Requirements?\s*\)\s*[.。]*$/iu
const splitGloss = /^(?:\((?:System Interface|Project (?:Management|Support))|Requirements?\))$/iu
const environmentHeading = /^(?:서비스|시스템|애플리케이션)(?:실행|운영)환경$/u
const testHeading = /^(?:테스트|시험)(?:자료|데이터)(?:및|와|과|&|\/)?점검기능$/u
const formHeading = /^(?:별지|별표|별첨|붙임)(?:제)?\d+(?:호)?서식(?:[가-힣]{0,24}(?:신청서|서약서|동의서|확약서|확인서))?$/u
const signatureField = /^(?:(?:성명|대표자(?:성명)?|서약자성명)(?:인|서명|날인)|(?:성명)?(?:서명또는인|날인또는서명|서명|날인))$/u
const signedName = /^(?:대표자(?:성명)?|성명|서약자(?:성명)?)[가-힣○〇O]{2,8}(?:\(인\)|\(서명\)|\(날인\))$/u
const pageMarker = /^(?:[-–—]\s*\d+\s*[-–—]|\d+\s*(?:쪽|페이지)|(?:page|p\.)\s*\d+(?:\s*(?:\/|of)\s*\d+)?)$/iu
const requirementId = /^(?:요구사항(?:ID|고유번호|번호))?(?:CTR|SFR|PER|SER|ECR|INR|SIR|UIR|DAR|TER|QUR|COR|PMR|PSR)(?:[-‐‑–]?\d+(?:-\d+)*)?$/u
const annexContentsEntry = /^[\[【](?:별지|별표|별첨|붙임)\s*(?:제\s*)?\d+(?:호)?[\]】]\s*.+\s+\d{1,3}$/u
const contentsPageNumber = /(?:(?:[.．·]\s*){3,}|(?:[…⋯]\s*){2,})\d+$/u
const terminalDots = /(?:\s*[.．。])+$/u

function cleanLine(line: string) {
  return line.replace(invisibleMarks, '')
    .replace(extractionMarks, ' ')
    .replace(/[-–—_=]{4,}/gu, ' ')
    .replace(/\s+/gu, ' ').trim()
    .replace(leadingBullets, '')
    .replace(/^\([★☆]+\s*/u, '(')
}

function isNonTaskLabel(text: string, allowPageNumber = true) {
  // 정규화한 값은 비교에만 쓴다. 제목 전체가 일치해야 하므로 실제 과업 문장 속 같은 단어는 남는다.
  const normalized = text.normalize('NFKC').replace(/\s+/gu, ' ')
  if (splitGloss.test(normalized) || annexContentsEntry.test(normalized)) return true
  const key = normalized.replace(/\s+\d{1,3}$/u, '').replace(categoryGloss, '').replace(/^[([【]/u, '').replace(sectionNumber, '')
    .replace(/[\s.,·ㆍ():\[\]【】]/gu, '').toUpperCase()
  return !key || (allowPageNumber && (/^\d+$/u.test(key) || pageMarker.test(normalized))) || nonTaskLabels.has(key) || requirementColumn.test(key)
    || requirementCategory.test(key) || requirementId.test(key) || environmentHeading.test(key) || testHeading.test(key)
    || formHeading.test(key) || signatureField.test(key) || /^(?:별첨|별지|부록|붙임|첨부(?:자료|서류)?)\d*$/u.test(key)
}

function taskTitleLine(line: string) {
  const whole = cleanLine(line)
  const signature = whole.normalize('NFKC').replace(/[\s:]/gu, '')
  if (signature === '(인)' || signedName.test(signature)) return ''
  // 표에서 함께 추출된 '요구사항 ID | SFR-001 | 상세 설명: 실제 과업'은 앞의 서식 칸만 건너뛴다.
  // 실제 문장이 시작되면 URL, 탭, 기술 표기 안의 구분자는 문장 내용으로 처리한다.
  let start = 0
  for (const delimiter of line.matchAll(/[:：|｜│┃\t]/gu)) {
    if (!isNonTaskLabel(cleanLine(line.slice(start, delimiter.index)), false)) break
    start = delimiter.index + delimiter[0].length
  }
  const title = (start ? cleanLine(line.slice(start)) : whole).replace(contentsPageNumber, '')
    .replace(/(?:^|\s)[.．。]+(?=\s|$)/gu, '').trim()
  return isNonTaskLabel(title) ? '' : title.replace(/(?:\s*[.．。·])+$/u, '')
}

function cleanTaskText(value: unknown, kind: 'title' | 'reason'): string | null {
  if (typeof value !== 'string') return null
  const lines = value.split(/\r\n?|\n|\u2028|\u2029/u)
    .map(kind === 'title' ? taskTitleLine : cleanLine).filter(line => hasWord.test(line))
  const text = lines.join('\n')
  if (kind === 'title' && lines.length > 1 && isNonTaskLabel(text)) return null
  return text.replace(terminalDots, '') || null
}

function comparisonText(text: string) {
  return text.normalize('NFC').replace(/\s+/gu, ' ')
}

export function displayTaskNames(names: readonly string[] | null | undefined) {
  const titles = new Map<string, string>()
  for (const name of names ?? []) {
    const title = cleanTaskText(name, 'title')
    if (!title) continue
    const key = comparisonText(title)
    if (!titles.has(key)) titles.set(key, title)
  }
  return [...titles.values()]
}

export function displayTaskMatches(matches: readonly AnalysisTaskMatch[] | null | undefined) {
  const seen = new Set<string>()
  return (matches ?? []).flatMap(task => {
    const title = cleanTaskText(task.title, 'title')
    // 이름 미제공인 과업에는 판정·근거가 있을 수 있다. 문서 서식이나 잡음만 들어온 행을 제외한다.
    if (task.title?.trim() && !title) return []
    const reason = cleanTaskText(task.reason, 'reason')
    if (title) {
      const sources = (task.companyEvidence ?? []).map(source => JSON.stringify(source, Object.keys(source).sort())).sort()
      const key = JSON.stringify([comparisonText(title), task.relevance, task.comparable, task.nonComparableReason,
        reason && comparisonText(reason), sources])
      if (seen.has(key)) return []
      seen.add(key)
    }
    return [{ ...task, title, reason }]
  })
}
