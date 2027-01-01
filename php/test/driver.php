<?php

// Does with the SDK what cases/run.mjs says, line by line (cases/README.md).
declare(strict_types=1);

use ArchangelMichael\ArchangelException;
use ArchangelMichael\Client;
use ArchangelMichael\Safe;

require __DIR__ . '/stand-in/vendor/autoload.php';

// Whatever PHP has to say is a mistake of ours. It stands in the answer as an error that isn't the SDK's.
error_reporting(E_ALL);
set_error_handler(fn ($no, $text, $file, $line) => throw new ErrorException($text, 0, $no, $file, $line));

final class Driver
{
    private array $held = [];

    private static function printed(mixed $x): string
    {
        ob_start();
        var_dump($x);
        var_export($x);
        debug_zval_dump($x);
        print_r($x);
        print_r((array) $x);
        try {
            echo serialize($x);
        } catch (Exception $e) {
            echo $e->getMessage();
        }
        return ob_get_clean() . json_encode($x) . ($x instanceof Stringable ? $x : '');
    }

    private static function told(Throwable $e): array
    {
        $printed = self::printed($e) . print_r($e->getTrace(), true) . var_export($e->getPrevious(), true);
        if (!$e instanceof ArchangelException) {
            return ['other' => true, 'printed' => $printed];
        }
        return ['code' => $e->getCode(), 'status' => $e->status, 'id' => $e->id, 'field' => $e->field,
            'message' => $e->getMessage(), 'printed' => $printed];
    }

    private static function orError(callable $read): mixed
    {
        try {
            return $read();
        } catch (Throwable $e) {
            return ['error' => self::told($e)];
        }
    }

    private static function look(Safe $safe): array
    {
        return ['ok' => $safe->ok, 'text' => self::orError($safe->text(...)), 'messages' => self::orError($safe->messages(...)),
            'found' => $safe->found, 'attack' => $safe->attack, 'known' => json_decode($safe->known()), 'printed' => self::printed($safe)];
    }

    private function begin(): void
    {
        $this->held = [];
    }

    private function client(#[SensitiveParameter] object $o): array
    {
        $given = array_filter(['key' => $o->key ?? null, 'url' => $o->url ?? null], fn ($x) => $x !== null);
        $am = $this->held[$o->as] = new Client(...$given);
        return ['printed' => self::printed($am)];
    }

    private function check(#[SensitiveParameter] object $o): array
    {
        $given = property_exists($o, 'messages') ? json_decode(json_encode($o->messages), true) : $o->text;
        $more = isset($o->known) ? ['known' => json_encode($o->known, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES)] : [];
        $given = self::withHalves($given);
        return self::look($this->held[$o->as] = $this->held[$o->on]->check($given, ...$more));
    }

    /** No JSON can hold half a character: it comes as U+E000. */
    private static function withHalves(#[SensitiveParameter] mixed $x): mixed
    {
        return is_array($x) ? array_map(self::withHalves(...), $x) : (is_string($x) ? str_replace("\u{e000}", "\xf0\x9f", $x) : $x);
    }

    private function restore(#[SensitiveParameter] object $o): string
    {
        return $this->held[$o->on]->restore($o->text, secrets: $o->secrets ?? false, links: $o->links ?? false);
    }

    private function restore_stream(#[SensitiveParameter] object $o): array
    {
        $read = 0;
        $pieces = (function () use ($o, &$read) {
            foreach ($o->pieces as $piece) {
                $read++;
                yield $piece;
            }
        })();
        $out = [];
        foreach ($this->held[$o->on]->restoreStream($pieces, secrets: $o->secrets ?? false, links: $o->links ?? false) as $piece) {
            $out[] = [$read, $piece];
        }
        return $out;
    }

    /** As one piece for each letter, and cut at every place into two and into three. */
    private function restore_cuts(#[SensitiveParameter] object $o): array
    {
        $letters = preg_split('//u', $o->text, flags: PREG_SPLIT_NO_EMPTY);
        $part = fn (int $from, ?int $to = null) => implode('', array_slice($letters, $from, $to === null ? null : $to - $from));
        $ways = (function () use ($letters, $part) {
            yield $letters;
            for ($i = 1; $i < count($letters); $i++) {
                yield [$part(0, $i), $part($i)];
                for ($j = $i + 1; $j < count($letters); $j++) {
                    yield [$part(0, $i), $part($i, $j), $part($j)];
                }
            }
        })();
        $results = [];
        $cuts = 0;
        foreach ($ways as $pieces) {
            $cuts++;
            $stream = $this->held[$o->on]->restoreStream($pieces, secrets: $o->secrets ?? false, links: $o->links ?? false);
            $results[implode('', iterator_to_array($stream, false))] = true;
        }
        return ['results' => array_map(strval(...), array_keys($results)), 'cuts' => $cuts];
    }

    private function restore_tool(#[SensitiveParameter] object $o): string
    {
        return $this->held[$o->on]->restoreTool($o->text, secrets: $o->secrets ?? false, leaveNames: $o->leave_names ?? false);
    }

    private function fill(#[SensitiveParameter] object $o): void
    {
        for ($i = 0; $i < $o->chats; $i++) {
            $this->held[$o->on]->check("$i " . str_repeat('x', $o->letters));
        }
    }

    private function spoil(object $o): void
    {
        $messages = $this->held[$o->on]->messages();
        $messages[0]['content'] = 'spoilt'; // and nobody hears of it: PHP copies
        try {
            $this->held[$o->on]->found[] = ['names' => ['spoilt']];
        } catch (Error) {
        }
    }

    public function obey(#[SensitiveParameter] string $line): string
    {
        $o = json_decode($line);
        $order = $o->do;
        if (!in_array($order, ['begin', 'client', 'check', 'look', 'restore', 'restore_stream', 'restore_cuts', 'restore_tool', 'fill', 'spoil'], true)) {
            return json_encode(['nr' => $o->nr, 'unknown' => true]);
        }
        try {
            $reply = ['got' => $order === 'look' ? self::look($this->held[$o->on]) : $this->$order($o) ?? new stdClass()];
        } catch (Throwable $e) {
            $reply = ['error' => self::told($e)];
        }
        return json_encode(['nr' => $o->nr] + $reply, JSON_THROW_ON_ERROR);
    }
}

$driver = new Driver();
while (($line = fgets(STDIN)) !== false) {
    echo $driver->obey($line), "\n";
}
