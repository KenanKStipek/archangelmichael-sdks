// The made-up service: it answers what a case says, and notes everything in a request that isn't as it has to be.
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { createServer } from 'node:http';
import { createServer as createTlsServer } from 'node:https';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { isDeepStrictEqual } from 'node:util';

const VERSION = '0.1.0';
const MIB = 1024 * 1024;

// What an HTTP library of a language sends by itself. Anything else would say something about somebody.
const HEADERS = new Set(
  (
    'host connection content-type content-length transfer-encoding user-agent authorization ' +
    'accept accept-encoding accept-language accept-charset keep-alive te sec-fetch-mode ' +
    'cache-control pragma check-nonce'
  ).split(' '),
);

/** How many U+FFFD come of a broken character differs between the languages; that it is no half one, doesn't. */
export const whole = (value) => {
  if (typeof value === 'string') return value.toWellFormed().replace(/�+/g, '�');
  if (Array.isArray(value)) return value.map(whole);
  if (value === null || typeof value !== 'object') return value;
  return Object.fromEntries(Object.entries(value).map(([k, v]) => [whole(k), whole(v)]));
};

export const same = (a, b) => isDeepStrictEqual(whole(a), whole(b));

/** What makes the text that came back out of the one that was sent, by its places in bytes. */
function foundIn(message, sent, text, values) {
  if (sent === text) return [];
  const bytes = (part) => Buffer.byteLength(part);
  const byLength = Object.entries(values).sort(([, a], [, b]) => b.length - a.length);
  const found = [];
  let made = '';
  for (let at = 0; at < sent.length;) {
    const put = byLength.find(([, value]) => sent.startsWith(value, at));
    if (put) {
      const [name, value] = put;
      const start = bytes(sent.slice(0, at));
      found.push({
        message,
        start,
        end: start + bytes(value),
        names: ['sensitive.value'],
        text: name,
      });
    }
    made += put ? put[0] : sent[at];
    at += put ? put[1].length : 1;
  }
  if (made === text) return found;
  // Something was cut out, or put in otherwise: all between what is the same at the beginning and at the end.
  const [a, b] = [[...sent], [...text]];
  let same = 0;
  while (same < Math.min(a.length, b.length) && a[same] === b[same]) same++;
  let end = 0;
  while (end < Math.min(a.length, b.length) - same && a.at(-1 - end) === b.at(-1 - end)) end++;
  const start = bytes(a.slice(0, same).join(''));
  const length = bytes(a.slice(same, a.length - end).join(''));
  const put = b.slice(same, b.length - end).join('');
  return [{ message, start, end: start + length, names: ['pattern.something'], text: put }];
}

/** A finished check, as the contract has it. `answer` is a case's shorthand for what differs. */
function finished(answer, sent) {
  const { texts, change, without = [] } = answer;
  const plain =
    'ok messages found attack secrets not_in_answers not_in_tools not_in_links known'.split(' ');
  const values = (answer.known ?? sent.known)?.values ?? {};
  const names = Object.keys(values);
  const textOf = (m, i) => texts?.[i] ?? m.content;
  const body = {
    id: 'chk_1',
    ok: true,
    messages: sent.messages.map((m, i) => ({ role: m.role, content: textOf(m, i) })),
    found: sent.messages.flatMap((m, i) => foundIn(i, m.content, textOf(m, i), values)),
    attack: false,
    secrets: names.filter((name) => name.startsWith('SECRET_')),
    not_in_answers: [],
    not_in_tools: [],
    // Most values never stood in a web address.
    not_in_links: names,
    known: sent.known ?? { values: {}, state: '' },
    ...Object.fromEntries(plain.filter((k) => k in answer).map((k) => [k, answer[k]])),
    ...change,
  };
  for (const field of without) delete body[field];
  return JSON.stringify(body);
}

let certificate;
/** One that nobody vouches for, made anew so that no private key lies in the repository. */
function selfSigned() {
  if (certificate) return certificate;
  const dir = mkdtempSync(join(tmpdir(), 'am-cases-'));
  const [key, cert] = [join(dir, 'key'), join(dir, 'cert')];
  const args =
    'req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=localhost -addext subjectAltName=DNS:localhost';
  execFileSync('openssl', [...args.split(' '), '-keyout', key, '-out', cert], { stdio: 'ignore' });
  certificate = { key: readFileSync(key), cert: readFileSync(cert) };
  rmSync(dir, { recursive: true });
  return certificate;
}

const listen = (server) =>
  new Promise((done, fail) => {
    server.once('error', fail).listen(0, '127.0.0.1', () => done(server.address().port));
  });

/** Every Check-Nonce that ever came, from any client: no two requests may have the same. */
const nonces = new Set();

export class Service {
  key = '';
  /** What was wrong, in words. */
  problems = [];
  /** Second answers that are still to come. */
  toCome = 0;
  /** When each request came, in milliseconds. */
  times = [];
  connections = 0;
  #queue = [];
  #open = 0;
  #late = new Set();
  #last;

