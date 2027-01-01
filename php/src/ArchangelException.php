<?php

declare(strict_types=1);

namespace ArchangelMichael;

/** The one error. A text, a value or the key is never in it. getCode() is a word: `refused`, `timeout`, `rate_limited` … */
final class ArchangelException extends \RuntimeException
{
    /** @internal */
    public const TOO_MUCH = 'Cut the long text into several messages and check them in one list: this is too much at once';

    private const SAYS = [
        'unauthorized' => "The service doesn't know this key",
        'plan_required' => 'The account has no plan and no trial',
        'hosted_paused' => "The account's trial is used up, or its plan has ended",
        'scope_missing' => 'This key may not check texts: make one in the console that may',
        'known_too_large' => 'More names than one chat may have: leave that message out of the chat',
        'body_too_large' => self::TOO_MUCH,
        'too_many_messages' => self::TOO_MUCH,
        'text_too_long' => 'Take a live key: one for testing checks short texts only',
        'sdk_outdated' => 'This version of the SDK has a mistake: install the newest',
        'rate_limited' => 'Too many checks: wait, and try again',
        'http_error' => "This wasn't an answer of the service's",
    ];

    /**
     * @param int $status the HTTP status of the answer; 0 if there was none
     * @param string $id the id of the check, to name when you write to us; empty if there is none
     * @param string $field what it is about, as `messages[3].content`, numbered as in the list that you gave to this
     *     check; or empty
     */
    public function __construct(
        string $code,
        string $sentence,
        public readonly int $status = 0,
        public readonly string $id = '',
        public readonly string $field = '',
    ) {
        $about = array_filter([$code, $status ? "HTTP $status" : '', $id]);
        parent::__construct("$sentence (" . implode(', ', $about) . ')');
        $this->code = $code; // a word, as PDOException has one
    }

    /** @internal */
    public static function idOf(#[\SensitiveParameter] mixed $value): string
    {
        return self::matching($value, '/\A[A-Za-z0-9_-]{1,64}\z/');
    }

    /** The value, if all of it has this form. */
    private static function matching(#[\SensitiveParameter] mixed $value, string $form): string
    {
        return is_string($value) && preg_match($form, $value) ? $value : '';
    }

    /**
     * What the service said instead of a finished check. Its own words aren't passed on, since they could repeat the
     * text: only what has the form of a code, a place, a number or an id.
     *
     * @internal
     */
    public static function ofAnswer(int $status, #[\SensitiveParameter] mixed $said, #[\SensitiveParameter] string $idOfHeader, int $skipped): self
    {
        $code = self::matching($said->code ?? null, '/\A[a-z][a-z0-9_]{0,39}\z/') ?: 'http_error';
        $form = '/\A(messages|known)(\[[0-9]{1,6}\])?(\.[A-Za-z0-9_-]{1,40})?\z/';
        $field = self::matching($said->field ?? null, $form);
        // The program's list has the messages of the parts before this one too.
        $field = preg_replace_callback('/\d+(?=\])/', fn ($n) => $n[0] + $skipped, $field);
        $limit = is_int($said->limit ?? null) ? "at most $said->limit" : '';
        $sentence = implode(', ', array_filter([self::SAYS[$code] ?? 'The text was not checked', $field, $limit]));
        return new self($code, $sentence, $status, self::idOf($said->id ?? null) ?: self::idOf($idOfHeader), $field);
    }
}
