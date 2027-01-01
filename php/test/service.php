<?php

// A service for own.php: it gives every text back, and says in `found` which connection it came over.
$server = stream_socket_server('tcp://127.0.0.1:0');
echo stream_socket_get_name($server, false), "\n";
$open = $came = [];
while (true) {
    $ready = [$server, ...$open];
    $none = null;
    stream_select($ready, $none, $none, null);
    foreach ($ready as $socket) {
        if ($socket === $server) {
            $new = stream_socket_accept($server);
            $open[(int) $new] = $new;
            $came[(int) $new] = '';
            continue;
        }
        $nr = (int) $socket;
        $came[$nr] .= $piece = (string) fread($socket, 65536);
        if ($piece === '') {
            fclose($socket);
            unset($open[$nr], $came[$nr]);
            continue;
        }
        [$head, $body] = explode("\r\n\r\n", $came[$nr], 2) + [1 => ''];
        if (!str_starts_with($head, 'POST /v1/check ') && str_contains($came[$nr], "\r\n\r\n")) {
            echo json_encode($head), "\n"; // it was taken for a proxy
            fclose($socket);
            unset($open[$nr], $came[$nr]);
            continue;
        }
        if (!preg_match('/content-length: (\d+)/i', $head, $length) || strlen($body) < $length[1]) {
            continue;
        }
        $came[$nr] = '';
        $asked = json_decode($body);
        $port = (int) substr(strrchr(stream_socket_get_name($socket, true), ':'), 1);
        $answer = json_encode([
            'id' => 'chk_1',
            'ok' => true,
            'messages' => $asked->messages,
            'found' => [['message' => 0, 'start' => $port, 'end' => 0, 'names' => [], 'text' => null]],
            'attack' => false,
            'secrets' => [],
            'not_in_answers' => [],
            'not_in_tools' => [],
            'not_in_links' => [],
            'known' => $asked->known ?? ['values' => (object) [], 'state' => ''],
        ]);
        preg_match('/^check-nonce: (.*)$/im', $head, $nonce);
        fwrite($socket, "HTTP/1.1 200 OK\r\nCheck-Nonce: " . trim($nonce[1]) . "\r\nContent-Length: " . strlen($answer) . "\r\n\r\n$answer");
    }
}
