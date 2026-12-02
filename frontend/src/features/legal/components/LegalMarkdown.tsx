import type { ReactNode } from 'react'

/*
 * 처리방침 같은 공개 문서(마크다운)를 그린다. 쓰는 문법만 다룬다:
 * 제목(# ##) · 문단 · 번호/점 목록(들여 쓴 점 목록은 한 단계 아래) · 표 · **굵게** · [글자](주소)
 */

/** 한 줄 안의 **굵게** · [글자](주소)를 나눠 그린다. 주소는 http(s)만 링크로 만든다 */
function inline(text: string): ReactNode[] {
  const out: ReactNode[] = []
  const pattern = /\*\*(.+?)\*\*|\[([^\]]+)\]\((https?:\/\/[^)\s]+)\)/g
  let last = 0
  for (let m = pattern.exec(text); m; m = pattern.exec(text)) {
    if (m.index > last) out.push(text.slice(last, m.index))
    out.push(m[1] !== undefined
      ? <strong key={m.index}>{m[1]}</strong>
      : <a key={m.index} href={m[3]} target="_blank" rel="noopener noreferrer">{m[2]}</a>)
    last = m.index + m[0].length
  }
  if (last < text.length) out.push(text.slice(last))
  return out
}

const ITEM = /^(\d+\.|[-*])\s+(.*)$/
const SUB_ITEM = /^\s{2,}[-*]\s+(.*)$/

function List({ lines }: { lines: string[] }) {
  const items: { text: string; children: string[] }[] = []
  for (const line of lines) {
    const sub = SUB_ITEM.exec(line)
    if (sub && items.length) items[items.length - 1].children.push(sub[1])
    else items.push({ text: ITEM.exec(line.trim())?.[2] ?? line.trim(), children: [] })
  }
  const ordered = /^\d+\./.test(lines[0].trim())
  const body = items.map((item, i) => <li key={i}>{inline(item.text)}{item.children.length > 0 && <ul>{item.children.map((c, j) => <li key={j}>{inline(c)}</li>)}</ul>}</li>)
  return ordered ? <ol start={Number.parseInt(lines[0], 10) || 1}>{body}</ol> : <ul>{body}</ul>
}

function Table({ lines }: { lines: string[] }) {
  const cells = (line: string) => line.trim().replace(/^\||\|$/g, '').split('|').map(c => c.trim())
  const [head, , ...rows] = lines
  return (
    <div className="legal-table" tabIndex={0} role="region" aria-label="표">
      <table data-cols={cells(head).length}>
        <thead><tr>{cells(head).map((c, i) => <th key={i} scope="col">{inline(c)}</th>)}</tr></thead>
        <tbody>{rows.map((row, i) => <tr key={i}>{cells(row).map((c, j) => j === 0 ? <th key={j} scope="row">{inline(c)}</th> : <td key={j}>{inline(c)}</td>)}</tr>)}</tbody>
      </table>
    </div>
  )
}

export default function LegalMarkdown({ text }: { text: string }) {
  const blocks = text.replace(/\r\n/g, '\n').split(/\n{2,}/).map(b => b.replace(/\s+$/, '')).filter(Boolean)
  return (
    <div className="legal-body">
      {blocks.map((block, i) => {
        const lines = block.split('\n')
        const heading = /^(#{1,3})\s+(.*)$/.exec(block)
        if (heading && lines.length === 1) {
          const level = heading[1].length
          return level === 1 ? <h1 key={i}>{heading[2]}</h1> : level === 2 ? <h2 key={i}>{heading[2]}</h2> : <h3 key={i}>{heading[2]}</h3>
        }
        if (lines.every(l => l.trim().startsWith('|'))) return <Table key={i} lines={lines} />
        if (ITEM.test(lines[0].trim()) && lines.every(l => ITEM.test(l.trim()) || SUB_ITEM.test(l))) return <List key={i} lines={lines} />
        return <p key={i}>{lines.map((l, j) => <span key={j}>{j > 0 && <br />}{inline(l)}</span>)}</p>
      })}
    </div>
  )
}
