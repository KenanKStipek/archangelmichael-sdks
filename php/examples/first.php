<?php

require 'vendor/autoload.php';
require __DIR__ . '/ask.php';

$am = new ArchangelMichael\Client(); // reads ARCHANGEL_API_KEY

$safe = $am->check('Write to jane@example.com: her bread is ready.');
// Your AI reads: Write to EMAIL_1: her bread is ready.
$answer = ask($safe->messages());
echo $safe->restore($answer), "\n";
