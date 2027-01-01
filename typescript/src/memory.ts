import { createHash } from 'node:crypto';
import type { Known, Message } from './service.ts';
import type { Checked } from './index.ts';

/** A chat as it stood after a check. */
export interface Entry extends Checked {
  known: Known;
  contents: string[];
  /** When all of it was sent, by Date.now(). */
  whole: number;
  /** The key of the state that it came from. */
  from: string | undefined;
}

const MOST_STATES = 2000; // two for each chat
const MOST_BYTES = 32 * 1024 * 1024;

// For the whole process, since some programs make a client for each request they get. In memory alone.
const entries = new Map<string, { entry: Entry; bytes: number }>();
let bytes = 0;

/** A key for each beginning of the chat: the first message, the first two, and so on. */
export function keysOf(address: string, key: string, messages: Message[]): string[] {
  const hash = createHash('sha256');
  const add = (text: string) => hash.update(`${Buffer.byteLength(text)}:`).update(text);
  [address, key].forEach(add);
  return messages.map(({ role, content }) => {
    [role, content].forEach(add);
    return hash.copy().digest('base64');
  });
}

export function recall(key: string): Entry | undefined {
  const kept = entries.get(key);
  if (!kept) return undefined;
  entries.delete(key); // and to the end again: the first one is the one that wasn't used for longest
  entries.set(key, kept);
  return kept.entry;
}

export function remember(key: string, entry: Entry): void {
  const size = Buffer.byteLength(JSON.stringify(entry));
  // Two states of a chat are enough, this one and the one it came from, for a message that is edited or asked again.
  forget(entries.get(entry.from ?? '')?.entry.from ?? '');
  forget(key);
  entries.set(key, { entry, bytes: size });
  bytes += size;
  for (const oldest of entries.keys()) {
    if (entries.size <= MOST_STATES && bytes <= MOST_BYTES) break;
    forget(oldest);
  }
}

function forget(key: string): void {
  bytes -= entries.get(key)?.bytes ?? 0;
  entries.delete(key);
}
