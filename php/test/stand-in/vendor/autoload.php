<?php

// What Composer writes into a project of yours. Here it does without Composer.
spl_autoload_register(function (string $class) {
    require dirname(__DIR__, 3) . '/src/' . substr($class, strlen('ArchangelMichael\\')) . '.php';
});
