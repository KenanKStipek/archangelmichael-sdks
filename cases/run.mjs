// Runs the shared cases against the SDKs: node cases/run.mjs [language ...] [--only=words of a name]
//
// Each language has a driver, a small program that does with its SDK what it is told, line by line (README.md). It never
// hears which case it is in, so it can't leave one out. What a language can't do stands in languages.json, with the reason,
// and is printed. Ends with 1 if a case failed or is missing.
import { spawn } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { Service, same, sleep } from './service.mjs';

const HERE = new URL('./', import.meta.url);
const ROOT = fileURLToPath(new URL('../', HERE));
/** A file of cases. { of, times } is a long text, written short, and { message, times } so many of one. */
const read = (name) =>
  JSON.parse(readFileSync(new URL(name, HERE), 'utf8'), (_, x) => {
    if (typeof x?.of === 'string') return x.of.repeat(x.times);
    return Array.isArray(x)
      ? x.flatMap((m) => (m?.times ? Array(m.times).fill(m.message) : [m]))
      : x;
  });
const TEXT = 'Write to jane@example.com';
const RIGHT = {
  texts: ['Write to EMAIL_1'],
  known: { values: { EMAIL_1: 'jane@example.com' }, state: '' },
};

const without = (object, ...names) =>
  Object.fromEntries(Object.entries(object).filter(([name]) => !names.includes(name)));

/** Lines end with \n alone: readline would also cut at U+2028, which JSON may hold. */
function lines(stream, each) {
  let rest = '';
  stream.setEncoding('utf8').on('data', (data) => {
    const parts = (rest + data).split('\n');
    rest = parts.pop();
    parts.forEach(each);
  });
}

/** One process of a language's driver. */
export class Driver {
  #waiting = new Map();
  #count = 0;
  #said = '';

