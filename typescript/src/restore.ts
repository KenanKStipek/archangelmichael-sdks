import { ArchangelError } from './error.ts';

/** The value to put in for a name, which stands in a web address or in its query or not; undefined: leave the name. */
export type ValueOf = (name: string, inAddress: boolean, inQuery: boolean) => string | undefined;

// A word, or before it an escape that code has in a text (`\nEMAIL_1`, `%20EMAIL_1`), whose letters aren't the word's.
const FINDS = /\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[A-Za-z0-9_]+/g;
const WORD_LETTER = /[A-Za-z0-9_]/;

/** No name is as long as this, with an escape before it and three underscores on each side. */
const LONGEST = 300;

// Where a web address can begin or end. A plain one ends at a space or a character below it. One in angle brackets or
// quotes goes on over spaces until the sign that closes it, or to the end of the line. Then all that leads into a query
// or out of it.
const EVENTS = /[\0- ]+|["'>/?&=;$[\]]|https?:|[^\0- "'>/?A-Za-z0-9_\-.~:#=&%@+;$[\]]+/gi;
const CLOSING: Record<string, string> = { '<': '>', '"': '"', "'": "'" };

/** Whether it's the second one of a `//` that has no `:` before it. */
const isSecondSlash = (text: string, at: number) =>
  text.charAt(at) === '/' && text.charAt(at - 1) === '/' && text.charAt(at - 2) !== ':';

/** The backslash before a sign, if there is one: `\"` closes only what `\"` opened, as HTML in JSON has it. */
const escapeOf = (text: string, at: number) => (text.charAt(at - 1) === '\\' ? '\\' : '');

/**
 * Where a name stands. 0: in no address. 1: in one, before its `?`. 2: in its query, before the `=` of a field. 6: in
 * that field's value. 3 and 4: before the `?` and behind it, but a sign came that can stand in an address and behind
 * one, such as a comma. 5: the name of a field has begun that leads back into the query with its `=`. Brackets and `$`
 * belong to a field's name (`filter[email]=`, `$filter=`), never to its value.
 */
type Place = 0 | 1 | 2 | 3 | 4 | 5 | 6;
/** There a + is read as a space. */
const isQuery = (place: Place) => place === 2 || place === 6;

/** Where it goes on behind a sign, or behind a row of those that mean nothing in a query. */
function placeBehind(sign: string, place: Place): Place {
  if (place === 0 || /["'<>`\\]/.test(sign)) return 0;
  if (sign === '?') return place === 1 ? 2 : place === 3 || place === 4 ? 5 : place;
  if (sign === '&') return place === 4 ? 5 : place === 6 ? 2 : place;
  if (sign === '=') return place === 2 || place === 5 ? 6 : place;
  if (place === 5 && '[]$'.includes(sign)) return 5;
  if (place === 2 && '[$'.includes(sign)) return 5;
  return place === 1 || place === 3 ? 3 : 4;
}

/** Puts the values back in one pass: what was put in isn't looked at again. The text may come in parts, cut between words. */
class Restorer {
  readonly #valueOf: ValueOf;
  /** In a plain address. */
  #plain = false;
  /** The signs at which other addresses end. */
  readonly #awaited = new Set<string>();
  #place: Place = 0;
  /** The three characters before, since `\"//` can be cut in pieces. */
  #before = '';

  constructor(valueOf: ValueOf) {
    this.#valueOf = valueOf;
  }

  next(part: string): string {
    const text = this.#before + part;
    let done = this.#before.length;
    let out = '';
    EVENTS.lastIndex = done;
    for (const { 0: event, index } of text.matchAll(EVENTS)) {
      const [wasInAddress, wasInQuery] = [this.#inAddress, isQuery(this.#place)];
      if (event < '!') {
        this.#plain = false;
        this.#place = 0;
        if (/[\r\n]/.test(event)) this.#awaited.clear();
      } else if (event.endsWith(':') || isSecondSlash(text, index)) {
        const sign = (event === '/' ? index - 1 : index) - 1;
        const closing = CLOSING[text.charAt(sign)];
        if (closing) this.#awaited.add(escapeOf(text, sign) + closing);
        else this.#plain ||= this.#awaited.size === 0;
        if (!isQuery(this.#place)) this.#place = 1;
      } else {
        this.#awaited.delete(escapeOf(text, index) + event);
        const isAmp = event === ';' && text.slice(Math.max(index - 4, 0), index) === '&amp';
        if (event !== '/' && !isAmp) this.#place = placeBehind(event, this.#place);
      }
      const isSame = this.#inAddress === wasInAddress;
      if (isSame && isQuery(this.#place) === wasInQuery) continue;
      // Before a backslash that ends a query, since a name can stand behind it (`\nEMAIL_1`).
      const end = isSame ? index : index + event.length;
      out += this.#put(text.slice(done, end), wasInAddress, wasInQuery);
      done = end;
    }
    this.#before = text.slice(-3);
    return out + this.#put(text.slice(done), this.#inAddress, isQuery(this.#place));
  }

  get #inAddress(): boolean {
    return this.#plain || this.#awaited.size > 0;
  }

  #put(text: string, inAddress: boolean, inQuery: boolean): string {
    return text.replace(FINDS, (find) => {
      const name = find.replace(/^_{1,3}/, '').replace(/_{1,3}$/, ''); // Markdown's _EMAIL_1_
      const value = this.#valueOf(name, inAddress, inQuery);
      return value === undefined ? find : find.replace(name, () => value);
    });
  }
}

// Nothing but one code fence, as AIs write JSON.
const FENCE = /^([ \t\r\n]*```(?:json)?\r?\n)([^]*)(```[ \t\r\n]*)$/i;

/** The text with the values back in it. In a JSON object or list they are written as JSON, in a code fence too. */
export function putBack(text: string, valueOf: ValueOf): string {
  const [, before = '', inside = text, behind = ''] = FENCE.exec(text) ?? [];
  const isForAProgram = /^\s*[{[]/.test(inside) && isJson(inside);
  if (isForAProgram) return before + putBackInStrings(inside, valueOf) + behind;
  return new Restorer(valueOf).next(text);
}

/**
 * Only to look into: gives a text with these values in it, whatever stands around their names; undefined if it would be
 * longer than `most`.
 */
export function withValues(
  values: Map<string, string>,
): (text: string, most: number) => string | undefined {
  // By their kinds, such as EMAIL, of which there are few: a look for each word takes much longer.
  const kinds = new Set([...values.keys()].map((name) => name.slice(0, name.lastIndexOf('_'))));
  const names = new RegExp(`(?:${[...kinds].join('|')})_[1-9][0-9]*`, 'g');
  return (text, most) => {
    let left = most - text.length;
    const whole = text.replace(names, (name) => {
      const value = values.get(name);
      left -= value?.length ?? 0;
      return value === undefined || left < 0 ? name : value;
    });
    return left < 0 ? undefined : whole;
  };
}

/** A piece of a text with all values in it, wherever it stands. */
export const putBackAll = (text: string, values: Record<string, string>): string =>
  new Restorer((name) => (Object.hasOwn(values, name) ? values[name] : undefined)).next(text);

/** The same for a text in pieces. A word at the end of a piece waits: it may go on in the next. */
export async function* putBackInStream(
  pieces: AsyncIterable<string> | Iterable<string>,
  valueOf: ValueOf,
): AsyncGenerator<string> {
  const restorer = new Restorer(valueOf);
  let held = '';
  for await (const piece of pieces) {
    held += piece;
    let word = held.length;
    while (word > 0 && WORD_LETTER.test(held.charAt(word - 1))) word--;
    if (word > 0 && '\\%'.includes(held.charAt(word - 1))) word--; // or it is an escape
    // A longer word is no name, so its beginning passes as it is.
    const cut = Math.max(word, held.length - LONGEST);
    const certain = restorer.next(held.slice(0, word)) + held.slice(word, cut);
    held = held.slice(cut);
    if (certain) yield certain;
  }
  if (held) yield restorer.next(held);
}

/** The JSON that an AI wrote for a tool, with the values in its strings. */
export function putBackInJson(json: string, valueOf: ValueOf): string {
  if (!json.trim()) return json;
  if (!isJson(json)) throw new ArchangelError('not_json', "The tool's input isn't JSON");
  return putBackInStrings(json, valueOf);
}

/** Each string is a text of its own. Everything else stays as it is written, long numbers too. */
function putBackInStrings(json: string, valueOf: ValueOf): string {
  return json.replace(/"[^"\\]*(?:\\.[^"\\]*)*"/g, (written) => {
    const text = JSON.parse(written) as string;
    const back = new Restorer(valueOf).next(text);
    return back === text ? written : JSON.stringify(back.toWellFormed());
  });
}

function isJson(text: string): boolean {
  try {
    JSON.parse(text);
    return true;
  } catch {
    return false; // and not the parser's error, which quotes the text
  }
}
