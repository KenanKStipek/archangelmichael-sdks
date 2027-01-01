import { ArchangelMichael } from 'archangelmichael';
import { askInPieces } from './ask.ts';

const am = new ArchangelMichael();

const safe = await am.check('Is jane@example.com right?');
for await (const piece of safe.restoreStream(askInPieces(safe.messages))) {
  process.stdout.write(piece);
}
process.stdout.write('\n');
