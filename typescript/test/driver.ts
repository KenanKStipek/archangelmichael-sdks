// Does with the SDK what cases/run.mjs says, line by line (cases/README.md).
import { inspect } from 'node:util';
import { ArchangelError, ArchangelMichael, type Safe } from '../src/index.ts';

const held = new Map<string, any>();
const clock = Date.now;
let later = 0;
Date.now = () => clock() + later;

const print = (x: unknown) => [inspect(x, { depth: 9 }), String(x), JSON.stringify(x)].join('\n');

function told(e: unknown) {
  if (!(e instanceof ArchangelError)) return { other: true, printed: print(e) };
  const { code, status, id, field, message } = e;
  return {
    code,
    status,
    id,
    field,
    message,
    printed: `${print(e)}\n${e.stack}\n${inspect(e.cause)}`,
  };
}
const orError = (read: () => unknown) => {
  try {
    return read();
  } catch (e) {
    return { error: told(e) };
  }
};
const look = (safe: Safe) => ({
  ok: safe.ok,
  text: orError(() => safe.text),
  messages: orError(() => safe.messages),
  found: safe.found,
  attack: safe.attack,
  known: safe.known,
  printed: print(safe),
});

async function collect(stream: AsyncIterable<string>) {
  let all = '';
  for await (const piece of stream) all += piece;
  return all;
}

const orders: Record<string, (o: any) => unknown> = {
  begin() {
    held.clear();
    later = 0;
  },
  client({ as, key, url }) {
    held.set(as, new ArchangelMichael({ key: key ?? undefined, url }));
  },
  async check({ on, as, text, messages, known }) {
    const safe = await held.get(on).check(text ?? messages, known && { known });
    held.set(as, safe);
    return look(safe);
  },
  look: ({ on }) => look(held.get(on)),
  restore: ({ on, text, secrets, links }) => held.get(on).restore(text, { secrets, links }),
  async restore_stream({ on, pieces, secrets, links }) {
    let read = 0;
    const count = function* () {
      for (const piece of pieces) {
        read++;
        yield piece;
      }
    };
    const out: [number, string][] = [];
    for await (const piece of held.get(on).restoreStream(count(), { secrets, links }))
      out.push([read, piece]);
    return out;
  },
  /** As one piece for each letter, and cut at every place into two and into three. */
  async restore_cuts({ on, text, secrets, links }) {
    const letters = [...text];
    const part = (a: number, b?: number) => letters.slice(a, b).join('');
    const results = new Set<string>();
    let cuts = 0;
    const attempt = async (pieces: string[]) => {
      cuts++;
      results.add(await collect(held.get(on).restoreStream(pieces, { secrets, links })));
    };
    await attempt(letters);
    for (let i = 1; i < letters.length; i++) {
      await attempt([part(0, i), part(i)]);
      for (let j = i + 1; j < letters.length; j++) await attempt([part(0, i), part(i, j), part(j)]);
    }
    return { results: [...results], cuts };
  },
  restore_tool: ({ on, text, secrets, leave_names }) =>
    held.get(on).restoreTool(text, { secrets, leaveNames: leave_names }),
  clock({ seconds }) {
    later += seconds * 1000;
  },
  async fill({ on, chats, letters }) {
    for (let i = 0; i < chats; i++) await held.get(on).check(`${i} ${'x'.repeat(letters)}`);
  },
  spoil({ on }) {
    const safe = held.get(on);
    safe.messages[0].content = 'spoilt';
    safe.messages.push({ role: 'assistant', content: 'spoilt' });
    for (const f of safe.found) f.names[0] = f.text = 'spoilt';
    safe.found.push({ names: ['spoilt'] });
    safe.known.values.EMAIL_1 = 'spoilt';
  },
};

async function obey(line: string) {
  const { nr, ...order } = JSON.parse(line);
  let reply: object;
  if (!(order.do in orders)) reply = { unknown: true };
  else {
    try {
      reply = { got: (await orders[order.do]!(order)) ?? {} };
    } catch (e) {
      reply = { error: told(e) };
    }
  }
  process.stdout.write(`${JSON.stringify({ nr, ...reply })}\n`);
}

// Lines end with \n alone: readline would also cut at U+2028, which JSON may hold.
let rest = '';
process.stdin.setEncoding('utf8').on('data', (data: string) => {
  const parts = (rest + data).split('\n');
  rest = parts.pop()!;
  for (const line of parts) void obey(line);
});