  static async start({ language, together = false, tls = false }) {
    const service = new Service();
    Object.assign(service, { language, together });
    const answer = (q, r) =>
      service.#answer(q, r).catch((e) => {
        service.problems.push(`the service failed: ${e.stack}`);
        r.destroy();
      });
    service.server = tls ? createTlsServer(selfSigned(), answer) : createServer(answer);
    service.server.keepAliveTimeout = 60_000;
    service.server.on('connection', () => service.connections++);
    service.elsewhere = createServer((_, r) => {
      service.problems.push('a redirect was followed');
      r.end();
    });
    const port = await listen(service.server);
    service.url = `${tls ? 'https' : 'http'}://localhost:${port}`;
    service.other = `http://localhost:${await listen(service.elsewhere)}/v1/check`;
    return service;
  }

  /**
   * The requests that must come next, in this order; "echo": any number, each answered with its own texts;
   * { again_ms }: any number, each answered twice, the second time so much later.
   */
  expect(sends) {
    this.#queue = Array.isArray(sends) ? [...sends] : sends;
  }

  /** Call after a step: what was awaited and didn't come. */
  settle() {
    if (Array.isArray(this.#queue) && this.#queue.length)
      this.problems.push(`${this.#queue.length} request(s) didn't come`);
    this.#queue = [];
  }

  stop() {
    for (const timer of this.#late) clearInterval(timer);
    for (const server of [this.server, this.elsewhere]) {
      server.closeAllConnections();
      server.close();
    }
  }

  async #answer(request, response) {
    this.times.push(performance.now());
    this.#open++;
    const over = () => {
      this.#open--;
      over.done = true;
    };
    response.once('close', () => over.done || over());
    if (this.#open > 1 && !this.together)
      this.problems.push('two requests were open at once in one chat');

    const nonce = this.#nonce(request);
    const early = this.#queue[0]?.answer;
    if (early?.how === 'break_early' || early?.how === 'early') {
      this.#queue.shift();
      return this.#breakEarly(response, early);
    }
    const pieces = [];
    for await (const piece of request) pieces.push(piece);
    const body = this.#read(request, Buffer.concat(pieces));
    const next = this.#next(body);
    if (!next) {
      response.writeHead(500, { 'content-type': 'application/json' });
      return response.end(
        '{"error":"no such request in this case","code":"internal","id":"chk_0"}',
      );
    }
    const { waits_for = 1, after_ms = 0 } = next.answer ?? {};
    if (waits_for > 1) {
      // Counted, not timed: a million letters of another case can keep this process from reading for seconds.
      for (let i = 0; this.#open < waits_for && i < 1000; i++) await sleep(5);
      if (this.#open < waits_for) this.problems.push('two chats waited for each other');
      await sleep(50); // the other one sees both, too
    }
    await sleep(after_ms);
    this.#send(response, next, body, nonce);
  }

  /** The question's nonce, and beside it the ones that would be wrong. */
  #nonce({ headers }) {
    const nonce = headers['check-nonce'] ?? '';
    if (!/^[A-Za-z0-9_-]{22}$/.test(nonce)) this.problems.push(`Check-Nonce is ${nonce}`);
    if (nonces.has(nonce)) this.problems.push('two requests have the same Check-Nonce');
    nonces.add(nonce);
    const swapped = nonce.replace(/[a-z]/gi, (c) => (c < 'a' ? c.toLowerCase() : c.toUpperCase()));
    const last = this.#last ?? 'none-was-before-this-1';
    this.#last = nonce;
    const [double, spaced] = [[nonce, nonce], `${nonce} \t`];
    return { right: nonce, last, swapped, double, spaced, other: 'AAAAAAAAAAAAAAAAAAAAAA' };
  }

  /** Says what it has to say before the body is read, and cuts the line: what is still under way comes back as a break. */
  #breakEarly(response, { status, body, half }) {
    const { socket } = response;
    if (!status) return socket.resetAndDestroy();
    if (half) {
      response.writeHead(status, { 'content-type': 'application/json', 'content-length': 500 });
      return response.write(JSON.stringify(body), () =>
        setTimeout(() => socket.resetAndDestroy(), 50),
      );
    }
    response.writeHead(status, { 'content-type': 'application/json', connection: 'close' });
    return response.end(JSON.stringify(body), () => setTimeout(() => socket.resetAndDestroy(), 5));
  }

  /** The body, and what is wrong with the request. */
  #read(request, bytes) {
    const wrong = (what) => this.problems.push(what);
    const { headers } = request;
    if (request.method !== 'POST' || request.url !== '/v1/check')
      wrong(`asked for ${request.method} ${request.url}`);
    if (headers.authorization !== `Bearer ${this.key}`) wrong('the Authorization header is wrong');
    if (!/^application\/json(; ?charset=utf-8)?$/i.test(headers['content-type'] ?? ''))
      wrong(`Content-Type is ${headers['content-type']}`);
    const agent = `archangelmichael-${this.language}/${VERSION}`;
    if (headers['user-agent'] !== agent)
      wrong(`User-Agent is ${headers['user-agent']}, not ${agent}`);
    for (const name of Object.keys(headers)) if (!HEADERS.has(name)) wrong(`a header ${name}`);
    let text;
    try {
      text = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes);
      const body = JSON.parse(text);
      for (const [escape, code] of text.matchAll(/\\(?:u([0-9a-f]{4})|.)/gi))
        if (escape === '\\/' || (code && !/^(00[01].|007f|2028|2029)$/i.test(code)))
          wrong(`${escape} isn't sent as a letter`);
      return body;
    } catch (e) {
      wrong(`the body can't be read: ${e.message}`);
      return { messages: [] };
    }
  }

  #next(body) {
    if (this.#queue === 'echo') return {};
    if (this.#queue.again_ms !== undefined) {
      const [value] = /\S+@\S+/.exec(body.messages[0].content);
      const known = { values: { EMAIL_1: value }, state: '' };
      return { answer: { texts: ['I am EMAIL_1'], known, again_ms: this.#queue.again_ms } };
    }
    const at = this.together ? this.#queue.findIndex((n) => same(n.body, body)) : 0;
    const [next] = this.#queue.splice(Math.max(at, 0), 1);
    if (!next) this.problems.push(`a request too many: ${JSON.stringify(body).slice(0, 500)}`);
    else if (next.body && !same(next.body, body))
      this.problems.push(
        `sent ${JSON.stringify(body).slice(0, 1000)}\n      not  ${JSON.stringify(next.body).slice(0, 1000)}`,
      );
    return next;
  }

  #send(response, next, sent, nonce) {
    const answer = next.answer ?? next;
    const { status = 200, headers = {}, how } = answer;
    const { socket } = response;
    const fill = (text) => text.replaceAll('{elsewhere}', this.other).replaceAll('{key}', this.key);
    const right = Buffer.from(finished(answer, sent));
    const head = { 'content-type': 'application/json' };
    const given = nonce[answer.nonce ?? 'right'];
    if (given) head['check-nonce'] = given;
    for (const [name, value] of Object.entries(headers)) head[name] = fill(value);
    const drip = (write) => this.#late.add(setInterval(write, 100));

    if (how === 'close') return socket.destroy();
    // Closed on our side too: Java leaves such a connection lying open, and the next try would count as a second one.
    if (how === 'noise') return socket.end('SSH-2.0-OpenSSH_9.9\r\n\r\n', () => socket.destroy());
    if (how === 'hang') return undefined;
    if (how === 'drip_header') {
      socket.write('HTTP/1.1 200 OK\r\ncontent-length: 900\r\nx-slow: ');
      return drip(() => socket.writable && socket.write('a'));
    }
    if (how === 'drip') {
      response.writeHead(200, { ...head, 'content-length': right.length + 5000 });
      response.write(right);
      return drip(() => response.write(' '));
    }
    if (how === 'cut') {
      // The JSON is whole, the answer isn't: only its length tells.
      response.writeHead(200, { ...head, 'content-length': right.length + 10 });
      return response.write(right, () => setTimeout(() => socket.destroy(), 20));
    }

    if (how === 'hints') response.writeEarlyHints({ link: '</x>; rel=preload' });
    if (answer.again_ms !== undefined) {
      const lines = Object.entries({ ...head, 'content-length': right.length });
      const again = `HTTP/1.1 200 OK\r\n${lines.map((l) => l.join(': ')).join('\r\n')}\r\n\r\n${right}`;
      this.toCome++;
      const out = () => this.toCome--;
      const send = () => (socket.writable ? socket.write(again, out) : out());
      response.once('finish', () => (answer.again_ms ? setTimeout(send, answer.again_ms) : send()));
    }

    const bodies = {
      hints: () => right,
      half: () => right.subarray(0, right.length - 20),
      more: () => Buffer.concat([right, right]),
      bytes: () => Buffer.from(right.toString().replace('Write', 'Wrîte'), 'latin1'),
      deep: () => `{"id":"chk_1","ok":true,"messages":${'['.repeat(2e5)}${']'.repeat(2e5)}}`,
      huge: () => Buffer.concat([Buffer.alloc(33 * MIB, ' '), right]),
    };
    let body = right;
    if (how) body = bodies[how]();
    else if ('raw' in answer) body = answer.raw;
    else if ('body' in answer) body = fill(JSON.stringify(answer.body));
    response.writeHead(status, head);
    response.end(body, () => {
      if (answer.hangs_up) setTimeout(() => socket.destroy(), 10);
    });
  }
}

export const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
