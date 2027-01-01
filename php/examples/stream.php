<?php

require 'vendor/autoload.php';
require __DIR__ . '/ask.php';

$am = new ArchangelMichael\Client();

$safe = $am->check('Is jane@example.com right?');
foreach ($safe->restoreStream(askInPieces($safe->messages())) as $piece) {
    echo $piece;
    flush();
}
echo "\n";
