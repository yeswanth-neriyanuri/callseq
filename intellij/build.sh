#!/bin/sh
# Builds build/callseq.jar with the installed IntelliJ's own libraries and Java compiler.
set -e
cd "$(dirname "$0")"
idea=${IDEA:-/Applications/IntelliJ IDEA.app}
cp=$(find "$idea/Contents/lib" "$idea/Contents/plugins/java/lib" -name '*.jar' | tr '\n' ':')
rm -rf build && mkdir -p build/classes
"$idea/Contents/jbr/Contents/Home/bin/javac" -Xlint:deprecation,removal,unchecked -proc:none \
  -cp "$cp" -d build/classes src/callseq/*.java
cp -R resources/ build/classes/
(cd build/classes && zip -qr ../callseq.jar .)
echo "Built $(pwd)/build/callseq.jar"
