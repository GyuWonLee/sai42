

/** 원문과 회사 기록에 함께 나오는 낱말만 칠한다. 문장 전체를 칠하면 무엇이 맞았는지 보이지 않는다 */
export function Hit({ text, words }: { text: string; words: string[] }) {
  if (words.length === 0) return <>{text}</>
  // 낱말은 FIELD_WORDS에 적어 둔 한글뿐이라 정규식 특수문자를 따로 처리하지 않는다
  const re = new RegExp(`(${words.join('|')})`)
  return (
    <>
      {text.split(re).map((part, i) =>
        i % 2 ? (
          <mark key={i} className="bg-mint/60 px-px text-inherit">
            {part}
          </mark>
        ) : (
          part
        ),
      )}
    </>
  )
}
