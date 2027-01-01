import { ArchangelError } from './error.ts';
import { keysOf, recall, remember, type Entry } from './memory.ts';
import { putBack, putBackInJson, putBackInStream, withValues, type ValueOf } from './restore.ts';
import { addressOf, badAnswer, isKnown, isObject, LARGEST_BODY, Service } from './service.ts';
import type { Answer, Found, Known, Message } from './service.ts';

export { ArchangelError };
export type { Found, Known, Message };

/** A message for your AI. `role` is any, so that each provider's own type takes it. */
// oxlint-disable-next-line typescript/no-explicit-any
export type ReadyMessage = Message & { role: any };

/** What `restore` leaves as a name unless you ask for it. */
export interface Choice {
  secrets?: boolean;
  links?: boolean;
}

const LIMIT = 10_000;
const HOUR = 3_600_000;
const MOST_TO_SEARCH = 20_000_000;
/** Shorter ones stand everywhere. */
const SHORTEST_PIECE = 4;
const DOCUMENT = 'A document, not written by the user:\n\n';

/** The most messages that the service takes at once. */
const MOST_MESSAGES = 1000;
// They end by themselves: our service seldom needs a third or a fourth. What is known never goes out in clear.
const MOST_ROUNDS = 5;

/** What a check gave, in our words. `contents`: each message's text; undefined: refused. */
export interface Checked extends Omit<Answer, 'ok' | 'messages' | 'known'> {
  contents: string[] | undefined;
  /** undefined: the chat has none yet. */
  known: Known | undefined;
}

export class ArchangelMichael {
  readonly #service: Service;

  /** `key`: else ARCHANGEL_API_KEY. `url`: for tests, else ARCHANGEL_API_URL or our service. */
  constructor({ key, url }: { key?: string; url?: string } = {}) {
    const given = (key ?? process.env.ARCHANGEL_API_KEY ?? '').trim();
    if (!/^[!-~]+$/.test(given))
      throw new ArchangelError('no_key', 'Set ARCHANGEL_API_KEY to a key from the console');
    const address = url ?? (process.env.ARCHANGEL_API_URL || 'https://api.archangelmichael.app');
    this.#service = new Service(addressOf(address), given);
  }

