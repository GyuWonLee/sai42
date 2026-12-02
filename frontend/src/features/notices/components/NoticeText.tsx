// Emphasize literal thresholds and amounts, without rewriting the source or marking legal article numbers.
const CONDITION_VALUE = /((?:최근\s*)?\d+(?:[.,]\d+)*\s*(?:개월|개사|천만\s*원|억\s*원|년|건|명|점)(?:\s*(?:이내|이상|이하))?|업종코드\s*\d+)/g

export default function NoticeText({ text }: { text: string }) {
  return <>{text.split(CONDITION_VALUE).map((part, index) => index % 2
    ? <mark key={index} className="notice-key-highlight">{part}</mark>
    : part)}</>
}
