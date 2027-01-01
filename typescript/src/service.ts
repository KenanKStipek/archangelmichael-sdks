import { randomBytes } from 'node:crypto';
import * as http from 'node:http';
import * as https from 'node:https';
import { ArchangelError, errorOf, ID, TOO_MUCH } from './error.ts';
import { putBackAll } from './restore.ts';

/** What a chat knows: the value behind each name, and a text of ours. Read nothing in it but `values`. */
export interface Known {
  values: Record<string, string>;
  state: string;
  [later: string]: unknown;
}

export interface Found {
  /** Which message it is in, from 0. */
  message: number;
  /** Its place in the text that you gave, in bytes of UTF-8. */
  start: number;
  end: number;
  /** What it is, such as `sensitive.email` or `pattern.instruction_override`. */
  names: string[];
  /** What stands there now; null: it was left as it is. */
  text: string | null;
}

export interface Answer {
  id: string;
  ok: boolean;
  messages: { role: string; content: string }[] | null;
  found: Found[];
  attack: boolean;
  secrets: string[];
  not_in_answers: string[];
  not_in_tools: string[];
  not_in_links: string[];
  known: Known;
}

const VERSION = '0.1.0';
const LARGEST = 32 * 1024 * 1024;
/** What the service takes today. */
export const LARGEST_BODY = 1024 * 1024;

type Fields = Record<string, unknown>;
export const isObject = (x: unknown): x is Fields =>
  typeof x === 'object' && x !== null && !Array.isArray(x);
const isText = (x: unknown): x is string => typeof x === 'string';
const isPlace = (x: unknown): x is number => Number.isSafeInteger(x) && Number(x) >= 0;
const isListOf = (x: unknown, is: (item: unknown) => boolean) => Array.isArray(x) && x.every(is);

const IS_NAME = /^[A-Z][A-Z0-9_]*_[1-9][0-9]*$/;

export function isKnown(x: unknown): x is Known {
  if (!isObject(x) || !isObject(x.values) || !isText(x.state)) return false;
  return Object.entries(x.values).every(([name, v]) => IS_NAME.test(name) && isText(v) && v !== '');
}

/** Whether it is what the contract says, for these messages. */
function isAnswer(x: unknown, sent: Message[]): x is Answer {
  if (!isObject(x)) return false;
  const isFound = (f: unknown) =>
    isObject(f) &&
    isPlace(f.message) &&
    f.message < sent.length &&
    isPlace(f.start) &&
    isPlace(f.end) &&
    isListOf(f.names, isText) &&
    (f.text === null || isText(f.text));
  const { messages } = x;
  const areSent =
    Array.isArray(messages) &&
    messages.length === sent.length &&
    sent.every(({ role }, i) => {
      const m: unknown = messages[i];
      return isObject(m) && m.role === role && isText(m.content);
    });
  return (
    isText(x.id) &&
    (x.ok === true ? areSent : x.ok === false && messages === null) &&
    isListOf(x.found, isFound) &&
    typeof x.attack === 'boolean' &&
    isListOf(x.secrets, isText) &&
    isListOf(x.not_in_answers, isText) &&
    isListOf(x.not_in_tools, isText) &&
    isListOf(x.not_in_links, isText) &&
    isKnown(x.known)
  );
}

/** Whether what `found` says, put into what was sent, gives what came back, byte for byte. */
function isTrue(answer: Answer, sent: Message[]): boolean {
  const places = Map.groupBy(answer.found, (f) => f.message);
  return (answer.messages ?? []).every(({ content }, i) => {
    const bytes = Buffer.from(sent[i]!.content);
    const parts: Buffer[] = [];
    const behindNames: number[] = [];
    let at = 0;
    let length = 0;
    const add = (part: Buffer) => (length += parts[parts.push(part) - 1]!.length);
    for (const { start, end, text } of places.get(i) ?? []) {
      if (text === null) continue; // it was left
      if (start < at || end < start || end > bytes.length) return false;
      add(bytes.subarray(at, start));
      add(Buffer.from(text));
      at = end;
      if (!IS_NAME.test(text)) continue;
      const { values } = answer.known;
      if (!Object.hasOwn(values, text)) return false;
      // Its value stood there, or it is somebody else's. The place itself can hold names, as the AI's texts do. With one of
      // these signs in it the value can be written with escapes there: `bob%40example.com`, `ren\u00e9@…`, `&#64;`.
      const place = bytes.toString('utf8', start, end);
      const value = values[text]!;
      const stood = place.includes(value) || putBackAll(place, values).includes(value);
      if (!stood && !/[\\%&]/.test(place)) return false;
      behindNames.push(length);
    }
    add(bytes.subarray(at));
    const made = Buffer.concat(parts);
    // SECRET_1 with a 5 behind it would be another name.
    const isDigit = (byte = 0) => byte >= 0x30 && byte <= 0x39;
    return made.equals(Buffer.from(content)) && !behindNames.some((b) => isDigit(made[b]));
  });
}

export interface Message {
  role: string;
  content: string;
  /** These stay with their message. They aren't sent to us, so they aren't checked. */
  name?: string;
  tool_call_id?: string;
  id?: string;
}

