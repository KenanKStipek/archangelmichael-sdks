<?php

// What only this language can get wrong. Everything else is in cases. Run: php test/own.php
declare(strict_types=1);

use ArchangelMichael\ArchangelException;
use ArchangelMichael\Client;

require __DIR__ . '/stand-in/vendor/autoload.php';

error_reporting(E_ALL);
set_error_handler(fn ($no, $text, $file, $line) => throw new ErrorException($text, 0, $no, $file, $line));

$service = proc_open([PHP_BINARY, __DIR__ . '/service.php'], [1 => ['pipe', 'w']], $pipes);
$url = 'http://' . trim(fgets($pipes[1]));
putenv("http_proxy=$url");
putenv("HTTPS_PROXY=$url");
$am = new Client(key: 'am_test_CANARY', url: $url);
$known = '{"values":{"EMAIL_1":"jane@example.com"},"state":""}';

function expect(mixed $wanted, mixed $got): void
{
    if ($got !== $wanted) {
        throw new Exception(substr(var_export($got, true), 0, 300) . ', not ' . substr(var_export($wanted, true), 0, 300));
    }
}

function expectError(string $code, string $field, callable $do): void
{
    try {
        $do();
    } catch (ArchangelException $e) {
        expect([$code, $field, null], [$e->getCode(), $e->field, $e->getPrevious()]);
        return;
    }
    throw new Exception("no error, but $code was due");
}

