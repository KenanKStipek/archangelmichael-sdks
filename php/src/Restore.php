<?php

declare(strict_types=1);

namespace ArchangelMichael;

/**
 * @internal Puts the values back into one text, whole or part by part.
 *
 * It knows whether it is inside of a web address: from http: or https:, or from // without a : before it, to the next
 * space, and over spaces too if it stands in angle brackets or quotes. An attacker's page can tell the AI to end with a
 * picture whose address holds a name. With the value in it, the browser would carry it away without a click.
 */
final class Restore
{
    // A word, or before it an escape that code has in a text (`\nEMAIL_1`, `%20EMAIL_1`), whose letters aren't the
    // word's; what a web address begins or ends with; and all that leads into a query or out of it.
    private const FINDS = '~\\\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[A-Za-z0-9_]++'
        . '|[:/>"\'\x00-\x20]|([?&=;$[\]\\\\]|[^:/>"\'?&=;$[\]\\\\\x00-\x20A-Za-z0-9_\-.\~#%@+]++)~';

    // No name is as long as this, with an escape before it and three underscores on each side.
    private const LONGEST = 300;

    // PHP's own limit is 512. What is deeper would be a text here, but JSON for the browser that gets it.
    private const DEEPEST = 10_000;

    private bool $plain = false; // in an address that a space ends
    /** @var array<string, true> the signs that end the others: each address with a sign waits for its own */
    private array $awaited = [];
    private int $place = 0; // see placeBehind
    private string $before = ''; // the last three characters of the part before

