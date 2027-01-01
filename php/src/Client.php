<?php

declare(strict_types=1);

namespace ArchangelMichael;

final class Client
{
    // Nothing prints what is in one of these.
    private readonly \SensitiveParameterValue $service;

    /**
     * @param ?string $key else ARCHANGEL_API_KEY
     * @param ?string $url for tests, else ARCHANGEL_API_URL or our service
     */
    public function __construct(#[\SensitiveParameter] ?string $key = null, #[\SensitiveParameter] ?string $url = null)
    {
        // A file .env ends up in $_ENV, not always in getenv().
        $given = fn (string $name): string => (string) ($_ENV[$name] ?? $_SERVER[$name] ?? getenv($name));
        $key = trim($key ?? $given('ARCHANGEL_API_KEY'));
        if (!preg_match('/\A[!-~]+\z/', $key)) {
            throw new ArchangelException('no_key', 'Set ARCHANGEL_API_KEY to a key from the console');
        }
        $url ??= $given('ARCHANGEL_API_URL') ?: 'https://api.archangelmichael.app';
        $this->service = new \SensitiveParameterValue(new Service($url, $key));
    }

    /**
     * Checks a text that a person typed, or messages.
     *
     * @param string|list<array{role: string, content: string, name?: string, tool_call_id?: string, id?: string}> $messages
     * @param ?string $known for a chat that you keep: what known() gave after the last check. Then give only the
     *     messages that are new.
     */
    public function check(#[\SensitiveParameter] mixed $messages, #[\SensitiveParameter] ?string $known = null): Safe
    {
        return (new Chat($this->service->getValue(), $known))->check($messages);
    }
}
