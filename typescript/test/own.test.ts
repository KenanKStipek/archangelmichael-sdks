// What only this language can get wrong. Everything else is in cases.
import { createServer, type Server } from 'node:http';
import type { AddressInfo } from 'node:net';
import { afterAll, beforeAll, expect, expectTypeOf, test, vi } from 'vitest';
import { ArchangelMichael, type Message, type ReadyMessage } from '../src/index.ts';

let server: Server;
let am: ArchangelMichael;
const asked: Message[][] = [];

beforeAll(async () => {
  server = createServer((request, response) => {
    let body = '';
    request.setEncoding('utf8').on('data', (piece: string) => (body += piece));
    request.on('end', () => {
      response.setHeader('check-nonce', String(request.headers['check-nonce']));
      response.end(answer(body));
    });
  });
  const answer = (body: string) => {
    const { messages, known = { values: {}, state: '' } } = JSON.parse(body);
    asked.push(messages);
    const lists = { secrets: [], not_in_answers: [], not_in_tools: [], not_in_links: [] };
    const nothing = { found: [], attack: false, ...lists };
    return JSON.stringify({ id: 'chk_1', ok: true, messages, known, ...nothing });
  };
  await new Promise<void>((done) => server.listen(0, '127.0.0.1', done));
  const { port } = server.address() as AddressInfo;
  am = new ArchangelMichael({ key: 'am_test_CANARY', url: `http://127.0.0.1:${port}` });
});
afterAll(() => void server.close());

test("fetch isn't used: Next.js 14 has one of its own that writes answers to the disk", async () => {
  const fetch = vi.spyOn(globalThis, 'fetch').mockRejectedValue(new Error('used'));
  expect((await am.check('Kept nowhere')).text).toBe('Kept nowhere');
  expect(fetch).not.toHaveBeenCalled();
  fetch.mockRestore();
  asked.length = 0;
});

test('a list that changes while the check is under way', async () => {
  const chat = [{ role: 'user', content: 'Hello' }];
  const first = am.check(chat);
  chat[0]!.content = 'not checked';
  chat.push({ role: 'user', content: 'nor this' });
  expect((await first).messages).toEqual([{ role: 'user', content: 'Hello' }]);

  const next = [{ role: 'user', content: 'More' }];
  const second = (await first).check(next);
  next.push({ role: 'user', content: 'not checked' });
  expect((await second).messages).toEqual([{ role: 'user', content: 'More' }]);
  expect(asked.flat().map((m) => m.content)).toEqual(['Hello', 'More']);
});

test('a stream that somebody else opens, such as fetch', async () => {
  const safe = await am.check('Hello', { known: { values: { EMAIL_1: 'a@b.co' }, state: '' } });
  const pieces = new ReadableStream<string>({
    start(controller) {
      for (const piece of ['Hi EMA', 'IL_1!']) controller.enqueue(piece);
      controller.close();
    },
  });
  let all = '';
  for await (const piece of safe.restoreStream(pieces)) all += piece;
  expect(all).toBe('Hi a@b.co!');
});

test("a provider's own type for messages takes ours", () => {
  type OpenAI =
    | { role: 'system' | 'developer' | 'user'; content: string | object[]; name?: string }
    | { role: 'assistant'; content?: string | null; tool_calls?: object[] }
    | { role: 'tool'; content: string; tool_call_id: string };
  type Anthropic = { role: 'user' | 'assistant'; content: string | object[] };
  expectTypeOf<ReadyMessage>().toExtend<OpenAI>();
  expectTypeOf<ReadyMessage>().toExtend<Anthropic>();
});
