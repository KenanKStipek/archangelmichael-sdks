/** The one error. Never a text, a value or the key in it. */
export class ArchangelError extends Error {
  override readonly name = 'ArchangelError';
  /** What went wrong, for your program: `refused`, `timeout`, `rate_limited` … */
  readonly code: string;
  /** The HTTP status of the answer; 0 if there was none. */
  readonly status: number;
  /** The id of the check, to name when you write to us; empty if there is none. */
  readonly id: string;
  /** What it is about, as `messages[3].content`, numbered as in the list that you gave to this check; or empty. */
  readonly field: string;

  constructor(code: string, sentence: string, status = 0, id = '', field = '') {
    super(`${sentence} (${[code, status && `HTTP ${status}`, id].filter(Boolean).join(', ')})`);
    this.code = code;
    this.status = status;
    this.id = id;
    this.field = field;
  }
}

export const TOO_MUCH =
  'Cut the long text into several messages and check them in one list: this is too much at once';

const SAYS = new Map([
  ['unauthorized', "The service doesn't know this key"],
  ['plan_required', 'The account has no plan and no trial'],
  ['hosted_paused', "The account's trial is used up, or its plan has ended"],
  ['scope_missing', 'This key may not check texts: make one in the console that may'],
  ['known_too_large', 'More names than one chat may have: leave that message out of the chat'],
  ['body_too_large', TOO_MUCH],
  ['too_many_messages', TOO_MUCH],
  ['text_too_long', 'Take a live key: one for testing checks short texts only'],
  ['sdk_outdated', 'This version of the SDK has a mistake: install the newest'],
  ['rate_limited', 'Too many checks: wait, and try again'],
  ['http_error', "This wasn't an answer of the service's"],
]);

const matches = (value: unknown, form: RegExp): string =>
  typeof value === 'string' && form.test(value) ? value : '';

/**
 * What the service said instead of a finished check. Its own words aren't passed on, since they could repeat the text:
 * only what has the form of a code, a place, a number or an id.
 */
export function errorOf(status: number, body: unknown, idOfHeader: unknown, skipped: number) {
  const said = (typeof body === 'object' && body !== null ? body : {}) as Record<string, unknown>;
  const code = matches(said.code, /^[a-z][a-z0-9_]{0,39}$/) || 'http_error';
  const form = /^(messages|known)(\[\d{1,6}\])?(\.[A-Za-z0-9_-]{1,40})?$/;
  // Messages that weren't sent again count too: the program's list has them.
  const field = matches(said.field, form).replace(/\d+(?=\])/, (n) => String(Number(n) + skipped));
  const limit = Number.isSafeInteger(said.limit) ? `at most ${Number(said.limit)}` : '';
  const id = matches(said.id, ID) || matches(idOfHeader, ID);
  const says = SAYS.get(code) ?? 'The text was not checked';
  return new ArchangelError(
    code,
    [says, field, limit].filter(Boolean).join(', '),
    status,
    id,
    field,
  );
}

export const ID = /^[A-Za-z0-9_-]{1,64}$/;
