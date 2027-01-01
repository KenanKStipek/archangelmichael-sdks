import { ArchangelMichael } from 'archangelmichael';
import { ask } from './ask.ts';

const am = new ArchangelMichael(); // reads ARCHANGEL_API_KEY

const safe = await am.check('Write to jane@example.com: her bread is ready.');
// Your AI reads: Write to EMAIL_1: her bread is ready.
const answer = await ask(safe.messages);
console.log(safe.restore(answer));