$tests = [
    'every function it calls is a part of each PHP, or of an extension that composer.json names' => function () {
        // In the public repository it stands at the top, where Composer looks for it.
        $at = is_file(__DIR__ . '/../composer.json') ? '/../composer.json' : '/../../composer.json';
        $asked = array_keys(json_decode(file_get_contents(__DIR__ . $at), true)['require']);
        $always = ['Core', 'standard', 'pcre', 'SPL', 'hash', 'date', 'Reflection', 'random'];
        $others = [];
        foreach (glob(__DIR__ . '/../src/*.php') as $file) {
            $tokens = array_values(array_filter(PhpToken::tokenize(file_get_contents($file)), fn ($t) => !$t->isIgnorable()));
            foreach ($tokens as $i => $token) {
                $isMethod = $i && $tokens[$i - 1]->is(['->', '?->', '::', 'function', 'new']);
                if (!$token->is([T_STRING, T_NAME_FULLY_QUALIFIED]) || $isMethod || !$tokens[$i + 1]?->is('(')) {
                    continue;
                }
                $extension = function_exists($token->text) ? (new ReflectionFunction($token->text))->getExtensionName() : false;
                if ($extension && !in_array($extension, $always, true) && !in_array("ext-$extension", $asked, true)) {
                    $others[] = "$token->text of $extension in " . basename($file) . ":$token->line";
                }
            }
        }
        expect([], $others);
    },
    'nothing is remembered: the same list goes out again, whole' => function () use ($am) {
        $chat = [['role' => 'user', 'content' => 'a'], ['role' => 'user', 'content' => 'b']];
        expect('b', $am->check($chat)->text());
        $safe = $am->check([...$chat, ['role' => 'user', 'content' => 'c']]);
        expect(['a', 'b', 'c'], array_column($safe->messages(), 'content'));
    },
    'a new client for each request uses the connection of the last one' => function () use ($am, $url) {
        $port = $am->check('a')->found[0]['start'];
        expect($port, (new Client(key: 'am_test_other', url: "$url/"))->check('b')->found[0]['start']);
    },
    "a fork doesn't use its parent's connection" => function () use ($am) {
        if (!function_exists('pcntl_fork')) {
            throw new Exception('this PHP has no pcntl, so nothing was tried');
        }
        $before = $am->check('before')->found[0]['start'];
        [$here, $there] = stream_socket_pair(STREAM_PF_UNIX, STREAM_SOCK_STREAM, 0);
        if (pcntl_fork() === 0) {
            fwrite($there, $am->check('in the child')->found[0]['start'] . "\n");
            posix_kill(getmypid(), SIGKILL); // without the end of this script
        }
        $child = (int) fgets($here);
        pcntl_wait($status);
        expect(true, $child > 0 && $child !== $before);
        expect($before, $am->check('after')->found[0]['start']);
    },
    'the proxy of the computer: not for the computer itself, and it learns nothing' => function () use ($pipes) {
        $out = new Client(key: 'am_test_CANARY', url: 'https://api.example.com');
        expectError('no_connection', '', fn () => $out->check('Hello'));
        $asked = fgets($pipes[1]);
        expect(true, str_starts_with($asked, '"CONNECT api.example.com:443') && !str_contains($asked, 'CANARY'));
    },
    "what isn't a message, or no known" => function () use ($am, $known) {
        expectError('invalid_request', 'messages', fn () => $am->check(['role' => 'user', 'content' => 'Hello']));
        expectError('invalid_request', 'messages', fn () => $am->check(5));
        expectError('invalid_request', 'messages[0]', fn () => $am->check(['Hello']));
        expectError('invalid_request', 'messages[0].0', fn () => $am->check([['user', 'Hello']]));
        foreach (['', '[]', '{}', 'null', "$known,", substr($known, 1)] as $wrong) {
            expectError('invalid_request', 'known', fn () => $am->check('Hello', $wrong));
        }
    },
    'the key from a file .env, which only fills $_ENV' => function () {
        expectError('no_key', '', fn () => new Client());
        $_ENV['ARCHANGEL_API_KEY'] = "am_test_CANARY\n";
        new Client();
    },
    'known goes through a session' => function () use ($am, $known) {
        $kept = unserialize(serialize(['known' => $am->check('Hello', $known)->known()]));
        expect('jane@example.com', $am->check('Hello', ...$kept)->restore('EMAIL_1'));
        expect('{"values":{},"state":""}', $am->check('Hello')->known()); // {} and not []
    },
    'a result in a session is an error, not a leak' => function () use ($am, $known) {
        try {
            serialize($am->check('Hello', $known));
        } catch (Exception $e) {
            expect(true, str_contains($e->getMessage(), 'not allowed'));
            return;
        }
        throw new Exception('it was written');
    },
    'long texts: a word, escapes in a string, a deep list' => function () use ($am, $known) {
        $safe = $am->check('Hello', $known);
        foreach (['1', '0'] as $jit) {
            ini_set('pcre.jit', $jit);
            $word = str_repeat('a', 5_000_000);
            expect("$word jane@example.com", $safe->restore("$word EMAIL_1"));
            $escapes = str_repeat('\\\\\\n', 1_000_000);
            expect("[\"$escapes\",\"jane@example.com\"]", $safe->restoreTool("[\"$escapes\",\"EMAIL_1\"]"));
            expect("{\"a\":\"$escapes\",\"b\":\"jane@example.com\"}", $safe->restore("{\"a\":\"$escapes\",\"b\":\"EMAIL_1\"}"));
        }
        $deep = fn (string $name) => str_repeat('[', 9_000) . "\"$name\"" . str_repeat(']', 9_000);
        expect($deep('jane@example.com'), $safe->restore($deep('EMAIL_1')));
    },
    // Processor time, not the clock. It was 5 s when each message went through all of `found`; 0.3 s is usual.
    'the cost of many places' => function () {
        $messages = $came = $found = [];
        for ($i = 0; $i < 1000; $i++) {
            $messages[] = ['role' => 'user', 'content' => str_repeat('a@b.example ', 60)];
            $came[] = (object) ['role' => 'user', 'content' => str_repeat('EMAIL_1 ', 60)];
            for ($n = 0; $n < 60; $n++) {
                $found[] = (object) ['message' => $i, 'start' => $n * 12, 'end' => $n * 12 + 11, 'text' => 'EMAIL_1'];
            }
        }
        $known = (object) ['values' => (object) ['EMAIL_1' => 'a@b.example']];
        $isTrue = new ReflectionMethod(ArchangelMichael\Service::class, 'isTrue');
        $start = getrusage()['ru_utime.tv_sec'];
        expect(true, $isTrue->invoke(null, (object) ['messages' => $came, 'found' => $found, 'known' => $known], $messages));
        expect(true, getrusage()['ru_utime.tv_sec'] - $start < 3);
    },
    'a stream that breaks' => function () use ($am, $known) {
        $pieces = (function () {
            yield 'Hi EMAIL_1, EMA';
            throw new LogicException('the AI is gone');
        })();
        $all = '';
        try {
            foreach ($am->check('Hello', $known)->restoreStream($pieces) as $piece) {
                $all .= $piece;
            }
        } catch (LogicException $e) {
            expect('Hi jane@example.com, ', $all);
            return;
        }
        throw new Exception('nobody heard of it');
    },
];

$failed = 0;
foreach ($tests as $name => $test) {
    try {
        $test();
        echo "ok      $name\n";
    } catch (Throwable $e) {
        $failed++;
        echo "FAILED  $name: {$e->getMessage()} (line {$e->getLine()})\n";
    }
}
proc_terminate($service);
exit($failed ? 1 : 0);
