<?php
require __DIR__ . '/pricing.inc';

$quantity = (int) ($argv[1] ?? 0);
echo \Legacy\quote($quantity), PHP_EOL;
