<?php
namespace Legacy;

function quote(int $quantity): int
{
    if ($quantity <= 0) {
        return -1;
    }
    return \Legacy\total($quantity);
}

function total(int $quantity): int
{
    $unitPrice = 15;
    return $quantity * $unitPrice;
}
