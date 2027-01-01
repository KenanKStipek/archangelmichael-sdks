<?php

declare(strict_types=1);

namespace ArchangelMichael;

/** @internal The way to the service, and what it may answer. */
final class Service
{
    private const VERSION = '0.1.0';
    private const LIMIT = 10e9; // for a whole call, in nanoseconds: both tries and the wait between them
    private const LARGEST = 32 * 1024 * 1024;
    // They end by themselves: our service seldom needs a third or a fourth. What is known never goes out in clear.
    private const MOST_ROUNDS = 5;
    private const ACCEPTED = 1024 * 1024; // as much as the service takes at once, today
    private const MOST_TO_SEARCH = 20_000_000;
    private const SHORTEST_PIECE = 4; // shorter ones stand everywhere
    // What parts the runs of plain letters and digits. An escape does as a whole: no other spelling of `%2B` has the 2B;
    // and so does a letter with an accent behind it, which can be one character elsewhere.
    private const BETWEEN
        = '/[A-Za-z0-9](?:\xCC[\x80-\xBF]|\xCD[\x80-\xAF])'
        . '|&[#A-Za-z0-9]{1,10};|\\\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[^A-Za-z0-9]/';
    private const HEX = '(?:3[0-9]|[46][1-9A-Fa-f]|[57][0-9Aa])';
    // A letter or a digit of full width, or as an escape: `&#120;`, `&#x78;`, `\u0078`, `\x78`, `%78`.
    private const OTHER_LETTER = '/\xEF\xBC[\x90-\x99\xA1-\xBA]|\xEF\xBD[\x81-\x9A]'
        . '|&#0*+(?:4[89]|5[0-7]|6[5-9]|[78][0-9]|90|9[7-9]|1[01][0-9]|12[0-2]);'
        . '|&#[Xx]0*+' . self::HEX . ';|(?:\\\\u00|\\\\x|%)' . self::HEX . '/';
    // An empty message at the end of a part. Only the last `user` message of a request can refuse all of it, and where one
    // comes in a later part, an old one shouldn't.
    private const BEHIND = ['role' => 'user', 'content' => ''];
    // A new connection was there, and broke. (For a used one, which can have been dead before, curl says something else.)
    private const BROKEN = [CURLE_GOT_NOTHING, CURLE_SEND_ERROR, CURLE_RECV_ERROR];
    private const NAME = '/\A[A-Z][A-Z0-9_]*_[1-9][0-9]*\z/';
    public const JSON = JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES;

    // One for the whole process: it keeps the connection open for the next call.
    private static ?\CurlHandle $curl = null;
    private static int $process = 0;

    private readonly string $address;

