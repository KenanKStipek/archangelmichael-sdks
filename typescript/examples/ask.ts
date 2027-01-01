// Your AI goes here. This one is anything that speaks OpenAI's format, at AI_URL.
export type Tool = { name: string; arguments: string };
export type Reply = {
  role: 'assistant';
  content: string | null;
  tool_calls?: { id: string; type: 'function'; function: Tool }[];
};

const send = (body: object) =>
  fetch(`${process.env.AI_URL}/v1/chat/completions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: 'made-up', ...body }),
  });

export async function askForReply(messages: object[]): Promise<Reply> {
  const response = await send({ messages });
  if (!response.ok) throw new Error(await response.text());
  const { choices } = (await response.json()) as { choices: { message: Reply }[] };
  return choices[0]!.message;
}

export const ask = async (messages: object[]) => (await askForReply(messages)).content ?? '';

/** The answer in pieces, as the AI writes them. */
export async function* askInPieces(messages: object[]): AsyncGenerator<string> {
  const response = await send({ messages, stream: true });
  let rest = '';
  const text = new TextDecoder();
  for await (const bytes of response.body as unknown as AsyncIterable<Uint8Array>) {
    const lines = (rest + text.decode(bytes, { stream: true })).split('\n');
    rest = lines.pop()!;
    for (const line of lines) {
      if (!line.startsWith('data: {')) continue;
      const { choices } = JSON.parse(line.slice(6)) as {
        choices: { delta: { content?: string } }[];
      };
      yield choices[0]?.delta.content ?? '';
    }
  }
}
