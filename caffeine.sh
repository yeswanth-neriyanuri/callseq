#!/bin/sh
# Usage: ./caffeine.sh Class.method [--depth N] [other CallSeq options]
# Run ./gradlew :caffeine:compileJava in the repository first, for its generated classes.
here=$(cd "$(dirname "$0")" && pwd)
repo=${CAFFEINE:-$HOME/GitHub/caffeine}
main=$repo/caffeine/src/main/java
gen=$repo/caffeine/build/generated/sources
jars=$(find "$HOME/.gradle/caches/modules-2" \( -name 'jspecify-*.jar' -o -name 'error_prone_annotations-*.jar' \) \
  ! -name '*-sources.jar' ! -name '*-javadoc.jar' | tr '\n' ':')
# Bookkeeping that hides the main flow; pass your own --exclude to replace it
noise='^(Node|InternalReference|StatsCounter|Ticker|LocalCache|LinkedDeque|AbstractLinkedDeque|Caffeine|NodeFactory)\.|\.(set|get|is|has|cas|require)[A-Z]|[tT]icker|refresh|drainStatus|statsCounter'
exec java "$here/CallSeq.java" --src "$main:$gen/node:$gen/local-cache" --cp "$jars" --exclude "$noise" "$@"
