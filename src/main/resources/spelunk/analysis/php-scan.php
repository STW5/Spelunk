<?php
declare(strict_types=1);

final class PhpSource
{
    private array $tokens;
    private array $pairs = [];
    private array $symbols = [];
    private array $types = [];
    private array $diagnostics = [];
    private const NAME = [T_STRING, T_NAME_QUALIFIED, T_NAME_FULLY_QUALIFIED, T_NAME_RELATIVE];
    private const ALTERNATIVE_BLOCKS = [
        T_IF => T_ENDIF, T_FOR => T_ENDFOR, T_FOREACH => T_ENDFOREACH, T_WHILE => T_ENDWHILE,
        T_SWITCH => T_ENDSWITCH, T_DECLARE => T_ENDDECLARE,
    ];

    public function __construct(private string $file, private string $source)
    {
        $this->tokens = array_values(array_filter(
            PhpToken::tokenize($source, TOKEN_PARSE),
            static fn(PhpToken $token): bool => !$token->isIgnorable()
        ));
        $stack = [];
        foreach ($this->tokens as $i => $token) {
            if ($token->is(['(', '[', '{', T_ATTRIBUTE, T_CURLY_OPEN, T_DOLLAR_OPEN_CURLY_BRACES])) {
                $stack[] = $i;
            } elseif ($token->is([')', ']', '}']) && $stack !== []) {
                $this->pairs[array_pop($stack)] = $i;
            }
        }
    }

    public function analyze(): array
    {
        $calls = [];
        $this->scope(0, count($this->tokens), '', null, 'file', [], [], $calls);
        $newlines = preg_match_all('/\r\n|\r|\n/', $this->source);
        $terminated = str_ends_with($this->source, "\n") || str_ends_with($this->source, "\r");
        $this->add('php:file:' . $this->file, 1, max(1, $newlines + (int) !$terminated),
            0, strlen($this->source), $calls);
        return ['file' => $this->file, 'symbols' => $this->symbols, 'types' => $this->types,
            'diagnostics' => $this->diagnostics];
    }

