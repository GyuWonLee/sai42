import { answerBlocks } from '../lib/answerBlocks'

export function AnswerText({ text }: { text: string }) {
  return (
    <div className="assistant-answer">
      {answerBlocks(text).map((block, i) => {
        if (block.kind === 'list') {
          const List = block.items[0].number === undefined ? 'ul' : 'ol'
          return <List key={i} className="assistant-answer-list">
            {block.items.map((item, j) => <li key={j} value={item.number}>{item.label && <strong>{item.label}</strong>}{item.label ? ` ${item.text}` : item.text}</li>)}
          </List>
        }
        if (block.kind === 'table') return (
          <div key={i} className="assistant-answer-table" role="region" aria-label="답변 표" tabIndex={0}>
            <table><thead><tr>{block.headers.map((cell, j) => <th scope="col" key={j}>{cell}</th>)}</tr></thead>
              <tbody>{block.rows.map((row, j) => <tr key={j}>{row.map((cell, k) => <td key={k}>{cell}</td>)}</tr>)}</tbody>
            </table>
          </div>
        )
        return block.kind === 'next' ? (
          <p key={i} className="assistant-answer-next"><strong>다음 할 일</strong> {block.text}</p>
        ) : (
          <p key={i} className={i === 0 ? 'assistant-answer-lead' : undefined}>{block.text}</p>
        )
      })}
    </div>
  )
}