    /**
     * @param \Closure(string, bool, bool): ?string $valueOf the value for a name (in an address? in the query of one?);
     *     null: leave the name
     */
    private function __construct(#[\SensitiveParameter] private readonly \Closure $valueOf)
    {
    }

    /** The part with the values back in it, in one pass: what was put in isn't looked at again. */
    private function put(#[\SensitiveParameter] string $part): string
    {
        $all = $this->before . $part;
        $start = strlen($this->before);
        $back = preg_replace_callback(self::FINDS, function ($match) use ($all, $start) {
            [$find, $at] = $match[0];
            $at += $start;
            if ($find === "\n" || $find === "\r") {
                [$this->plain, $this->awaited, $this->place] = [false, [], 0];
            } elseif ($find <= ' ') {
                [$this->plain, $this->place] = [false, 0];
            } elseif ($find === ':') {
                $word = strtolower(substr($all, max(0, $at - 5), min(5, $at)));
                if ($word === 'https' || str_ends_with($word, 'http')) {
                    $this->begin($all, $at - ($word === 'https' ? 5 : 4));
                }
            } elseif ($find === '/') {
                if ($at > 0 && $all[$at - 1] === '/' && ($at < 2 || $all[$at - 2] !== ':')) {
                    $this->begin($all, $at - 1);
                }
            } elseif (str_contains('>"\'', $find)) {
                unset($this->awaited[self::signAt($all, $at)]);
                $this->place = 0;
            } elseif (isset($match[1]) || $find[0] === '\\') {
                $isAmp = $find === ';' && substr($all, max(0, $at - 4), min(4, $at)) === '&amp';
                $this->place = $isAmp ? $this->place : self::placeBehind($find, $this->place);
            } else {
                $name = preg_replace('/\A_{1,3}|_{1,3}\z/', '', $find); // Markdown's _EMAIL_1_
                $value = ($this->valueOf)($name, $this->plain || $this->awaited !== [], self::isQuery($this->place));
                return $value === null ? $find : substr_replace($find, $value, strspn($find, '_'), strlen($name));
            }
            return $find;
        }, $part, flags: PREG_OFFSET_CAPTURE);
        $this->pass($part);
        return $back;
    }

    /**
     * Where it goes on behind a sign, or behind a row of those that mean nothing in a query.
     *
     * 0: in no address. 1: in one, before its `?`. 2: in its query, before the `=` of a field. 6: in that field's
     * value. 3 and 4: before the `?` and behind it, but a sign came that can stand in an address and behind one,
     * such as a comma. 5: the name of a field has begun that leads back into the query with its `=`. Brackets and
     * `$` belong to a field's name (`filter[email]=`, `$filter=`), never to its value.
     */
    private static function placeBehind(#[\SensitiveParameter] string $sign, int $place): int
    {
        return match (true) {
            $place === 0 || strpbrk($sign, '"\'<>`\\') !== false => 0,
            $sign === '?' => [1 => 2, 3 => 5, 4 => 5][$place] ?? $place,
            $sign === '&' => [4 => 5, 6 => 2][$place] ?? $place,
            $sign === '=' => [2 => 6, 5 => 6][$place] ?? $place,
            $place === 5 && in_array($sign, ['[', ']', '$'], true) => 5,
            $place === 2 && in_array($sign, ['[', '$'], true) => 5,
            default => $place === 1 || $place === 3 ? 3 : 4,
        };
    }

    /** Whether a + is read as a space there. */
    private static function isQuery(int $place): bool
    {
        return $place === 2 || $place === 6;
    }

    /** A sign, with the backslash before it: \" ends only what began behind \", as in HTML that stands in JSON. */
    private static function signAt(#[\SensitiveParameter] string $text, int $at): string
    {
        return ($at > 0 && $text[$at - 1] === '\\' ? '\\' : '') . $text[$at];
    }

    /** For an address that begins here. */
    private function begin(#[\SensitiveParameter] string $all, int $at): void
    {
        $this->place = self::isQuery($this->place) ? $this->place : 1;
        if ($at > 0 && str_contains('<"\'', $all[$at - 1])) {
            $this->awaited[strtr(self::signAt($all, $at - 1), '<', '>')] = true;
        } elseif ($this->awaited === []) { // one without a sign doesn't count within one that waits for its own
            $this->plain = true;
        }
    }

    /** For a part in which there is nothing to put back. */
    private function pass(#[\SensitiveParameter] string $part): string
    {
        $this->before = substr($this->before . $part, -3);
        return $part;
    }

    /** The value for a name. In the query of a web address an email address has %2B: a server reads a + as a space. */
    public static function forQuery(string $name, #[\SensitiveParameter] ?string $value, bool $inQuery): ?string
    {
        $isRead = $inQuery && $value !== null && str_starts_with($name, 'EMAIL_');
        return $isRead ? str_replace('+', '%2B', $value) : $value;
    }

    /** The text with the values for names of ours that stand in it. */
    public static function names(#[\SensitiveParameter] string $text, #[\SensitiveParameter] array $values): string
    {
        return (new self(fn (string $name) => $values[$name] ?? null))->put($text);
    }

    /**
     * Only to look into: gives a text with these values in it, whatever stands around their names; null if it would be
     * longer than $most.
     *
     * @param array<string, string> $values
     * @return \Closure(string, int): ?string
     */
    public static function withValues(#[\SensitiveParameter] array $values): \Closure
    {
        // By their kinds, such as EMAIL, of which there are few: a look for each word takes much longer.
        $kinds = array_unique(array_map(fn ($name) => substr($name, 0, strrpos($name, '_')), array_keys($values)));
        $names = '/(?:' . implode('|', $kinds) . ')_[1-9][0-9]*+/';
        return function (#[\SensitiveParameter] string $text, int $most) use ($values, $names): ?string {
            $left = $most - strlen($text);
            $whole = preg_replace_callback($names, function ($match) use ($values, &$left) {
                $value = $values[$match[0]] ?? null;
                $left -= strlen($value ?? '');
                return $value === null || $left < 0 ? $match[0] : $value;
            }, $text);
            return $left < 0 ? null : $whole;
        };
    }

    /**
     * The text with the values back in it. Into JSON they are written as JSON, or a value with a quote in it would
     * become fields that the program believes.
     */
    public static function text(#[\SensitiveParameter] string $text, #[\SensitiveParameter] \Closure $valueOf): string
    {
        // Most AIs write JSON in a fence of code. Nothing else may stand around it.
        $fence = '/\A([ \t\r\n]*+```(?:json)?\r?\n)(.*)(```[ \t\r\n]*+)\z/is';
        [, $before, $inner, $after] = preg_match($fence, $text, $parts) ? $parts : ['', '', $text, ''];
        $isJson = preg_match('/\A[ \t\r\n]*+[{[]/', $inner);
        $back = $isJson ? self::json($inner, $valueOf) : null;
        return $back === null ? (new self($valueOf))->put($text) : $before . $back . $after;
    }

    /** The same for a text in pieces. A word at the end of a piece waits: it may go on in the next. */
    public static function pieces(iterable $pieces, #[\SensitiveParameter] \Closure $valueOf): \Generator
    {
        $to = new self($valueOf);
        $held = '';
        foreach ($pieces as $piece) {
            $held .= $piece;
            $word = strlen(rtrim($held, 'A..Za..z0..9_'));
            if ($word > 0 && str_contains('\\%', $held[$word - 1])) {
                $word--; // or it is an escape
            }
            // A longer word is no name, so its beginning passes as it is.
            $cut = max($word, strlen($held) - self::LONGEST);
            $certain = $to->put(substr($held, 0, $word)) . $to->pass(substr($held, $word, $cut - $word));
            $held = substr($held, $cut);
            if ($certain !== '') {
                yield $certain;
            }
        }
        if ($held !== '') {
            yield $to->put($held);
        }
    }

    /** The same inside each string of a JSON text. Everything else stays as it is written. Null: it isn't JSON. */
    public static function json(#[\SensitiveParameter] string $json, #[\SensitiveParameter] \Closure $valueOf): ?string
    {
        if (trim($json) === '') {
            return $json;
        }
        if (self::read($json) === null && trim($json) !== 'null') {
            return null;
        }
        // Not with a pattern: for a long string, PHP's reach their limit.
        $back = '';
        $done = 0;
        while (($start = strpos($json, '"', $done)) !== false) {
            $end = $start + 1;
            while ($json[$end += strcspn($json, '"\\', $end)] === '\\') {
                $end += 2;
            }
            $written = substr($json, $start, ++$end - $start);
            $text = self::read($written);
            $restored = (new self($valueOf))->put($text);
            $back .= substr($json, $done, $start - $done);
            $back .= $restored === $text ? $written : json_encode($restored, Service::JSON | JSON_INVALID_UTF8_SUBSTITUTE);
            $done = $end;
        }
        return $back . substr($json, $done);
    }

    /** Null: it can't be read. Half a character, which PHP refuses, becomes U+FFFD. */
    private static function read(#[\SensitiveParameter] string $json): mixed
    {
        $escapes = '/\\\\(?:ud[89ab][0-9a-f]{2}\\\\ud[c-f][0-9a-f]{2}|(ud[89a-f][0-9a-f]{2})|.)/i';
        $whole = preg_replace_callback($escapes, fn ($m) => isset($m[1]) ? '\ufffd' : $m[0], $json);
        return json_decode($whole, true, self::DEEPEST, JSON_INVALID_UTF8_SUBSTITUTE);
    }
}