    private function scope(int $first, int $end, string $namespace, ?string $class, string $scope,
                           array $functions, array $classes, array &$calls, array $receivers = []): void
    {
        for ($i = $first; $i < $end; $i++) {
            $token = $this->tokens[$i];
            if ($token->is(T_ATTRIBUTE)) {
                $i = $this->pairs[$i] ?? $i;
                continue;
            }
            if ($this->startsAlternativeBlock($i)) {
                $this->uncertain($calls, $token->line, 'alternative control syntax requires runtime context');
                $i = $this->endAlternativeBlock($i, $end);
                continue;
            }
            if ($scope === 'file' && $token->is(T_NAMESPACE)) {
                $name = $this->tokens[$i + 1];
                $bracket = $i + ($name->is('{') ? 1 : 2);
                if ($this->tokens[$bracket]->is('{')) {
                    $last = $this->pairs[$bracket];
                    $this->scope($bracket + 1, $last, $name->is('{') ? '' : $name->text,
                        null, 'file', [], [], $calls);
                    $i = $last;
                } else {
                    $namespace = $name->text;
                    $functions = $classes = [];
                    $i = $bracket;
                }
                continue;
            }
            if ($scope === 'file' && $token->is(T_USE)) {
                $i = $this->imports($i, $functions, $classes);
                continue;
            }
            if ($token->is([T_CLASS, T_INTERFACE, T_TRAIT, T_ENUM])
                    && !($this->tokens[$i - 1] ?? $token)->is(T_DOUBLE_COLON)) {
                $body = $this->bodyAfter($i + 1, $end);
                if ($body !== null) {
                    $name = $this->tokens[$i + 1];
                    $last = $this->pairs[$body];
                    if ($name->is(T_STRING)) {
                        $this->types[] = [
                            'id' => strtolower($this->qualify($namespace, $name->text)),
                            'concrete' => $scope === 'file' && $token->is(T_CLASS) && !$this->isAbstractClass($i),
                        ];
                    }
                    if ($scope === 'file' && $name->is(T_STRING) && $token->is([T_CLASS, T_ENUM])) {
                        $className = $this->qualify($namespace, $name->text);
                        $ignored = [];
                        $this->scope($body + 1, $last, $namespace, $className, 'class', $functions, $classes, $ignored);
                    } else {
                        $this->uncertain($calls, $token->line, 'type declaration depends on scope, inheritance or traits');
                    }
                    $i = $last;
                }
                continue;
            }
            if ($token->is(T_FUNCTION)) {
                $nameIndex = $i + 1;
                if (($this->tokens[$nameIndex]->text ?? '') === '&') {
                    $nameIndex++;
                }
                $name = $this->tokens[$nameIndex];
                $body = $this->bodyAfter($nameIndex, $end);
                if ($body !== null) {
                    $last = $this->pairs[$body];
                    if (in_array($scope, ['file', 'class'], true) && $name->is(T_STRING)) {
                        $id = $class === null ? $this->qualify($namespace, $name->text) : $class . '::' . $name->text;
                        $nestedCalls = [];
                        $locals = $this->localReceivers($nameIndex + 1, $body, $last, $namespace, $functions, $classes);
                        $this->scope($body + 1, $last, $namespace, $class, 'callable', $functions, $classes,
                            $nestedCalls, $locals);
                        $closing = $this->tokens[$last];
                        $start = $i;
                        $static = false;
                        $public = $class !== null;
                        while (($modifier = $this->tokens[$start - 1] ?? null)?->is([
                            T_STATIC, T_PUBLIC, T_PROTECTED, T_PRIVATE, T_FINAL, T_ABSTRACT
                        ])) {
                            $static = $static || $modifier->is(T_STATIC);
                            $public = $public && !$modifier->is([T_PRIVATE, T_PROTECTED]);
                            $start--;
                        }
                        $firstToken = $this->tokens[$start];
                        $this->add('php:' . strtolower($id), $firstToken->line, $closing->line,
                            $firstToken->pos, $closing->pos + 1, $nestedCalls, $static, $public);
                    } else {
                        $this->uncertain($calls, $token->line, 'closure or conditional function has runtime activation');
                    }
                    $i = $last;
                } else {
                    $i = $nameIndex;
                }
                continue;
            }
            if ($token->is(T_FN)) {
                $this->uncertain($calls, $token->line, 'arrow function body has runtime activation');
                for ($i++; $i < $end; $i++) {
                    if ($this->tokens[$i]->is([',', ';', ')', ']', '}'])) {
                        $i--;
                        break;
                    }
                    $i = $this->pairs[$i] ?? $i;
                }
                continue;
            }
            if ($token->is('{') && isset($this->pairs[$i])) {
                $last = $this->pairs[$i];
                if ($scope === 'class') {
                    $this->diagnostics[] = ['line' => $token->line, 'code' => 'UNSUPPORTED_CLASS_BODY',
                        'detail' => 'class property hooks or trait adaptations require runtime context'];
                } else {
                    $this->scope($i + 1, $last, $namespace, $class, 'block', $functions, $classes, $calls, $receivers);
                }
                $i = $last;
                continue;
            }
            if ($scope !== 'class') {
                $this->scanCall($i, $namespace, $class, $functions, $classes, $calls, $receivers);
            }
        }
    }

