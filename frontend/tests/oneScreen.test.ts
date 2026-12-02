import assert from 'node:assert/strict'
import test from 'node:test'
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join, relative, sep } from 'node:path'
import baseline from './oneScreenBaseline.json' with { type: 'json' }

/*
 * 화면 코드는 하나(11-11): npm run dev와 npm run dev:demo의 차이는 데이터를 어디서 받느냐 하나뿐이다.
 * 화면(pages · components · hooks)은 시연인지 서버인지 묻지 않고 같은 API 함수만 부른다.
 * 시연 데이터는 가짜 서버(api 요청 통로)가 API 응답과 같은 모양으로 돌려준다.
 *
 * 아직 옮기지 못한 파일은 oneScreenBaseline.json에 남은 개수로 적어 두었다. 개수는 줄기만 해야 한다.
 * 옮겨서 줄었으면 기준 파일의 숫자도 같이 줄인다(0이 되면 줄을 지운다).
 */
const RULES: Record<string, RegExp> = {
  'DEMO_MODE/USE_SERVER': /\b(DEMO_MODE|USE_SERVER)\b/g,
  'user.server': /\buser\??\.server\b/g,
  // 시연 데이터를 만드는 곳(가짜 서버 · 변환기)을 화면이 직접 가져다 쓰지 않는다. 시연 · 서버 모두 같은 예시를 쓰는 소개 화면의 예시 공고는 갈림이 아니라 괜찮다
  'demo source import': /^import [^\n]*from '[^']*(demoNoticeAdapter|demoPreparationServer|demoNoticeServer)'/gm,
}
const SRC = join(import.meta.dirname, '..', 'src')
const SCREEN_DIR = /[\\/]features[\\/][^\\/]+[\\/](pages|components|hooks)$/

function screenFiles(dir: string, found: string[] = []) {
  for (const name of readdirSync(dir)) {
    const path = join(dir, name)
    if (statSync(path).isDirectory()) screenFiles(path, found)
    else if (/\.tsx?$/.test(name) && SCREEN_DIR.test(dir)) found.push(path)
  }
  return found
}

export function scanScreens() {
  const counts: Record<string, Record<string, number>> = {}
  for (const path of screenFiles(SRC)) {
    const text = readFileSync(path, 'utf8')
    const hits = Object.fromEntries(Object.entries(RULES).map(([rule, pattern]) => [rule, text.match(pattern)?.length ?? 0]).filter(([, count]) => count))
    if (Object.keys(hits).length) counts[relative(SRC, path).split(sep).join('/')] = hits
  }
  return counts
}

test('화면은 시연 · 서버를 가르지 않는다(남은 개수는 늘지 않는다)', () => {
  const allowed = baseline as Record<string, Record<string, number>>
  const problems: string[] = []
  for (const [file, hits] of Object.entries(scanScreens())) {
    for (const [rule, count] of Object.entries(hits)) {
      const limit = allowed[file]?.[rule] ?? 0
      if (count > limit) problems.push(`${file}: ${rule} ${count}곳 (허용 ${limit}) — 화면에서 가르지 말고 데이터 통로(가짜 서버 · companyIdOf)로 옮길 것`)
    }
  }
  assert.deepEqual(problems, [])
})