  /**
   * Checks a text that a person typed, or a chat. Send a chat whole each time: only what is new goes to us.
   * `known`: for a chat that you keep yourself. Then give only what is new.
   */
  async check(
    input: string | readonly Message[],
    { known }: { known?: Known } = {},
  ): Promise<Safe> {
    const messages = prepared(input);
    if (known !== undefined && !isKnown(known))
      throw wrong('known', 'known has to be what `known` gave');
    const checked = known
      ? (await ask(this.#service, messages, structuredClone(known))).checked
      : await checkOnlyNew(this.#service, messages);
    return new Safe(new Chat(this.#service, checked), messages, checked);
  }
}

/** A part that isn't the last ends with it: only the last `user` message can refuse all, and an old one mustn't. */
const NOT_THE_LAST: Message = { role: 'user', content: '' };

/** How many messages from `start` on fit into one request. One always goes, whatever its size: that is the service's matter. */
function fitting(messages: Message[], start: number, known: Known | undefined): number {
  const bytes = (x: unknown) => Buffer.byteLength(JSON.stringify(x) ?? '') + 1;
  let left = LARGEST_BODY - 100 - bytes(known);
  const rest = messages.length - start;
  const most = rest > MOST_MESSAGES ? MOST_MESSAGES - 1 : rest;
  let count = 0;
  while (count < most) {
    const { role, content } = messages[start + count]!;
    left -= bytes({ role, content });
    if (left < 0 && count > 0) break;
    count++;
  }
  return count;
}

interface Asked extends Checked {
  /** Whether a value that is new stands in a text that was checked before it was known. */
  givesAway: boolean;
}

/** Checks what comes behind `before`, a beginning that was checked; in parts, if it's too much for one request. */
async function inParts(
  service: Service,
  messages: Message[],
  known: Known | undefined,
  end: number,
  before?: Entry,
): Promise<Asked> {
  let now: Checked | undefined = before;
  let givesAway = false;
  for (let start = before?.contents.length ?? 0; ;) {
    const count = fitting(messages, start, now?.known ?? known);
    const [part, rest] = [messages.slice(start, start + count), messages.slice(start + count)];
    const sent = rest.some((m) => m.role === 'user') ? [...part, NOT_THE_LAST] : part;
    const answer = await service.check(sent, now?.known ?? known, end, start);
    const found = answer.found.map((f) => ({ ...f, message: f.message + start }));
    // `attack` is about all that came after the AI's last message.
    const isSameTurn = !part.some((m) => m.role === 'assistant');
    const attack = answer.attack || (isSameTurn && now?.attack === true);
    if (!answer.messages) return { ...answer, contents: undefined, found, attack, givesAway };
    givesAway ||= isGivenAway(answer, now, messages);
    const contents = answer.messages.slice(0, count).map((m) => m.content);
    now = {
      ...answer,
      contents: [...(now?.contents ?? []), ...contents],
      found: start > (before?.contents.length ?? 0) ? [...now!.found, ...found] : found,
      attack,
    };
    start += count;
    if (rest.length === 0) return { ...now, givesAway };
  }
}

/** One check, however many requests it takes. `whole`: whether all of the messages went. */
async function ask(
  service: Service,
  messages: Message[],
  known: Known | undefined,
  end = performance.now() + LIMIT,
  before?: Entry,
): Promise<{ checked: Checked; whole: boolean }> {
  let checked = await inParts(service, messages, known, end, before);
  let rounds = 1;
  // All of it once more, now that the value is known.
  for (; checked.contents && checked.givesAway; rounds++) {
    if (rounds === MOST_ROUNDS) throw badAnswer(checked.id);
    checked = await inParts(service, messages, checked.known, end);
  }
  // After a refusal the chat still knows what it knew before.
  if (!checked.contents) checked.known = known;
  return { checked, whole: rounds > 1 || !before };
}

/** Checks a chat that comes whole each time, without sending again what was checked before. */
async function checkOnlyNew(service: Service, messages: Message[]): Promise<Checked> {
  const end = performance.now() + LIMIT;
  const keys = keysOf(service.address, service.key, messages);
  let count = messages.length; // of the longest beginning that is remembered
  let before: Entry | undefined;
  while (count > 0 && !(before = recall(keys[count - 1]!))) count--;

  // Once an hour all of it, so that changed guardrails reach old messages too.
  const now = Date.now();
  const isFresh = before && now - before.whole < HOUR;
  if (before && isFresh && count === messages.length) return before;
  const beginning = isFresh ? before : undefined;
  const { checked, whole } = await ask(service, messages, before?.known, end, beginning);
  const { contents, known } = checked;
  if (contents && known)
    remember(keys.at(-1)!, {
      ...checked,
      contents,
      known,
      whole: whole || !before ? now : before.whole,
      from: count < messages.length ? keys[count - 1] : before?.from,
    });
  return checked;
}

/**
 * What parts the runs of plain letters and digits. An escape does as a whole: no other spelling of `%2B` has the 2B;
 * and so does a letter with an accent behind it, which can be one character elsewhere.
 */
const BETWEEN =
  /[A-Za-z0-9][\u0300-\u036F]|&[#A-Za-z0-9]{1,10};|\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[^A-Za-z0-9]/;

const HEX = '(?:3[0-9]|[46][1-9A-Fa-f]|[57][0-9Aa])';
/** A letter or a digit of full width, or as an escape: `&#120;`, `&#x78;`, `\u0078`, `\x78`, `%78`. */
const OTHER_LETTER = new RegExp(
  '[\uFF10-\uFF19\uFF21-\uFF3A\uFF41-\uFF5A]' +
    '|&#0*(?:4[89]|5[0-7]|6[5-9]|[78][0-9]|90|9[7-9]|1[01][0-9]|12[0-2]);' +
    `|&#[Xx]0*${HEX};|(?:\\\\u00|\\\\x|%)${HEX}`,
);

/**
 * The longest run of plain letters and digits in a value, the first one of equally long ones. It stays whole where the
 * value is written in another way, as with `\/`, `&amp;` or `%2B`, unless a letter itself is (see OTHER_LETTER).
 */
function pieceOf(value: string): string {
  const runs = value.split(BETWEEN);
  return runs.reduce((longest, run) => (run.length > longest.length ? run : longest));
}

/** All of them, without what stands between: the same in most spellings. */
const lettersOf = (value: string) => value.split(BETWEEN).join('');

/**
 * Whether a value that is new now stands in a message checked before. Of a secret, a piece is enough: it can be written in
 * another way there, or have a name in it. The app's own words stay as they are.
 */
function isGivenAway(
  { known, secrets }: Answer,
  before: Checked | undefined,
  messages: Message[],
): boolean {
  const old = before?.known?.values ?? {};
  const fresh = Object.entries(known.values).filter(([name]) => !(name in old));
  const isApp = (i: number) => ['system', 'developer'].includes(messages[i]!.role);
  const texts = (before?.contents ?? []).filter((_, i) => !isApp(i));
  // To look for thousands of values in a long chat would stop everybody else. Then all of it goes again.
  const letters = texts.reduce((sum, text) => sum + text.length, 0);
  if (fresh.length * letters > MOST_TO_SEARCH) return true;
  if (texts.some((text) => fresh.some(([, value]) => text.includes(value)))) return true;

  const hidden = new Set(secrets);
  // Also a known value that turned out to be one: `password: ` and an address.
  const wereHidden = new Set(before?.secrets);
  const news = Object.entries(known.values)
    .filter(([name]) => hidden.has(name) && !wereHidden.has(name))
    .map(([, value]) => value);
  const pieces = news.map(pieceOf);
  if (pieces.length === 0) return false;
  if (pieces.some((piece) => piece.length < SHORTEST_PIECE)) return texts.length > 0;
  if (news.some((value) => OTHER_LETTER.test(value))) return texts.length > 0;
  if (hidden.size * news.join('').length > MOST_TO_SEARCH) return texts.length > 0;
  // The other names go back into the text: a piece can begin before one, and end in it. So does a secret that is
  // a part of a new one, there perhaps in another spelling.
  const all = news.map((value) => ({ value, letters: lettersOf(value) }));
  const isPart = (value: string) => {
    const letters = lettersOf(value);
    return all.some(
      (one) =>
        one.value !== value &&
        (one.value.includes(value) || (one.letters !== letters && one.letters.includes(letters))),
    );
  };
  const others = Object.entries(known.values).filter(
    ([name, value]) => !hidden.has(name) || isPart(value),
  );
  const wholeOf = withValues(new Map(others));
  let left = MOST_TO_SEARCH / pieces.length;
  return texts.some((text) => {
    const whole = wholeOf(text, left);
    if (whole === undefined || OTHER_LETTER.test(whole)) return true;
    left -= whole.length;
    return pieces.some((piece) => whole.includes(piece));
  });
}

/** What all the results of one chat share: the names, and whose turn it is. */
class Chat {
  readonly #service: Service;
  #last: Promise<unknown> = Promise.resolve();
  now: Checked;

  constructor(service: Service, now: Checked) {
    this.#service = service;
    this.now = now;
  }

  /** One after the other: two at once could give two people one name. */
  check(messages: Message[]): Promise<Checked> {
    const turn = this.#last.then(async () => {
      this.now = (await ask(this.#service, messages, this.now.known)).checked;
      return this.now;
    });
    this.#last = turn.catch(() => {});
    return turn;
  }

  valueOf(name: string, inQuery: boolean): string | undefined {
    const values = this.now.known?.values ?? {};
    const value = Object.hasOwn(values, name) ? values[name] : undefined; // not `constructor`
    // In the query of a web address a server reads the + of an email address as a space.
    return inQuery && name.startsWith('EMAIL_') ? value?.replaceAll('+', '%2B') : value;
  }
}

/** The result of a check. The values stay in it, in memory. */
export class Safe {
  /** Whether the messages may be sent. */
  readonly ok: boolean;
  /** What was found in the messages of this check, also what was left as it is. */
  readonly found: Found[];
  /** Whether something in this turn looks like an attack. */
  readonly attack: boolean;
  readonly #messages: ReadyMessage[] = [];
  readonly #text: string = '';
  readonly #id: string;
  readonly #chat: Chat;

  /** @internal */
  constructor(chat: Chat, sent: Message[], { id, contents, found, attack }: Checked) {
    this.ok = contents !== undefined;
    this.found = structuredClone(found);
    this.attack = attack;
    this.#id = id;
    this.#chat = chat;
    if (!contents) return;
    this.#text = contents.at(-1)!;
    this.#messages = sent.map((message, i) => {
      const content = contents[i]!;
      if (message.role !== 'document') return { ...message, content };
      // No AI knows this role. One that answers the AI's call of a tool has to be a `tool`.
      const role = message.tool_call_id === undefined ? 'user' : 'tool';
      return { ...message, role, content: DOCUMENT + content };
    });
  }

  /** The messages, ready for your AI. Throws if they were refused. */
  get messages(): ReadyMessage[] {
    this.#throwIfRefused();
    return this.#messages;
  }

  /** The text of the last message. Throws if it was refused. */
  get text(): string {
    this.#throwIfRefused();
    return this.#text;
  }

  /** The value behind each name, to go on with later. The real values are in it: never send it to a browser. */
  get known(): Known {
    return structuredClone(this.#chat.now.known ?? { values: {}, state: '' });
  }

  /**
   * The AI's answer with the values back in it. In an answer in JSON they are written as JSON.
   * `secrets`: also those that came from somewhere else than your user, such as your own keys.
   * `links`: also into web addresses, where a value stays a name unless it stood in one.
   * Never load pictures from an answer, with or without it: a picture's address can carry a value away.
   */
  restore(answer: string, choice: Choice = {}): string {
    return putBack(answer, this.#forAnswer(choice));
  }

  /** The same for an answer that comes in pieces, which is always a text and never JSON. */
  restoreStream(pieces: AsyncIterable<string> | Iterable<string>, choice: Choice = {}) {
    return putBackInStream(pieces, this.#forAnswer(choice));
  }

  /**
   * The JSON that the AI wrote for a tool, with the values back in it. Throws if a secret stands in it.
   * `secrets`: this tool may have them. After an attack none may.
   * `leaveNames`: leave the secret's name there instead.
   */
  restoreTool(json: string, { secrets = false, leaveNames = false } = {}): string {
    const { not_in_tools, secrets: areSecret } = this.#chat.now;
    const kept = new Set<string>();
    const back = putBackInJson(json, (name, _, inQuery) => {
      const value = this.#chat.valueOf(name, inQuery);
      const stays = not_in_tools.includes(name) || (!secrets && areSecret.includes(name));
      if (value === undefined || !stays) return value;
      kept.add(name);
      return undefined;
    });
    if (leaveNames || kept.size === 0) return back;
    const why = [...kept].some((name) => not_in_tools.includes(name))
      ? 'Something in this chat looked like an attack, so no tool gets a secret'
      : 'This tool gets no secret, unless your program says { secrets: true }';
    throw new ArchangelError('secret_in_tool', `${why}: ${[...kept].join(', ')}`);
  }

  /** Checks what comes next in this chat: only what is new. A result belongs to one person's chat. */
  async check(next: string | readonly Message[]): Promise<Safe> {
    const messages = prepared(next);
    return new Safe(this.#chat, messages, await this.#chat.check(messages));
  }

  #forAnswer({ secrets, links }: Choice): ValueOf {
    return (name, inAddress, inQuery) => {
      const { not_in_answers, not_in_links } = this.#chat.now;
      const value = this.#chat.valueOf(name, inQuery);
      if (value === undefined || (!secrets && not_in_answers.includes(name))) return undefined;
      return inAddress && !links && not_in_links.includes(name) ? undefined : value;
    };
  }

  #throwIfRefused(): void {
    if (this.ok) return;
    const names = new Set(
      this.found.flatMap((f) => f.names).filter((n) => /^[a-z0-9_.]+$/.test(n)),
    );
    const why = [...names].slice(0, 5).join(', ');
    throw new ArchangelError('refused', `The text was refused: ${why}`, 200, this.#id);
  }
}

const wrong = (field: string, sentence: string) =>
  new ArchangelError('invalid_request', sentence, 0, '', field);

/** The messages as they are now, whatever the program does with its list later. Anything we can't check is an error. */
function prepared(input: string | readonly Message[]): Message[] {
  const list: unknown = typeof input === 'string' ? [{ role: 'user', content: input }] : input;
  if (!Array.isArray(list)) throw wrong('messages', 'check takes a text or a list of messages');
  if (list.length === 0) throw wrong('messages', 'There is no message to check');
  return list.map((message: unknown, i) => {
    const at = `messages[${i}]`;
    if (!isObject(message)) throw wrong(at, `${at} has to be an object with role and content`);
    const { role, content, name, tool_call_id, id, ...others } = message;
    for (const field of Object.keys(others)) throw notChecked(at, field);
    if (typeof role !== 'string')
      throw wrong(`${at}.role`, `${at}.role has to be a text, such as user`);
    if (typeof content !== 'string')
      throw wrong(
        `${at}.content`,
        `${at}.content has to be a text. Send each text as a message of its own, and no images`,
      );
    const rest = Object.entries({ name, tool_call_id, id }).filter(([, v]) => v !== undefined);
    return { role, content: content.toWellFormed(), ...Object.fromEntries(rest) };
  });
}

function notChecked(at: string, field: string): ArchangelError {
  // A field's name can be a text of somebody's, by mistake.
  const isPlain = /^[A-Za-z0-9_-]{1,40}$/.test(field);
  const where = isPlain ? `${at}.${field}` : at;
  const what =
    field === 'tool_calls'
      ? "Keep this message in your own list, and check the tool's result with check(next)"
      : 'Leave it out: a message has role, content, name, tool_call_id and id';
  return wrong(where, `${isPlain ? where : `A field of ${at}`} can't be checked. ${what}`);
}
