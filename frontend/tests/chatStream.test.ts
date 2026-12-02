import assert from 'node:assert/strict'
import test from 'node:test'
import { createSseParser, readChatStream, ChatStreamError, type ChatEvent } from '../src/features/chat/lib/chatStream'

const frame = (event: string, data: unknown) => `event: ${event}\r\ndata: ${JSON.stringify(data)}\r\n\r\n`
const response = (text: string, size = 1) => {
  const bytes = new TextEncoder().encode(text)
  let offset = 0
  return new Response(new ReadableStream<Uint8Array>({ pull(controller) {
    if (offset === bytes.length) { controller.close(); return }
    controller.enqueue(bytes.slice(offset, offset + size)); offset = Math.min(offset + size, bytes.length)
  } }), { headers: { 'Content-Type': 'text/event-stream;charset=UTF-8' } })
}
test('POST SSE: one-byte UTF-8/CRLF chunks keep Korean text and ignore heartbeat/unknown events', async () => {
  const events: ChatEvent[] = []
  const body = ':keep-alive\r\n\r\n' + frame('message.started', { messageId: 'answer' }) + frame('future.event', { ok: true }) + frame('message.progress', { phase: 'GENERATING' }) + frame('delta', { text: '조건과 근거 ✓' }) + frame('message.completed', { messageId: 'answer' })
  await readChatStream(response(body), event => events.push(event), new AbortController().signal)
  assert.deepEqual(events.map(event => event.type), ['message.started', 'message.progress', 'delta', 'message.completed'])
  assert.deepEqual(events[2], { type: 'delta', data: { text: '조건과 근거 ✓' } })
})
test('SSE framing accumulates multiline data and ignores unclosed final frames', () => {
  const events: [string, string][] = []
  const parse = createSseParser((name, data) => events.push([name, data]))
  parse('event: delta\ndata: {\ndata: "text":"답변"\ndata: }\n')
  assert.equal(events.length, 0)
  parse('\nid: 5\nretry: 999\nevent: message.completed\ndata: {"messageId":"a"}')
  assert.deepEqual(events, [['delta', '{\n"text":"답변"\n}']])
})
test('EOF after delta is not completion, including an unterminated completed frame', async () => {
  for (const suffix of ['', 'event: message.completed\ndata: {"messageId":"a"}']) {
    await assert.rejects(readChatStream(response(frame('delta', { text: '부분 답변' }) + suffix, 2048), () => {}, new AbortController().signal), ChatStreamError)
  }
})
test('SSE error and malformed known payloads require history recovery', async () => {
  for (const body of [frame('error', { code: 'HISTORY_RECOVERY_REQUIRED', status: 'RESERVED' }), 'event: delta\ndata: {broken}\n\n', frame('delta', { content: 'wrong field' }), frame('references', { items: {} })]) {
    await assert.rejects(readChatStream(response(body, 7), () => {}, new AbortController().signal), ChatStreamError)
  }
})
test('a completed event ends the reader without waiting for the server to close', async () => {
  let cancelled = false
  const stream = new ReadableStream<Uint8Array>({ start(controller) { controller.enqueue(new TextEncoder().encode(frame('message.completed', { messageId: 'a' }))) }, cancel() { cancelled = true } })
  await readChatStream(new Response(stream), () => {}, new AbortController().signal)
  assert.equal(cancelled, true)
})
test('aborting a blocked reader releases it; an idle connection requires recovery', async () => {
  const controller = new AbortController()
  const wait = readChatStream(new Response(new ReadableStream()), () => {}, controller.signal)
  controller.abort()
  await assert.rejects(wait, { name: 'AbortError' })
  await assert.rejects(readChatStream(new Response(new ReadableStream()), () => {}, new AbortController().signal, 5), (error: unknown) => error instanceof ChatStreamError && error.code === 'STREAM_TIMEOUT')
})
