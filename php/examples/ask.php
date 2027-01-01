<?php

// Your AI goes here. This one is anything that speaks OpenAI's format, at AI_URL.

function send(array $body)
{
    $context = stream_context_create(['http' => [
        'method' => 'POST',
        'header' => 'Content-Type: application/json',
        'content' => json_encode(['model' => 'made-up', ...$body]),
    ]]);
    $url = getenv('AI_URL') . '/v1/chat/completions';
    $answer = fopen($url, 'r', context: $context);
    return $answer ?: throw new RuntimeException('The AI gave no answer');
}

function askForReply(array $messages): array
{
    $answer = stream_get_contents(send(['messages' => $messages]));
    return json_decode($answer, true)['choices'][0]['message'];
}

function ask(array $messages): string
{
    return askForReply($messages)['content'];
}

/** The answer in pieces, as the AI writes them. */
function askInPieces(array $messages): Generator
{
    $answer = send(['messages' => $messages, 'stream' => true]);
    while (($line = fgets($answer)) !== false) {
        if (str_starts_with($line, 'data: {')) {
            $choice = json_decode(substr($line, 6), true)['choices'][0];
            yield $choice['delta']['content'] ?? '';
        }
    }
}
