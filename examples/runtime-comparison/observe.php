<?php
declare(strict_types=1);

$scanId = $argv[1] ?? '';
if (PHP_SAPI !== 'cli' || $scanId === '' || count($argv) !== 2) {
    fwrite(STDERR, "Usage: php examples/runtime-comparison/observe.php <scan-id>\n");
    exit(2);
}

$source = __DIR__ . '/src/checkout.php';
require $source;

$cases = [];
foreach (['accepted-order' => 2, 'invalid-quantity' => 0] as $id => $quantity) {
    $database = new PDO('sqlite::memory:');
    $database->setAttribute(PDO::ATTR_ERRMODE, PDO::ERRMODE_EXCEPTION);
    $database->exec('CREATE TABLE orders (quantity INTEGER NOT NULL, total INTEGER NOT NULL)');
    $before = (int) $database->query('SELECT COUNT(*) FROM orders')->fetchColumn();

    $calls = [];
    $trace = static function () use (&$calls): void {
        $frames = debug_backtrace(DEBUG_BACKTRACE_IGNORE_ARGS, 3);
        $calls[] = [
            'caller' => 'php:' . strtolower($frames[2]['function']),
            'callee' => 'php:' . strtolower($frames[1]['function']),
        ];
    };
    $response = \Checkout\run($database, $quantity, $trace);

    $after = (int) $database->query('SELECT COUNT(*) FROM orders')->fetchColumn();
    $databaseChanges = $after > $before
        ? [['table' => 'orders', 'operation' => 'insert', 'rows' => $after - $before]]
        : [];
    $cases[] = compact('id', 'calls', 'response', 'databaseChanges');
}

echo json_encode([
    'scanId' => $scanId,
    'handler' => 'php:checkout\\run',
    'suite' => 'checkout-runtime-demo',
    'sourceRevision' => 'sha256:' . hash_file('sha256', $source),
    'cases' => $cases,
], JSON_THROW_ON_ERROR | JSON_PRETTY_PRINT), PHP_EOL;
