#!/bin/sh
# Tests the native frame assembly on the host. Android's kernel has too small an address space for the
# address checker, so there (and only there) it runs with the undefined-behaviour checker alone.
set -e
cd "$(dirname "$0")"; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
J=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")/include
build() { clang -g -O1 -fsanitize="$1" -fno-sanitize-recover=all -Wall -I"$J" -I"$J/linux" -o "$T/$2" native-test.c -lpthread; }
build address,undefined a & build undefined,bounds u & wait
echo 'int main(void){return 0;}' > "$T/e.c"; clang -fsanitize=address -o "$T/e" "$T/e.c"
if "$T/e" 2>/dev/null; then "$T/a"; else echo "no address checker here"; "$T/u"; fi
