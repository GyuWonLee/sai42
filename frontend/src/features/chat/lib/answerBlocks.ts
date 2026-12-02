/**
 * 답변에 있는 문단·목록·비교표 순서를 보존한다. 근거 ID는 본문에서 숨긴다.
 */
export type AnswerItem = { label?: string; text: string; number?: number }
export type AnswerBlock =
  | { kind: 'paragraph'; text: string }
  | { kind: 'list'; items: AnswerItem[] }
  | { kind: 'table'; headers: string[]; rows: string[][] }
  | { kind: 'next'; text: string }

const CITATION = /[ \t]*`?[[(][ \t]*(?:evidence(?:_?ids?)?|근거\s*ID|근거(?=\s*[:：]\s*(?:notice-section|analysis-|performance-|profile:|idx-)))\s*[:：=][^\])\n]*[\])]*`?/gi
const BARE_ID = /`?\b(?:(?:notice-section|analysis-(?:summary|condition|task)|performance-(?:summary|record)):[0-9A-Za-z_-]{8,}(?::[0-9A-Za-z_-]+)*|profile:[a-f0-9-]{36}|idx-[a-f0-9]{64})\b`?/gi
const METADATA_FIELD = /^\s*(?:[-*•]\s+)?["`]?(?:evidence_?ids?|toolOutcomes|toolDependencies|sourceCoverage|revisionEvidenceIds)["`]?\s*[:：=]\s*(.*)$/i
const EVIDENCE_DATA = /^\s*(?:[-*•]\s+)?["`]?evidence["`]?\s*[:：=]\s*([\[{].*|$)/i
const BULLET = /^(?:[•·▪◦\-*]|(\d{1,9})[.)])\s+/
const NEXT = /^\s*다음\s*할\s*일\s*[:：]\s*/

export function cleanAnswerText(text: string): string {
  // 모델 응답 객체가 본문에 들어온 경우에는 공개 답변인 text만 읽는다.
  const envelope = text.trim().replace(/^```json\s*\n([\s\S]*?)\n```$/i, '$1')
  if (envelope.startsWith('{')) {
    try {
      const result = JSON.parse(envelope)
      if (['evidenceIds', 'evidence', 'toolOutcomes', 'toolDependencies'].some(key => Object.hasOwn(result, key))) {
        text = typeof result.text === 'string' ? result.text : ''
      }
    } catch { /* 일반 텍스트에 쓰인 중괄호는 보존한다. */ }
  }
  let jsonDepth = 0
  return text.split(/\r?\n/).filter(line => {
    const field = METADATA_FIELD.exec(line) ?? EVIDENCE_DATA.exec(line)
    // 여러 줄로 직렬화한 내부 필드도 값 전체를 숨긴다. 일반 답변 문장이 시작되면 다시 표시한다.
    if (!field && (!jsonDepth || !/^\s*(?:["{},[\]]|-?\d+(?:\.\d+)?\s*,?\s*$|true\b|false\b|null\b|$)/.test(line))) {
      jsonDepth = 0
      return true
    }
    const value = field ? field[1] : line
    if (jsonDepth || /^[\[{]/.test(value)) {
      const brackets = value.replace(/"(?:\\.|[^"\\])*"/g, '').match(/[{}\[\]]/g) ?? []
      for (const bracket of brackets) jsonDepth += bracket === '[' || bracket === '{' ? 1 : -1
      jsonDepth = Math.max(0, jsonDepth)
    }
    return false
  })
    .map(line => line.replace(CITATION, '').replace(BARE_ID, '')
      .replace(/\bevidence(?:_?ids?)?\s*[:：=]\s*$/i, '')
      .replace(/[ \t]{2,}/g, ' ').trimEnd())
    .filter(line => !/^\s*(?:[-*•]|\d+[.)])\s*$/.test(line))
    .join('\n').trim()
}

function item(body: string): AnswerItem {
  const colon = body.search(/[:：]/)
  // 항목명은 짧은 머리말만(문장 중간 콜론은 본문으로 둔다)
  if (colon > 0 && colon <= 20 && !/^\d[:：]\d$/.test(body.slice(colon - 1, colon + 2)) && !body.startsWith('://', colon)) {
    return { label: body.slice(0, colon).trim(), text: body.slice(colon + 1).trim() }
  }
  return { text: body }
}

function tableCells(line: string): string[] {
  return line.trim().replace(/^\||(?<!\\)\|$/g, '').split(/(?<!\\)\|/).map(cell => cell.trim().replace(/\\\|/g, '|'))
}

export function answerBlocks(text: string): AnswerBlock[] {
  const blocks: AnswerBlock[] = []
  const lines = cleanAnswerText(text).split('\n')
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim()
    if (!line) continue
    if (line.includes('|') && lines[i + 1]?.includes('|')) {
      const headers = tableCells(line)
      const separator = tableCells(lines[i + 1])
      if (headers.length >= 2 && headers.length === separator.length && separator.every(cell => /^:?-{3,}:?$/.test(cell))) {
        const rows: string[][] = []
        i++
        while (lines[i + 1]?.includes('|')) {
          const row = tableCells(lines[i + 1])
          if (row.length !== headers.length) break
          rows.push(row)
          i++
        }
        blocks.push({ kind: 'table', headers, rows })
        continue
      }
    }
    if (NEXT.test(line)) { blocks.push({ kind: 'next', text: line.replace(NEXT, '') }); continue }
    const bullet = BULLET.exec(line)
    if (bullet) {
      const entry = item(line.slice(bullet[0].length).trim())
      if (bullet[1]) entry.number = Number(bullet[1])
      const last = blocks[blocks.length - 1]
      if (last?.kind === 'list' && (last.items[0].number === undefined) === (entry.number === undefined)) last.items.push(entry)
      else blocks.push({ kind: 'list', items: [entry] })
      continue
    }
    blocks.push({ kind: 'paragraph', text: line })
  }
  return blocks
}
