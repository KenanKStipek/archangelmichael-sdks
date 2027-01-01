<?php

declare(strict_types=1);

namespace ArchangelMichael;

/** @internal What all the results of one chat share: the names. */
final class Chat
{
    public string $known = '{"values":{},"state":""}'; // in JSON, as it came: PHP can't tell {} from []
    /** @var array<string, string> */
    public array $values = [];
    /** @var list<string> the names that hold a secret */
    public array $secrets = [];
    /** @var list<string> */
    public array $notInAnswers = [];
    /** @var list<string> */
    public array $notInTools = [];
    /** @var list<string> */
    public array $notInLinks = [];
    private bool $isNew = true;

    public function __construct(
        #[\SensitiveParameter] private readonly Service $service,
        #[\SensitiveParameter] ?string $known,
    ) {
        if ($known === null) {
            return;
        }
        $read = json_decode($known);
        if (!Service::isKnown($read)) {
            throw self::wrong('known', 'known has to be what known() gave');
        }
        $this->learn($known, $read);
    }

    private function learn(#[\SensitiveParameter] string $known, #[\SensitiveParameter] \stdClass $read): void
    {
        [$this->known, $this->values, $this->isNew] = [$known, (array) $read->values, false];
    }

    public function check(#[\SensitiveParameter] mixed $given): Safe
    {
        $messages = self::prepared($given);
        $answer = $this->service->check($messages, $this->isNew ? null : $this->known);
        $this->secrets = $answer->secrets;
        $this->notInAnswers = $answer->not_in_answers;
        $this->notInTools = $answer->not_in_tools;
        $this->notInLinks = $answer->not_in_links;
        if ($answer->ok) { // after a refusal the chat still knows what it knew before
            $this->learn(json_encode($answer->known, Service::JSON), $answer->known);
        }
        return new Safe($this, $messages, $answer);
    }

    private static function wrong(string $field, string $sentence): ArchangelException
    {
        return new ArchangelException('invalid_request', $sentence, field: $field);
    }

    /** The messages, if we can check all that is in them. */
    private static function prepared(#[\SensitiveParameter] mixed $given): array
    {
        $messages = is_string($given) ? [['role' => 'user', 'content' => $given]] : $given;
        if (!is_array($messages) || !array_is_list($messages)) {
            throw self::wrong('messages', 'check takes a text or a list of messages');
        }
        if ($messages === []) {
            throw self::wrong('messages', 'There is no message to check');
        }
        foreach ($messages as $i => $message) {
            $at = "messages[$i]";
            if (!is_array($message)) {
                throw self::wrong($at, "$at has to be an array with role and content");
            }
            foreach (array_diff(array_keys($message), ['role', 'content', 'name', 'tool_call_id', 'id']) as $field) {
                throw self::notChecked($at, (string) $field);
            }
            if (!is_string($message['role'] ?? null)) {
                throw self::wrong("$at.role", "$at.role has to be a text, such as user");
            }
            if (!is_string($message['content'] ?? null)) {
                $what = 'Send each text as a message of its own, and no images';
                throw self::wrong("$at.content", "$at.content has to be a text. $what");
            }
            // Half a character, as a cut emoji leaves one, becomes U+FFFD: it can't be sent.
            $messages[$i]['role'] = self::valid($message['role']);
            $messages[$i]['content'] = self::valid($message['content']);
        }
        return $messages;
    }

    private static function valid(#[\SensitiveParameter] string $text): string
    {
        return preg_match('//u', $text) ? $text : json_decode(json_encode($text, JSON_INVALID_UTF8_SUBSTITUTE));
    }

    private static function notChecked(string $at, #[\SensitiveParameter] string $field): ArchangelException
    {
        // A field's name can be a text of somebody's, by mistake.
        $isPlain = preg_match('/\A[A-Za-z0-9_-]{1,40}\z/', $field);
        $what = $field === 'tool_calls'
            ? "Keep this message in your own list, and check the tool's result with check(next)"
            : 'Leave it out: a message has role, content, name, tool_call_id and id';
        $says = ($isPlain ? "$at.$field" : "A field of $at") . " can't be checked. $what";
        return self::wrong($isPlain ? "$at.$field" : $at, $says);
    }
}