    public function __construct(#[\SensitiveParameter] string $address, #[\SensitiveParameter] private readonly string $key)
    {
        // https, or this computer: a key and a text go over nothing else.
        $form = '~\A(https://([a-z0-9.-]+|\[[0-9a-f:.]+\])|http://(localhost|127\.0\.0\.1|\[::1\]))(:[0-9]{1,5})?/?\z~i';
        if (!preg_match($form, $address)) {
            throw new ArchangelException('bad_address', 'The address has to be https://, a name, and no more');
        }
        $this->address = rtrim($address, '/');
    }

    /**
     * Sends messages in parts, if they are more than the service takes at once. A value that a part gives away can stand in
     * one before it: then all of them go once more, with all that is known.
     *
     * @param list<array{role: string, content: string}> $messages
     * @param ?string $known in JSON, as it came
     */
    public function check(#[\SensitiveParameter] array $messages, #[\SensitiveParameter] ?string $known): \stdClass
    {
        $sent = array_map(fn ($m) => ['role' => $m['role'], 'content' => $m['content']], $messages);
        $end = hrtime(true) + self::LIMIT;
        [$all, $isClean] = $this->checkOnce($sent, $known, $end);
        for ($rounds = 1; !$isClean; $rounds++) {
            if ($rounds === self::MOST_ROUNDS) {
                throw self::badAnswer($all->id);
            }
            [$all, $isClean] = $this->checkOnce($sent, json_encode($all->known, self::JSON), $end);
        }
        return $all;
    }

    private static function badAnswer(#[\SensitiveParameter] mixed $id): ArchangelException
    {
        return new ArchangelException('bad_answer', "The answer isn't a finished check", 200, ArchangelException::idOf($id));
    }

    /** @return array{\stdClass, bool} the answer, and whether no part gave away a value of one before it */
    private function checkOnce(#[\SensitiveParameter] array $sent, #[\SensitiveParameter] ?string $known, float $end): array
    {
        $all = null;
        $parts = [];
        for ($at = 0; $at < count($sent); $at += count($part)) {
            $given = $all ? json_encode($all->known, self::JSON) : $known;
            $rest = array_slice($sent, $at);
            $part = array_splice($rest, 0, self::fitting($rest, $given));
            $isLast = !in_array('user', array_column($rest, 'role'), true);
            $answer = $this->checkPart($isLast ? $part : [...$part, self::BEHIND], $given, $end, $at);
            if ($answer->ok) {
                $answer->messages = array_slice($answer->messages, 0, count($part));
            }
            $parts[] = [$answer->messages, $answer->known, $answer->secrets];
            if ($all) {
                $answer->found = [...$all->found, ...$answer->found];
                $answer->messages = $answer->ok ? [...$all->messages, ...$answer->messages] : null;
                // `attack` is about all that came after the AI's last message.
                $isOver = in_array('assistant', array_column($part, 'role'), true);
                $answer->attack = $answer->attack || ($all->attack && !$isOver);
            }
            $all = $answer;
            if (!$all->ok) {
                return [$all, true];
            }
        }
        $isClean = true;
        foreach (array_slice($parts, 0, -1) as [$came, $then, $secrets]) {
            $isClean = $isClean && !self::givesAway($all, $then, $secrets, $came);
        }
        return [$all, $isClean];
    }

    private static function bodyOf(#[\SensitiveParameter] array $sent, #[\SensitiveParameter] ?string $known): string
    {
        return '{"messages":' . json_encode($sent, self::JSON) . ($known === null ? '' : ",\"known\":$known") . '}';
    }

    /** How many of the messages the service takes at once; at least one, whose size is the service's matter. */
    private static function fitting(#[\SensitiveParameter] array $sent, #[\SensitiveParameter] ?string $known): int
    {
        if (count($sent) <= 1000 && strlen(self::bodyOf($sent, $known)) <= self::ACCEPTED) {
            return count($sent);
        }
        $size = strlen(self::bodyOf([self::BEHIND], $known));
        foreach ($sent as $i => $message) {
            $size += strlen(json_encode($message, self::JSON)) + 1;
            if ($size > self::ACCEPTED || $i === 999) {
                return max($i, 1);
            }
        }
        return max(count($sent) - 1, 1); // without the empty one all of them would fit, but for a few bytes
    }

    /**
     * The longest run of plain letters and digits in a value, the first one of equally long ones. It stays whole where
     * the value is written in another way, as with `\/`, `&amp;` or `%2B`, unless a letter
     * itself is (see OTHER_LETTER).
     */
    private static function pieceOf(#[\SensitiveParameter] string $value): string
    {
        $longest = '';
        foreach (preg_split(self::BETWEEN, $value) as $run) {
            $longest = strlen($run) > strlen($longest) ? $run : $longest;
        }
        return $longest;
    }

    /** All of them, without what stands between: the same in most spellings. */
    private static function lettersOf(#[\SensitiveParameter] string $value): string
    {
        return implode('', preg_split(self::BETWEEN, $value));
    }

    /**
     * Whether a value that is new since then stands in one of the messages that came back: those go to the AI. In what was
     * sent it can stand with a sign in it that nobody sees, and that the service took out. Of a secret, a piece is enough:
     * it can be written in another way there, or have a name in it. The app's own words stay.
     */
    private static function givesAway(
        #[\SensitiveParameter] \stdClass $now,
        #[\SensitiveParameter] \stdClass $then,
        array $secretsThen,
        #[\SensitiveParameter] array $came,
    ): bool {
        $values = (array) $now->known->values;
        $fresh = array_diff_key($values, (array) $then->values);
        $old = array_filter($came, fn ($m) => !in_array($m->role, ['system', 'developer'], true));
        $size = array_sum(array_map(fn ($m) => strlen($m->content), $old));
        if (count($fresh) * $size > self::MOST_TO_SEARCH) {
            return true; // to look would take longer than to send it
        }
        foreach ($old as $message) {
            foreach ($fresh as $value) {
                if (str_contains($message->content, $value)) {
                    return true;
                }
            }
        }

        $secrets = array_flip($now->secrets);
        // Also a known value that turned out to be one: `password: ` and an address.
        $news = array_diff_key(array_intersect_key($values, $secrets), array_flip($secretsThen));
        $pieces = array_map(self::pieceOf(...), $news);
        if (!$pieces || !$old) {
            return false;
        }
        if (min(array_map(strlen(...), $pieces)) < self::SHORTEST_PIECE) {
            return true;
        }
        if (preg_grep(self::OTHER_LETTER, $news)) {
            return true;
        }
        if (count($secrets) * strlen(implode('', $news)) > self::MOST_TO_SEARCH) {
            return true;
        }
        // The other names go back into the text: a piece can begin before one, and end in it. So does a secret that is
        // a part of a new one, there perhaps in another spelling.
        $parts = array_filter(array_intersect_key($values, $secrets), function ($value) use ($news) {
            $letters = self::lettersOf($value);
            foreach ($news as $one) {
                $its = self::lettersOf($one);
                $isIn = str_contains($one, $value) || ($its !== $letters && str_contains($its, $letters));
                if ($one !== $value && $isIn) {
                    return true;
                }
            }
            return false;
        });
        $wholeOf = Restore::withValues(array_diff_key($values, $secrets) + $parts);
        $left = intdiv(self::MOST_TO_SEARCH, count($pieces));
        foreach ($old as $message) {
            $whole = $wholeOf($message->content, $left);
            if ($whole === null || preg_match(self::OTHER_LETTER, $whole)) {
                return true;
            }
            foreach ($pieces as $piece) {
                if (str_contains($whole, $piece)) {
                    return true;
                }
            }
            $left -= strlen($whole);
        }
        return false;
    }

    /** One request, tried once more where that can help. $skipped: messages before these. */
    private function checkPart(
        #[\SensitiveParameter] array $sent,
        #[\SensitiveParameter] ?string $known,
        float $end,
        int $skipped,
    ): \stdClass {
        [$status, $headers, $text] = $this->ask(self::bodyOf($sent, $known), $end);
        // As objects, not as arrays: an empty {} would come back as [].
        $read = json_decode($text);
        unset($text); // a long one leaves too little room for what follows
        if ($status !== 200) {
            throw ArchangelException::ofAnswer($status, $read, $headers['x-request-id'] ?? '', $skipped);
        }
        if (self::isAnswer($read, $sent) && (!$read->ok || self::keeps($read->known, $known))) {
            foreach ($read->found as $f) {
                $f->message += $skipped;
            }
            return $read;
        }
        throw self::badAnswer($read->id ?? null);
    }

    /** @return array{int, array<string, string>, string} status, headers, text */
    private function ask(#[\SensitiveParameter] string $body, float $end): array
    {
        for ($last = false;; $last = true) {
            $answer = $this->askOnce($body, $end);
            if (is_array($answer)) {
                $said = $answer[1]['retry-after'] ?? '';
                $wait = preg_match('/\A[0-9]+\z/', $said) ? $said * 1e9 : 1e9;
                if ($last || !in_array($answer[0], [429, 503], true) || hrtime(true) + $wait >= $end) {
                    return $answer;
                }
                usleep((int) ($wait / 1000));
            } elseif (hrtime(true) >= $end - 5e6) { // curl's clock may be a little early
                throw new ArchangelException('timeout', 'No answer within 10 seconds');
            } elseif (strlen($body) > self::ACCEPTED && in_array($answer, self::BROKEN, true)) {
                // The service says 413 and closes while we still send, so we can't read it.
                throw new ArchangelException('body_too_large', ArchangelException::TOO_MUCH);
            } elseif ($last) {
                throw new ArchangelException('no_connection', "The service can't be reached");
            }
        }
    }

    /**
     * Curl's number for what went wrong: the connection broke, or the time was up.
     *
     * @return int|array{int, array<string, string>, string}
     */
    private function askOnce(#[\SensitiveParameter] string $body, float $end): int|array
    {
        if (self::$process !== getmypid()) { // after a fork, the parent's connection isn't ours
            self::$process = getmypid();
            self::$curl = curl_init();
        }
        $headers = [];
        $text = '';
        $isTooLarge = false;
        $sent = 0;
        $nonce = rtrim(strtr(base64_encode(random_bytes(16)), '+/', '-_'), '=');
        curl_reset(self::$curl);
        curl_setopt_array(self::$curl, [
            CURLOPT_URL => "$this->address/v1/check",
            // In pieces, or curl would send it again by itself where a used connection breaks: that try is ours.
            CURLOPT_UPLOAD => true,
            CURLOPT_CUSTOMREQUEST => 'POST',
            CURLOPT_INFILESIZE => strlen($body),
            CURLOPT_READFUNCTION => function ($_, $__, int $length) use ($body, &$sent) {
                $piece = substr($body, $sent, $length);
                $sent += strlen($piece);
                return $piece;
            },
            CURLOPT_HTTPHEADER => [
                "Authorization: Bearer $this->key",
                'Content-Type: application/json',
                "Check-Nonce: $nonce",
                'Expect:', // or a long text would wait a second for a 100
            ],
            CURLOPT_USERAGENT => 'archangelmichael-php/' . self::VERSION,
            CURLOPT_HTTP_VERSION => CURL_HTTP_VERSION_1_1,
            CURLOPT_FOLLOWLOCATION => false, // a redirect would take the key and the text to somebody else
            CURLOPT_TIMEOUT_MS => max(1, (int) (($end - hrtime(true)) / 1e6)),
            CURLOPT_HEADERFUNCTION => function ($_, string $line) use (&$headers) {
                [$name, $value] = explode(':', $line, 2) + [1 => ''];
                $name = strtolower($name);
                $value = isset($headers[$name]) ? "$headers[$name], " . trim($value) : trim($value);
                $headers = str_starts_with($line, 'HTTP/') ? [] : [$name => $value] + $headers;
                return strlen($line);
            },
            CURLOPT_WRITEFUNCTION => function ($_, #[\SensitiveParameter] string $piece) use (&$text, &$isTooLarge) {
                $text .= $piece;
                $isTooLarge = strlen($text) > self::LARGEST;
                return $isTooLarge ? 0 : strlen($piece);
            },
        ]);
        if (str_starts_with($this->address, 'http:')) {
            curl_setopt(self::$curl, CURLOPT_PROXY, ''); // the proxy of the computer isn't for the computer itself
        }
        $isWhole = curl_exec(self::$curl); // false if a part is missing
        if (!$isWhole && !$isTooLarge) {
            $error = curl_errno(self::$curl);
            self::$curl = curl_init(); // the next try begins anew
            return $error;
        }
        $status = curl_getinfo(self::$curl, CURLINFO_RESPONSE_CODE);
        if ($status === 200 && ($headers['check-nonce'] ?? '') !== $nonce) {
            // It answers another question, and could hold another person's values. The connection ends with it.
            self::$curl = curl_init();
            $why = 'If it says so each time, something on the way takes the header Check-Nonce away';
            throw new ArchangelException('bad_answer', "This isn't an answer to this check. $why", 200);
        }
        return [$status, $headers, $isTooLarge ? '' : $text];
    }

    /** Whether it can be what `known` gave: the value behind each name, and a text of ours. */
    public static function isKnown(#[\SensitiveParameter] mixed $x): bool
    {
        if (!is_object($x->values ?? null) || !is_string($x->state ?? null)) {
            return false;
        }
        foreach ($x->values as $name => $value) {
            if (!preg_match(self::NAME, (string) $name) || !is_string($value) || $value === '') {
                return false;
            }
        }
        return true;
    }

    /** Whether it is what the contract says, for these messages. */
    private static function isAnswer(#[\SensitiveParameter] mixed $x, #[\SensitiveParameter] array $sent): bool
    {
        $isPlace = fn ($n) => is_int($n) && $n >= 0;
        $areAll = fn ($list, $is) => is_array($list) && array_filter($list, $is) === $list;
        $isFound = fn ($f) => $isPlace($f->message ?? null) && $f->message < count($sent)
            && $isPlace($f->start ?? null) && $isPlace($f->end ?? null)
            && $areAll($f->names ?? null, is_string(...))
            && property_exists($f, 'text') && ($f->text === null || is_string($f->text));
        if (!is_object($x) || !property_exists($x, 'messages')) {
            return false;
        }
        $roles = fn ($messages) => array_map(fn ($m) => $m->role ?? null, $messages);
        $isRight = match ($x->ok ?? null) {
            true => $areAll($x->messages, fn ($m) => is_string($m->content ?? null))
                && $roles($x->messages) === array_column($sent, 'role'),
            false => $x->messages === null,
            default => false,
        };
        return $isRight
            && is_string($x->id ?? null)
            && $areAll($x->found ?? null, $isFound)
            && self::isKnown($x->known ?? null)
            && (!$x->ok || self::isTrue($x, $sent))
            && is_bool($x->attack ?? null)
            && $areAll($x->secrets ?? null, is_string(...))
            && $areAll($x->not_in_answers ?? null, is_string(...))
            && $areAll($x->not_in_tools ?? null, is_string(...))
            && $areAll($x->not_in_links ?? null, is_string(...));
    }

    /**
     * Whether what was found, put into the texts that were sent, gives the texts that came back. Without this, a value
     * that `found` calls masked could still stand there, or another person's text.
     */
    private static function isTrue(#[\SensitiveParameter] \stdClass $x, #[\SensitiveParameter] array $sent): bool
    {
        $found = [];
        foreach ($x->found as $f) {
            if ($f->text !== null) {
                $found[$f->message][] = $f;
            }
        }
        $values = (array) $x->known->values;
        foreach ($sent as $i => ['content' => $text]) {
            $came = $x->messages[$i]->content;
            $made = '';
            $at = 0;
            foreach ($found[$i] ?? [] as $f) {
                if ($f->start < $at || $f->end < $f->start || $f->end > strlen($text)) {
                    return false;
                }
                $made .= substr($text, $at, $f->start - $at) . $f->text;
                $at = $f->end;
                // The value has to have stood there, perhaps as names of ours, or with escapes, which the service has read.
                $isKnown = isset($values[$f->text]);
                $there = substr($text, $f->start, $f->end - $f->start);
                $value = $values[$f->text] ?? '';
                if (strpbrk($there, '\\%&') === false && !str_contains($there, $value)
                    && !str_contains(Restore::names($there, $values), $value)) {
                    return false;
                }
                // A name that nobody gave; and with a digit behind it, SECRET_1 is another one.
                if ($isKnown ? preg_match('/\A[0-9]/', substr($came, strlen($made), 1)) : preg_match(self::NAME, $f->text)) {
                    return false;
                }
            }
            if ($made . substr($text, $at) !== $came) {
                return false;
            }
        }
        return true;
    }

    /** A name keeps its value as long as the chat lasts. */
    private static function keeps(#[\SensitiveParameter] \stdClass $now, #[\SensitiveParameter] ?string $before): bool
    {
        foreach (json_decode($before ?? '')->values ?? [] as $name => $value) {
            if (($now->values->$name ?? null) !== $value) {
                return false;
            }
        }
        return true;
    }
}
