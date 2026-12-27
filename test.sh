#!/bin/sh
# Checks the diagram of test/Sample.java
cd "$(dirname "$0")" || exit 1
out=$(mktemp -d); trap 'rm -rf "$out"' EXIT
status=0
run() { java CallSeq.java --src test --out "$out/d.html" "$@" > "$out/log" 2>&1; }
has() { grep -qF -- "$1" "$out/d.html" "$out/log" || { echo "MISSING: $1"; status=1; }; }
hasnt() { ! grep -qF -- "$1" "$out/d.html" || { echo "UNEXPECTED: $1"; status=1; }; }

run Sample.entry
has 'alt flag &amp;&amp; size #lt; 3'
has ' as Circle'                      # only implementation is followed
has 'speak() [2 implementations]'
has 'loop i #lt; 2'
has '-)p'                             # task handed to an executor
has 'when the lambda is run'
has 'entry() [recursive]'
has 'helper() [shown above]'
has 'missing.call'                    # unresolved calls are reported
hasnt ': size()'                      # getter is hidden

run --impl Cat --depth 2 Sample.entry
has ' as Cat'
hasnt 'implementations]'
has 'helper() [more, raise --depth]'

[ $status = 0 ] && echo "ok"
exit $status
