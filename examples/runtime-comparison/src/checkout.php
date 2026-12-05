<?php
declare(strict_types=1);

namespace Checkout;

use Closure;
use PDO;

function run(PDO $database, int $quantity, Closure $trace): array
{
    if ($quantity <= 0) {
        return \Checkout\reject($trace);
    }

    $total = \Checkout\quote($quantity, $trace);
    $write = __NAMESPACE__ . '\\writeOrder';
    $write($database, $quantity, $total, $trace);
    return ['status' => 201, 'total' => $total];
}

function quote(int $quantity, Closure $trace): int
{
    $trace();
    return $quantity * 15;
}

function writeOrder(PDO $database, int $quantity, int $total, Closure $trace): void
{
    $trace();
    $statement = $database->prepare('INSERT INTO orders (quantity, total) VALUES (?, ?)');
    $statement->execute([$quantity, $total]);
}

function reject(Closure $trace): array
{
    $trace();
    return ['status' => 422, 'error' => 'quantity must be positive'];
}