    private function isAbstractClass(int $index): bool
    {
        for ($i = $index - 1; $i >= 0 && $this->tokens[$i]->is([T_FINAL, T_READONLY, T_ABSTRACT]); $i--) {
            if ($this->tokens[$i]->is(T_ABSTRACT)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Recognize a prefix of unconditional allocations. A tracked variable is otherwise used
     * only as a direct receiver, so PHP references and assignments cannot replace its object.
     */
    private function localReceivers(int $signature, int $body, int $end, string $namespace,
                                    array $functions, array $classes): array
    {
        $locals = [];
        $first = $body + 1;
        for ($i = $first; $i + 4 < $end; $i = $after + 1) {
            $variable = $this->tokens[$i];
            $name = $this->tokens[$i + 3];
            if (!$variable->is(T_VARIABLE) || !$this->tokens[$i + 1]->is('=')
                    || !$this->tokens[$i + 2]->is(T_NEW) || !$name->is(self::NAME)
                    || in_array(strtolower($name->text), ['self', 'static', 'parent'], true)) {
                break;
            }
            $after = $i + 4;
            if ($this->tokens[$after]->is('(')) {
                $after = ($this->pairs[$after] ?? $end) + 1;
            }
            if ($after >= $end || !$this->tokens[$after]->is(';')) {
                break;
            }
            $type = $this->resolve($name, $namespace, $classes);
            if ($type !== null && !in_array($variable->text, [
                '$this', '$GLOBALS', '$_GET', '$_POST', '$_SERVER', '$_COOKIE', '$_FILES', '$_ENV', '$_REQUEST', '$_SESSION'
            ], true)) {
                $locals[$variable->text] = ['type' => strtolower($type), 'allocation' => $i, 'readyAfter' => $after];
            }
        }
        for ($i = $signature; $i < $end && $locals !== []; $i++) {
            $token = $this->tokens[$i];
            if ($i >= $first && $this->canReplaceLocals($i, $namespace, $functions, $classes)) {
                return [];
            }
            if (!$token->is(T_VARIABLE) || !isset($locals[$token->text])) {
                continue;
            }
            $local = $locals[$token->text];
            if ($i === $local['allocation']) {
                continue;
            }
            if ($i <= $local['readyAfter'] || !$this->tokens[$i + 1]->is([T_OBJECT_OPERATOR, T_NULLSAFE_OBJECT_OPERATOR])
                    || !($this->tokens[$i + 2] ?? null)?->is(T_STRING)
                    || !($this->tokens[$i + 3] ?? null)?->is('(') || $this->hasComplexReceiver($i)) {
                unset($locals[$token->text]);
            }
        }
        return $locals;
    }

    private function canReplaceLocals(int $i, string $namespace, array $functions, array $classes): bool
    {
        $token = $this->tokens[$i];
        if ($token->is([T_INCLUDE, T_INCLUDE_ONCE, T_REQUIRE, T_REQUIRE_ONCE, T_EVAL, T_GOTO,
            T_GLOBAL, '$', T_DOLLAR_OPEN_CURLY_BRACES])) {
            return true;
        }
        if (!$token->is(self::NAME) || !($this->tokens[$i + 1] ?? null)?->is('(')) {
            return false;
        }
        $resolved = $this->resolve($token, $namespace, $token->is(T_NAME_QUALIFIED) ? $classes : $functions);
        return strtolower($resolved ?? '') === 'extract'
            || ($token->is(T_STRING) && strtolower($token->text) === 'extract');
    }

    private function hasComplexReceiver(int $index): bool
    {
        return ($this->tokens[$index - 1] ?? null)?->is([
            T_OBJECT_OPERATOR, T_NULLSAFE_OBJECT_OPERATOR, T_DOUBLE_COLON, '$'
        ]) ?? false;
    }

    private function startsAlternativeBlock(int $i): bool
    {
        if (!isset(self::ALTERNATIVE_BLOCKS[$this->tokens[$i]->id])) {
            return false;
        }
        $conditionEnd = $this->pairs[$i + 1] ?? null;
        return ($this->tokens[$i + 1] ?? null)?->is('(') && $conditionEnd !== null
            && ($this->tokens[$conditionEnd + 1] ?? null)?->is(':');
    }

    private function endAlternativeBlock(int $i, int $end): int
    {
        $closers = [self::ALTERNATIVE_BLOCKS[$this->tokens[$i]->id]];
        for ($i++; $i < $end; $i++) {
            $token = $this->tokens[$i];
            if ($this->startsAlternativeBlock($i)) {
                $closers[] = self::ALTERNATIVE_BLOCKS[$token->id];
            } elseif ($token->id === end($closers)) {
                array_pop($closers);
                if ($closers === []) {
                    return $i;
                }
            }
        }
        return $end - 1;
    }

    private function imports(int $index, array &$functions, array &$classes): int
    {
        $text = '';
        for ($i = $index + 1; !$this->tokens[$i]->is(';'); $i++) {
            $t = $this->tokens[$i];
            $text .= $t->is([T_FUNCTION, T_CONST, T_AS]) ? ' ' . $t->text . ' ' : $t->text;
        }
        $text = trim($text);
        if (str_starts_with($text, 'const ')) {
            return $i;
        }
        $importFunction = str_starts_with($text, 'function ');
        $names = $importFunction ? substr($text, 9) : $text;
        if (str_contains($names, '{')) {
            $this->diagnostics[] = ['line' => $this->tokens[$index]->line, 'code' => 'UNSUPPORTED_IMPORT',
                'detail' => 'group imports can affect name resolution'];
            $functions['*'] = $classes['*'] = true;
            return $i;
        }
        foreach (explode(',', $names) as $name) {
            $parts = preg_split('/\s+as\s+/i', trim($name), 2);
            $target = ltrim(trim($parts[0]), '\\');
            $segments = explode('\\', $target);
            $alias = strtolower(trim($parts[1] ?? end($segments)));
            if ($importFunction) {
                $functions[$alias] = $target;
            } else {
                $classes[$alias] = $target;
            }
        }
        return $i;
    }

    private function scanCall(int $i, string $namespace, ?string $class, array $functions,
                              array $classes, array &$calls, array $receivers): void
    {
        $token = $this->tokens[$i];
        $before = $this->tokens[$i - 1] ?? null;
        $next = $this->tokens[$i + 1] ?? null;
        if ($token->is([T_REQUIRE, T_REQUIRE_ONCE, T_INCLUDE, T_INCLUDE_ONCE])) {
            $start = $i + ($next?->is('(') ? 2 : 1);
            $literal = $this->tokens[$start + 2] ?? null;
            $after = $this->tokens[$start + 3] ?? null;
            $terminator = $next?->is('(') ? ($this->tokens[$start + 4] ?? null) : $after;
            if (($this->tokens[$start] ?? null)?->is(T_DIR)
                    && ($this->tokens[$start + 1] ?? null)?->is('.')
                    && $literal?->is(T_CONSTANT_ENCAPSED_STRING)
                    && (!$next?->is('(') || $after?->is(')'))
                    && ($terminator === null || $terminator->is([';', ')']))
                    && preg_match("~^['\"](/[a-zA-Z0-9_./-]+)['\"]$~D", $literal->text, $match)) {
                $parts = dirname($this->file) === '.' ? [] : explode('/', dirname($this->file));
                foreach (explode('/', substr($match[1], 1)) as $part) {
                    if ($part === '..') {
                        if ($parts === []) {
                            $this->uncertain($calls, $token->line, 'include refers outside scanned root');
                            return;
                        }
                        array_pop($parts);
                    } elseif ($part !== '.' && $part !== '') {
                        $parts[] = $part;
                    }
                }
                $this->site($calls, $token->line, ['php:file:' . implode('/', $parts)]);
            } else {
                $this->uncertain($calls, $token->line, 'include path depends on runtime context');
            }
            return;
        }
        if ($token->is([T_NEW, T_EVAL])) {
            $this->uncertain($calls, $token->line, $token->is(T_NEW) ? 'constructor dispatch requires type context' : 'eval body is runtime code');
            return;
        }
        if (!$next?->is('(') || !$token->is([T_STRING, T_VARIABLE, T_NAME_QUALIFIED, T_NAME_FULLY_QUALIFIED, T_NAME_RELATIVE])) {
            return;
        }
        if ($before?->is([T_NEW, T_FUNCTION])) {
            return;
        }
        if (($this->tokens[$i + 2] ?? null)?->is(T_ELLIPSIS)
                && ($this->tokens[$i + 3] ?? null)?->is(')')) {
            $this->uncertain($calls, $token->line, 'first-class callable reference');
            return;
        }
        if ($before?->is([T_OBJECT_OPERATOR, T_NULLSAFE_OBJECT_OPERATOR])) {
            $receiver = $this->tokens[$i - 2] ?? null;
            $local = $receiver?->is(T_VARIABLE) ? ($receivers[$receiver->text] ?? null) : null;
            if ($token->is(T_STRING) && $local !== null && !$this->hasComplexReceiver($i - 2)) {
                $this->site($calls, $token->line, ['php:' . $local['type'] . '::' . strtolower($token->text)],
                    '', false, $local['type']);
                return;
            }
            $this->uncertain($calls, $token->line, 'receiver type is not confirmed for ' . $token->text);
            return;
        }
        if ($token->is(T_VARIABLE)) {
            $this->uncertain($calls, $token->line, 'call target depends on a runtime value');
            return;
        }
        if ($before?->is(T_DOUBLE_COLON)) {
            $receiver = $this->tokens[$i - 2] ?? null;
            if (!$receiver?->is([T_STRING, T_NAME_QUALIFIED, T_NAME_FULLY_QUALIFIED, T_NAME_RELATIVE])
                    || in_array(strtolower($receiver->text), ['static', 'parent'], true)) {
                $this->uncertain($calls, $token->line, 'static receiver depends on runtime type or inheritance');
                return;
            }
            $owner = strtolower($receiver->text) === 'self' ? $class : $this->resolve($receiver, $namespace, $classes);
            if ($owner === null) {
                $this->uncertain($calls, $token->line, 'static receiver could not be resolved');
                return;
            }
            $this->site($calls, $token->line, ['php:' . strtolower($owner . '::' . $token->text)], '', true);
            return;
        }
        if (in_array(strtolower(ltrim($token->text, '\\')), ['call_user_func', 'call_user_func_array', 'forward_static_call', 'forward_static_call_array'], true)) {
            $this->uncertain($calls, $token->line, 'callable is passed at runtime');
            return;
        }
        $name = $this->resolve($token, $namespace, $token->is(T_NAME_QUALIFIED) ? $classes : $functions);
        if ($name === null) {
            $this->uncertain($calls, $token->line, 'function import could not be resolved');
            return;
        }
        $candidates = ['php:' . strtolower($name)];
        if ($namespace !== '' && $token->is(T_STRING) && !isset($functions[strtolower($token->text)])) {
            $candidates[] = 'php:' . strtolower($token->text);
        }
        $this->site($calls, $token->line, $candidates);
    }

    private function resolve(PhpToken $token, string $namespace, array $imports): ?string
    {
        if ($token->is(T_NAME_FULLY_QUALIFIED)) {
            return substr($token->text, 1);
        }
        if ($token->is(T_NAME_RELATIVE)) {
            return $this->qualify($namespace, substr($token->text, strlen('namespace\\')));
        }
        if (isset($imports['*'])) {
            return null;
        }
        $parts = explode('\\', $token->text, 2);
        $alias = strtolower($parts[0]);
        if (isset($imports[$alias])) {
            return $imports[$alias] . (isset($parts[1]) ? '\\' . $parts[1] : '');
        }
        return $this->qualify($namespace, $token->text);
    }

    private function qualify(string $namespace, string $name): string
    {
        return $namespace === '' ? $name : $namespace . '\\' . $name;
    }

    private function bodyAfter(int $first, int $end): ?int
    {
        for ($i = $first; $i < $end; $i++) {
            if ($this->tokens[$i]->is(';')) {
                return null;
            }
            if ($this->tokens[$i]->is('{')) {
                return isset($this->pairs[$i]) ? $i : null;
            }
            $i = $this->pairs[$i] ?? $i;
        }
        return null;
    }

    private function add(string $id, int $line, int $lastLine, int $startOffset, int $endOffset, array $calls,
                         bool $staticMethod = false, bool $publicMethod = false): void
    {
        $this->symbols[] = compact('id', 'line', 'lastLine', 'startOffset', 'endOffset', 'calls',
            'staticMethod', 'publicMethod');
    }

    private function site(array &$calls, int $line, array $candidates, string $uncertainty = '',
                          bool $requiresStatic = false, ?string $receiverType = null): void
    {
        $calls[] = compact('line', 'candidates', 'uncertainty', 'requiresStatic', 'receiverType');
    }

    private function uncertain(array &$calls, int $line, string $reason): void
    {
        $this->site($calls, $line, [], $reason);
    }
}

if (PHP_VERSION_ID < 80100 || !class_exists(PhpToken::class, false)) {
    exit(2);
}

$totalBytes = 0;
while (($json = fgets(STDIN)) !== false) {
    $input = json_decode($json, true, flags: JSON_THROW_ON_ERROR);
    $file = $input['file'];
    try {
        $result = (new PhpSource($file, $input['source']))->analyze();
    } catch (ParseError $error) {
        $result = ['file' => $file, 'symbols' => [], 'types' => [], 'diagnostics' => [
            ['line' => $error->getLine(), 'code' => 'PARSE_ERROR', 'detail' => 'PHP syntax was rejected by the tokenizer']
        ]];
    }
    $line = json_encode($result, JSON_THROW_ON_ERROR | JSON_INVALID_UTF8_SUBSTITUTE) . PHP_EOL;
    $totalBytes += strlen($line);
    if ($totalBytes > 64 * 1024 * 1024) {
        exit(3);
    }
    echo $line;
}