  constructor({ run: [command, ...args], bytes = false }, env = {}) {
    this.bytes = bytes;
    const rest = without(process.env, 'ARCHANGEL_API_KEY', 'ARCHANGEL_API_URL');
    this.process = spawn(command, args, { cwd: ROOT, env: { ...rest, ...env } });
    this.process.stderr.on('data', (data) => (this.#said = (this.#said + data).slice(-3000)));
    this.process.stdin.on('error', () => {});
    this.process.on('error', (e) => this.#end(e.message));
    this.process.on('close', (code) => this.#end(`ended with ${code}`));
    lines(this.process.stdout, (line) => {
      const reply = JSON.parse(line);
      this.#waiting.get(reply.nr)?.done(reply);
      this.#waiting.delete(reply.nr);
    });
  }

  #end(why) {
    this.ended = `the driver ${why}\n${this.#said}`;
    for (const { fail } of this.#waiting.values()) fail(new Error(this.ended));
    this.#waiting.clear();
  }

  ask(order) {
    if (this.ended) return Promise.reject(new Error(this.ended));
    const nr = ++this.#count;
    return new Promise((done, fail) => {
      const timer = setTimeout(
        () => fail(new Error('the driver gave no answer in 5 minutes')),
        300_000,
      );
      this.#waiting.set(nr, {
        done: (reply) => (clearTimeout(timer), done(reply)),
        fail: (e) => (clearTimeout(timer), fail(e)),
      });
      // Where texts are bytes, a JSON reader can't give half a character: the driver makes it out of U+E000.
      const half = (_, text) =>
        this.bytes && typeof text === 'string' ? text.replace(/\p{Cs}/gu, '\ue000') : text;
      this.process.stdin.write(`${JSON.stringify({ nr, ...order }, half)}\n`);
    });
  }
}

/** Every text in it that must not turn up in an error. */
const texts = (value) => {
  if (typeof value === 'string') return value.length > 3 ? [value] : [];
  return value && typeof value === 'object' ? Object.values(value).flatMap(texts) : [];
};
const contents = (order) =>
  [
    ...(order.text ? [order.text] : []),
    ...(Array.isArray(order.messages) ? order.messages.map((m) => m?.content ?? m) : []).flatMap(
      texts,
    ),
  ].filter((text) => text.length > 5); // `text` and `user` are words of ours too

/** One case under way: what was said, what came, what is wrong. */
class Run {
  problems = [];
  secrets = new Set();
  number = 0;

  constructor(driver, service, name) {
    Object.assign(this, { driver, service, name });
    this.key = `am_live_CANARY_${Math.random().toString(36).slice(2)}${Date.now()}`;
  }

  wrong(what) {
    this.problems.push(this.number ? `step ${this.number}: ${what}` : what);
  }

  async order(order) {
    for (const value of Object.values(order.known?.values ?? {}))
      texts(value).forEach((t) => this.secrets.add(t));
    const started = performance.now();
    const reply = await this.driver.ask(order);
    reply.took = (performance.now() - started) / 1000;
    if (reply.unknown) this.wrong(`the driver doesn't know how to ${order.do}`);
    if (reply.error) this.errorIsClean(reply.error, contents(order));
    const { got } = reply;
    if (got?.printed !== undefined) {
      const open = JSON.stringify(got.messages ?? '');
      for (const secret of [this.key, ...this.secrets])
        if (got.printed.includes(secret) && !open.includes(secret))
          this.wrong(`printed, a result shows ${secret}`);
      // A sentence, that is: what was put in stands in `found`, and may.
      const put = (got.found ?? []).map((f) => f.text);
      for (const text of texts(got.messages))
        if (/. ./.test(text) && !put.includes(text) && got.printed.includes(text))
          this.wrong(`printed, a result shows ${JSON.stringify(text.slice(0, 200))}`);
      for (const part of ['text', 'messages'])
        if (got[part]?.error) this.errorIsClean(got[part].error, contents(order));
    }
    return reply;
  }

  /** Our one type of error, with nothing of anybody's in it, however the language prints it. */
  errorIsClean(error, sent) {
    if (error.other) return this.wrong(`not our error: ${error.printed}`);
    const { code, status, id, field, message } = error;
    if (
      typeof code !== 'string' ||
      !Number.isInteger(status) ||
      [id, field].some((x) => typeof x !== 'string') ||
      !message
    )
      this.wrong(`an error without all its parts: ${JSON.stringify(error)}`);
    const all = `${message}\n${error.printed}\n${id}\n${code}\n${field}`;
    for (const secret of [this.key, 'CANARY', ...this.secrets, ...sent])
      if (all.includes(secret)) this.wrong(`an error shows ${JSON.stringify(secret)}: ${all}`);
    return undefined;
  }

  expectError(error, wanted, says = [], says_not = []) {
    if (!error) return this.wrong(`no error, but ${wanted.code} was due`);
    for (const [field, value] of Object.entries({ field: '', ...wanted }))
      if (field !== 'says' && error[field] !== value)
        this.wrong(
          `the error's ${field} is ${JSON.stringify(error[field])}, not ${JSON.stringify(value)} (${error.message})`,
        );
    for (const word of [...says, ...(wanted.says ?? [])])
      if (!error.message?.includes(word))
        this.wrong(`the error doesn't say ${word}: ${error.message}`);
    for (const word of says_not)
      if (error.message?.includes(word)) this.wrong(`the error says ${word}: ${error.message}`);
    return undefined;
  }

  expectBetween(what, seconds, [least, most]) {
    if (!(seconds >= least && seconds <= most))
      this.wrong(`${what} ${seconds.toFixed(2)} s, not ${least} to ${most}`);
  }

  expectSame(what, got, wanted) {
    if (!same(got, wanted))
      this.wrong(`${what} is ${JSON.stringify(got)}\n      not  ${JSON.stringify(wanted)}`);
  }

  /** What a check gave, against what the case says that the program sees. */
  expectSeen(reply, { error, says, ...sees }) {
    if (error) return this.expectError(reply.error, error, says);
    if (reply.error) return this.wrong(`an error: ${reply.error.message}`);
    for (const [part, wanted] of Object.entries(sees)) {
      if (wanted?.error)
        this.expectError(
          reply.got[part]?.error,
          { code: wanted.error, status: 200, id: 'chk_1' },
          wanted.says,
        );
      else this.expectSame(part, reply.got[part], wanted);
    }
    return undefined;
  }

  client(as = 'am', settings = {}) {
    return this.order({ do: 'client', as, key: this.key, url: this.service.url, ...settings });
  }

  /** A checked text whose names and lists are these. */
  async known({ values, ...lists }) {
    const held = Object.fromEntries(
      Object.entries(lists).filter(
        ([k]) => /^(secrets|not_in_.*)$/.test(k) && Array.isArray(lists[k]),
      ),
    );
    await this.client();
    this.service.expect([{ answer: { known: { values, state: '' }, ...held } }]);
    Object.values(values)
      .flatMap(texts)
      .forEach((t) => this.secrets.add(t));
    const reply = await this.order({ do: 'check', on: 'am', as: 'safe', text: 'Hi' });
    if (reply.error) this.wrong(`an error: ${reply.error.message}`);
  }
}

/** So many people, one after the other, and a service that says everything twice. */
async function people(run, { count, again_ms }) {
  run.service.expect({ again_ms });
  let right = 0;
  for (let i = 0; i < count; i++) {
    const own = `p${i}@x.example`;
    const { got, error } = await run.order({ do: 'check', on: 'am', as: own, text: `I am ${own}` });
    if (error && !['bad_answer', 'no_connection'].includes(error.code))
      run.wrong(`person ${i}: ${error.message}`);
    if (error) continue;
    const back = await run.order({ do: 'restore', on: own, text: 'EMAIL_1' });
    if (back.got === own && got.text === 'I am EMAIL_1') right++;
    else run.wrong(`person ${i} got the answer of ${back.got}`);
  }
  if (!right) run.wrong('nobody got an answer');
  // On a busy computer the second answers can be later than they should be, and what comes next is about the time after.
  for (let i = 0; run.service.toCome > 0 && i < 1000; i++) await sleep(10);
}

/** JSON with each string written in one way, everything else as it stands. */
const oneWay = (json) =>
  json.replace(/"(?:[^"\\]|\\.)*"/g, (s) => JSON.stringify(JSON.parse(s).toWellFormed()));

const parses = (text) => {
  try {
    return Boolean(JSON.parse(text));
  } catch {
    return false;
  }
};

/** What comes out without a choice, and with each of them, as far as the case says it. */
const choices = (c) =>
  [
    [{}, c.gives],
    [{ secrets: true }, c.secrets],
    [{ links: true }, c.links],
    [{ secrets: true, links: true }, c.both],
  ].filter(([, gives]) => gives !== undefined);

const kinds = {
  async restore(run, c) {
    await run.known(c);
    for (const text of c.texts ?? []) {
      const gives = text.replace('EMAIL_1', () => c.writes);
      const order = { on: 'safe', text };
      run.expectSame('restore', (await run.order({ do: 'restore', ...order })).got, gives);
      const stream = { do: 'restore_stream', on: 'safe', pieces: [...text] };
      const { got = [] } = await run.order(stream);
      run.expectSame('the stream', got.map(([, piece]) => piece).join(''), gives);
    }
    if (c.texts) return;
    const letters = [...c.text.toWellFormed()].length;
    const cuts = letters < 2 ? 1 : 1 + (letters - 1) + ((letters - 1) * (letters - 2)) / 2;
    for (const [choice, gives] of choices(c)) {
      const order = { on: 'safe', text: c.text, ...choice };
      run.expectSame('restore', (await run.order({ do: 'restore', ...order })).got, gives);
      const { got } = await run.order({ do: 'restore_cuts', ...order });
      run.expectSame('the stream', got?.results, [gives]);
      run.expectSame('the number of cuts tried', got?.cuts, cuts);
    }
  },

  async stream(run, c) {
    await run.known(c);
    for (const [choice, gives] of choices(c)) {
      const { got = [] } = await run.order({
        do: 'restore_stream',
        on: 'safe',
        pieces: c.pieces,
        ...choice,
      });
      run.expectSame('the stream', got.map(([, piece]) => piece).join(''), gives);
      // After each piece that was read: how much came in, and how much of it is out. The values are as long as the names.
      if (gives !== c.gives) continue;
      c.pieces.forEach((_, i) => {
        const came = c.pieces.slice(0, i + 1).join('').length;
        const out = got
          .filter(([read]) => read <= i + 1)
          .map(([, piece]) => piece)
          .join('').length;
        if (came - out > c.holds_at_most)
          run.wrong(`after piece ${i + 1} it holds back ${came - out} characters`);
      });
    }
  },

  async json(run, c) {
    await run.known(c);
    const isJson = /^\s*[{[]/.test(c.text) && parses(c.text);
    for (const [choice, gives] of choices(c)) {
      const order = { on: 'safe', text: c.text, ...choice };
      const { got } = await run.order({ do: 'restore', ...order });
      const compared = isJson ? oneWay : (x) => x;
      run.expectSame('restore', got && compared(got), compared(gives));
      if (gives === c.text && got !== c.text) run.wrong('it was written anew');
    }
    if (!c.stream) return;
    const order = { do: 'restore_cuts', on: 'safe', text: c.text };
    run.expectSame('the stream', (await run.order(order)).got?.results, [c.stream]);
  },

  async tool(run, c) {
    await run.known(c);
    if (c.texts) {
      const order = { do: 'restore_tool', on: 'safe', text: JSON.stringify(c.texts) };
      const gives = c.texts.map((text) => text.replace('EMAIL_1', () => c.writes));
      const { got } = await run.order(order);
      const back = got ? JSON.parse(got) : [];
      gives.forEach((text, i) => run.expectSame('the input', back[i], text));
      return;
    }
    const plain = c.error ? { error: c.error, says: c.says, says_not: c.says_not } : c.gives;
    for (const [choice, wanted] of [
      [{}, plain],
      [{ secrets: true }, c.named],
      [{ leave_names: true }, c.left],
      [{ secrets: true, leave_names: true }, c.left_named],
    ]) {
      if (wanted === undefined) continue;
      const reply = await run.order({ do: 'restore_tool', on: 'safe', text: c.text, ...choice });
      if (wanted.error) {
        const error = { code: wanted.error, status: 0, id: '' };
        run.expectError(reply.error, error, wanted.says, wanted.says_not);
      } else if (reply.error) run.wrong(`an error: ${reply.error.message}`);
      else run.expectSame('the input', oneWay(reply.got), oneWay(wanted));
      // A string that nothing was put into stays as it is written, byte for byte.
      if (wanted === c.text && reply.got !== c.text) run.wrong('it was written anew');
    }
  },

  async answer(run, c) {
    run.secrets.add('jane@example.com');
    const text = c.send ?? TEXT;
    run.service.expect(
      c.answers.map((answer) => ({
        body: { messages: [{ role: 'user', content: text }] },
        answer: { ...(c.send ? {} : RIGHT), ...answer },
      })),
    );
    await run.client();
    if (c.nobody) run.service.stop();
    const reply = await run.order({ do: 'check', on: 'am', as: 'safe', text });
    if (c.gives) run.expectSeen(reply, { ok: true, text: c.gives === true ? text : c.gives });
    else {
      run.expectError(reply.error, c.error, c.says);
      if ('got' in reply) run.wrong('something came back beside the error');
    }
    const [first, second] = run.service.times;
    if (c.waits) run.expectBetween('it waited', (second - first) / 1000, c.waits);
    if (c.takes) run.expectBetween('it took', reply.took, c.takes);
  },

  async client(run, c) {
    const settings = Object.fromEntries(['key', 'url'].filter((k) => k in c).map((k) => [k, c[k]]));
    const { error } = await run.client('am', settings);
    run.expectError(error, { code: c.error, status: 0, id: '' });
  },

  async input(run, c) {
    await run.client();
    run.secrets.add('jane@example.com');
    const given = without(c, 'name', 'why', 'needs', 'says', 'field');
    const { error } = await run.order({ do: 'check', on: 'am', as: 'safe', ...given });
    run.expectError(error, { code: 'invalid_request', status: 0, id: '', field: c.field }, c.says);
  },

  async talk(run, c) {
    for (const step of c.steps) {
      for (const { sends = [] } of [step, ...(step.calls ?? [])]) {
        if (sends === 'echo') continue;
        for (const { answer } of sends)
          for (const v of Object.values(answer.known?.values ?? {}))
            texts(v).forEach((t) => run.secrets.add(t));
      }
    }
    await run.client();
    for (const step of c.steps) {
      run.number++;
      const { sends = [], sees, gives, error, says, calls, takes, ...order } = step;
      run.service.expect(calls ? calls.flatMap((call) => call.sends) : sends);
      if (calls) {
        const under_way = [];
        for (const call of calls) {
          under_way.push(run.order(without(call, 'sends', 'sees')));
          await sleep(200);
        }
        (await Promise.all(under_way)).forEach((reply, i) =>
          run.expectSeen(reply, calls[i].sees ?? {}),
        );
      } else if (step.do === 'people') await people(run, step);
      else if (step.do === 'wait') await sleep(step.ms);
      else if (step.do === 'client') await run.client(step.as, step.key ? { key: step.key } : {});
      else {
        const reply = await run.order(order);
        if (error) run.expectError(reply.error, error, says);
        else run.expectSeen(reply, sees ?? {});
        if (gives !== undefined) run.expectSame('what came back', reply.got, gives);
        if (takes) run.expectBetween('it took', reply.took, takes);
      }
      if (step.key) run.service.key = step.key;
      run.service.settle();
    }
    if (c.connections && run.service.connections !== c.connections)
      run.wrong(`${run.service.connections} connections, not ${c.connections}`);
  },
};

function allCases() {
  const { cases, streams, json } = read('restore.json');
  const errors = read('errors.json');
  const from = (file, kind, list) => list.map((c) => ({ file, kind, c, needs: c.needs ?? [] }));
  return [
    ...from('restore', 'restore', cases),
    ...from('restore', 'stream', streams),
    ...from('restore', 'json', json),
    ...from('tool', 'tool', read('tool.json').cases),
    ...from('talks', 'talk', read('talks.json').cases),
    ...from('errors', 'answer', errors.answers),
    ...from('errors', 'client', errors.clients),
    ...from('errors', 'input', errors.input),
  ];
}

async function one({ kind, c }, language, shared) {
  const service = await Service.start({
    language: language.agent,
    together: c.together,
    tls: c.tls,
  });
  let driver = shared;
  const run = new Run(driver, service, c.name);
  service.key = run.key;
  // A language can't always change its own environment, so this case gets a process of its own.
  if (c.steps?.some((s) => s.from === 'environment')) {
    driver = new Driver(language, {
      ARCHANGEL_API_KEY: `${run.key}\n`,
      ARCHANGEL_API_URL: `${service.url}/`,
    });
    run.driver = driver;
    run.client = (as = 'am') => run.order({ do: 'client', as });
  }
  try {
    await driver.ask({ do: 'begin' });
    await kinds[kind](run, c);
  } catch (e) {
    run.wrong(e.message);
  }
  service.settle();
  service.stop();
  if (driver !== shared) driver.process.kill();
  return [...run.problems, ...service.problems];
}

/** Runs what is given in several processes; resolves to the failures. `until`: stop after so many. */
export async function runLanguage(name, language, cases, { workers = 6, until = Infinity } = {}) {
  const failures = [];
  // The slow ones first, and no two of them in one process. Last, where the first failure is enough.
  const order = until === Infinity ? -1 : 1;
  const inRow = cases
    .filter(({ c }) => !c.alone)
    .toSorted((a, b) => order * (Number(a.c.slow ?? false) - Number(b.c.slow ?? false)));
  const work = async (waiting) => {
    let driver;
    for (let next; failures.length < until && (next = waiting.shift());) {
      if (!driver || driver.ended) driver = new Driver(language);
      const problems = await one(next, language, driver);
      if (problems.length) failures.push({ ...next, problems });
    }
    driver?.process.kill();
  };
  const processes = Math.min(workers, inRow.length);
  await Promise.all(Array.from({ length: processes }, () => work(inRow)));
  // Then those that measure how long the language itself takes: the others would count, too, on one core.
  await work(cases.filter(({ c }) => c.alone));
  return failures;
}

export { allCases, read };

async function main() {
  const languages = read('languages.json');
  const words = process.argv.slice(2);
  const only = words.find((w) => w.startsWith('--only='))?.slice(7);
  const names = words.filter((w) => !w.startsWith('--'));
  const cases = allCases().filter(({ c }) => !only || c.name.includes(only));
  let bad = false;
  for (const name of names.length ? names : Object.keys(languages)) {
    const language = languages[name];
    if (!language) throw new Error(`no language ${name} in languages.json`);
    const missing = cases.filter(({ needs }) => needs.some((n) => n in language.cannot));
    const able = cases.filter((c) => !missing.includes(c));
    const started = performance.now();
    const failures = await runLanguage(name, language, able);
    const parts = ['restore', 'tool', 'talks', 'errors'].map((file) => {
      const of = (list) => list.filter((c) => c.file === file).length;
      return `${file} ${of(able) - of(failures)}/${of(cases)}`;
    });
    const all = `${able.length - failures.length} of ${cases.length} cases passed, ${failures.length} failed, ${missing.length} missing`;
    console.log(
      `${name}: ${all} (${parts.join(', ')}; ${((performance.now() - started) / 1000).toFixed(0)} s)`,
    );
    for (const { file, c, problems } of failures)
      console.log(`  FAILED  ${file}: ${c.name}\n    - ${[...new Set(problems)].join('\n    - ')}`);
    for (const { file, c, needs } of missing)
      console.log(
        `  MISSING ${file}: ${c.name} (${needs
          .map((n) => language.cannot[n])
          .filter(Boolean)
          .join('; ')})`,
      );
    bad ||= failures.length > 0 || able.length === 0;
  }
  process.exitCode = bad ? 1 : 0;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) await main();