/** https, or this computer: a key and a text go over nothing else. */
export function addressOf(url: string): string {
  const u = URL.parse(url);
  const here = u?.protocol === 'http:' && ['localhost', '127.0.0.1', '[::1]'].includes(u.hostname);
  const more = u && `${u.username}${u.password}${u.pathname.slice(1)}${u.search}${u.hash}`;
  if (u && more === '' && (u.protocol === 'https:' || here)) return u.origin;
  throw new ArchangelError('bad_address', 'The address has to be https://, a name, and no more');
}

interface Reply {
  status: number;
  headers: http.IncomingHttpHeaders;
  /** undefined: it's an answer to another question. */
  text: Buffer | undefined;
}

const NOT_OURS =
  "This isn't an answer to this check. If it says so each time, something on the way takes the header Check-Nonce away";

// Not fetch: Next.js 14 puts one of its own in its place, which writes the answers to the disk, with the values in them.
// And fetch can't close a connection on which somebody else's answer came.
// For the whole process, like the memory: a used connection saves half of the time.
const AGENTS = {
  'http:': new http.Agent({ keepAlive: true }),
  'https:': new https.Agent({ keepAlive: true }),
};

export const badAnswer = (id: string) =>
  new ArchangelError('bad_answer', "The answer isn't a finished check of this text", 200, id);

export class Service {
  readonly address: string;
  readonly key: string;

  constructor(address: string, key: string) {
    this.address = address;
    this.key = key;
  }

  /** One request, tried once more where that can help. `skipped`: messages before these that the service has seen. */
  async check(messages: Message[], known: Known | undefined, end: number, skipped = 0) {
    const body = JSON.stringify({
      messages: messages.map(({ role, content }) => ({ role, content })),
      known,
    });
    const { status, headers, text } = await this.#ask(Buffer.from(body), end);
    if (!text) throw new ArchangelError('bad_answer', NOT_OURS, status);
    const read = parsed(text);
    if (status !== 200) throw errorOf(status, read, headers['x-request-id'], skipped);
    // A name keeps its value as long as the chat lasts.
    const keeps = (answer: Answer) =>
      Object.entries(known?.values ?? {}).every(([n, value]) => answer.known.values[n] === value);
    if (isAnswer(read, messages) && (!read.ok || (keeps(read) && isTrue(read, messages))))
      return read;
    throw badAnswer(isObject(read) && isText(read.id) && ID.test(read.id) ? read.id : '');
  }

  async #ask(body: Buffer, end: number): Promise<Reply> {
    for (let last = false; ; last = true) {
      const reply = await this.#askOnce(body, end, last);
      const late = performance.now() >= end - 5; // a timer may be a little early
      if (reply) {
        const said = reply.headers['retry-after'] ?? '';
        const wait = /^\d+$/.test(said) ? Number(said) * 1000 : 1000;
        const again = reply.status === 429 || reply.status === 503;
        if (last || !again || performance.now() + wait >= end) return reply;
        await new Promise((done) => setTimeout(done, wait));
      } else if (late) throw new ArchangelError('timeout', 'No answer within 10 seconds');
      // The service says 413 and closes while we still send: then its answer is lost.
      else if (body.length > LARGEST_BODY) throw new ArchangelError('body_too_large', TOO_MUCH);
      else if (last) throw new ArchangelError('no_connection', "The service can't be reached");
    }
  }

  /** undefined: the connection broke, or the time was up. `fresh`: over a new connection, since used ones may be dead. */
  #askOnce(body: Buffer, end: number, fresh: boolean): Promise<Reply | undefined> {
    const nonce = randomBytes(16).toString('base64url');
    const isHttps = this.address.startsWith('https:');
    return new Promise((done) => {
      const request = (isHttps ? https : http).request(`${this.address}/v1/check`, {
        method: 'POST',
        agent: fresh ? false : AGENTS[isHttps ? 'https:' : 'http:'],
        headers: {
          Authorization: `Bearer ${this.key}`,
          'Content-Type': 'application/json',
          'Content-Length': body.length,
          'Check-Nonce': nonce,
          'User-Agent': `archangelmichael-typescript/${VERSION}`,
        },
        signal: AbortSignal.timeout(Math.max(0, Math.ceil(end - performance.now()))),
      });
      // Nothing of the library's error goes on: it can hold what was sent. The first `done` counts.
      request.on('error', () => done(undefined));
      request.on('response', (response) => {
        const { statusCode: status = 0, headers } = response;
        const drop = (text?: Buffer) => {
          request.destroy(); // and the connection with it
          done({ status, headers, text });
        };
        response.on('error', () => done(undefined));
        response.on('close', () => done(undefined)); // before the end, so it was cut off
        // An answer to another question: a proxy that says something twice would give each person the one before.
        if (status === 200 && headers['check-nonce'] !== nonce) return drop();
        const pieces: Buffer[] = [];
        let bytes = 0;
        response.on('data', (piece: Buffer) => {
          bytes += pieces[pieces.push(piece) - 1]!.length;
          if (bytes > LARGEST) drop(Buffer.alloc(0));
        });
        response.on('end', () => done({ status, headers, text: Buffer.concat(pieces) }));
      });
      request.end(body);
    });
  }
}

function parsed(text: Buffer): unknown {
  try {
    return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(text));
  } catch {
    return undefined; // and not the error, which quotes the answer
  }
}
