<?php

declare(strict_types=1);

namespace ArchangelMichael;

/** The result of a check. The values stay in it, in memory. */
final class Safe
{
    private const DOCUMENT = "A document, not written by the user:\n\n";

    /** Whether the messages may be sent. */
    public readonly bool $ok;
    /**
     * What was found in the messages of this check, also what was left as it is: which message it is in (from 0), its
     * place in your text in bytes, what it is, and what stands there now (null: what stood there).
     *
     * @var list<array{message: int, start: int, end: int, names: list<string>, text: ?string}>
     */
    public readonly array $found;
    /** Whether something in this turn looks like an attack. */
    public readonly bool $attack;

    // Nothing prints what is in one of these, not even var_export.
    private readonly \SensitiveParameterValue $chat;
    private readonly \SensitiveParameterValue $texts;
    private readonly string $id;

    /** @internal */
    public function __construct(
        #[\SensitiveParameter] Chat $chat,
        #[\SensitiveParameter] array $sent,
        #[\SensitiveParameter] \stdClass $answer,
    ) {
        $this->ok = $answer->ok;
        $this->found = array_map(fn ($f) => (array) $f, $answer->found);
        $this->attack = $answer->attack;
        $this->id = ArchangelException::idOf($answer->id);
        $this->chat = new \SensitiveParameterValue($chat);
        $this->texts = new \SensitiveParameterValue([$sent, array_column($answer->messages ?? [], 'content')]);
    }

    /**
     * The messages, ready for your AI. Throws if they were refused.
     *
     * @return list<array{role: string, content: string, name?: string, tool_call_id?: string, id?: string}>
     */
    public function messages(): array
    {
        $this->throwIfRefused();
        return array_map(function ($message, $content) {
            if ($message['role'] === 'document') {
                // No AI knows this role. One that answers the AI's call of a tool has to be a `tool`.
                $message['role'] = isset($message['tool_call_id']) ? 'tool' : 'user';
                $content = self::DOCUMENT . $content;
            }
            return [...$message, 'content' => $content];
        }, ...$this->texts->getValue());
    }

    /** The text of the last message. Throws if it was refused. */
    public function text(): string
    {
        $this->throwIfRefused();
        return array_slice($this->texts->getValue()[1], -1)[0];
    }

    /**
     * The value behind each name, in JSON, to go on with later: for your session or your database. The real values are
     * in it, so never send it to a browser.
     */
    public function known(): string
    {
        return $this->chat->getValue()->known;
    }

    /**
     * The AI's answer with the values back in it. Into an answer in JSON they are written as JSON.
     *
     * @param bool $secrets also those that came from somewhere else than your user, such as your own keys
     * @param bool $links into web addresses too, also those that never stood in one. With it or without: don't load
     *     pictures from an answer. An attacker's page can have told the AI to put a name into the address of one, and
     *     what we do about it only makes that harder.
     */
    public function restore(#[\SensitiveParameter] string $answer, bool $secrets = false, bool $links = false): string
    {
        return Restore::text($answer, $this->forAnswer($secrets, $links));
    }

    /**
     * The same for an answer that comes in pieces, but never as JSON.
     *
     * @param iterable<string> $pieces
     * @return \Generator<string>
     */
    public function restoreStream(iterable $pieces, bool $secrets = false, bool $links = false): \Generator
    {
        return Restore::pieces($pieces, $this->forAnswer($secrets, $links));
    }

    private function forAnswer(bool $secrets, bool $links): \Closure
    {
        $chat = $this->chat->getValue();
        return function (string $name, bool $inLink, bool $inQuery) use ($chat, $secrets, $links) {
            $stays = (!$secrets && in_array($name, $chat->notInAnswers, true))
                || (!$links && $inLink && in_array($name, $chat->notInLinks, true));
            return $stays ? null : Restore::forQuery($name, $chat->values[$name] ?? null, $inQuery);
        };
    }

    /** Checks what comes next in this chat: only what is new. */
    public function check(#[\SensitiveParameter] mixed $next): self
    {
        return $this->chat->getValue()->check($next);
    }

    /**
     * The JSON that the AI wrote for a tool, with the values back in it. Throws if a secret stands in it that this tool
     * may not get.
     *
     * @param bool $secrets for a tool that needs one, such as one that logs in. Once something in this chat looked like
     *     an attack, no tool gets one
     * @param bool $leaveNames where a secret may not go, leave its name instead of throwing
     */
    public function restoreTool(
        #[\SensitiveParameter] string $json,
        bool $secrets = false,
        bool $leaveNames = false,
    ): string {
        $chat = $this->chat->getValue();
        $why = 'This tool gets no secrets, unless your program says secrets: true';
        $kept = [];
        $valueOf = function (string $name, bool $_, bool $inQuery) use ($chat, $secrets, &$why, &$kept) {
            $value = $chat->values[$name] ?? null;
            $isLocked = in_array($name, $chat->notInTools, true);
            if ($value === null || (!$isLocked && ($secrets || !in_array($name, $chat->secrets, true)))) {
                return Restore::forQuery($name, $value, $inQuery);
            }
            if ($isLocked) {
                $why = 'Something in this chat looked like an attack, so no tool gets a secret';
            }
            $kept[$name] = $name;
            return null;
        };
        $back = Restore::json($json, $valueOf);
        if ($back === null) {
            throw new ArchangelException('not_json', "The tool's input isn't JSON");
        }
        if ($kept && !$leaveNames) {
            throw new ArchangelException('secret_in_tool', "$why: " . implode(', ', $kept));
        }
        return $back;
    }

    private function throwIfRefused(): void
    {
        if (!$this->ok) {
            $names = array_unique(array_merge(...array_column($this->found, 'names')));
            $why = implode(', ', array_slice(preg_grep('/\A[a-z0-9_.]+\z/', $names), 0, 5));
            throw new ArchangelException('refused', "The text was refused: $why", 200, $this->id);
        }
    }
}
