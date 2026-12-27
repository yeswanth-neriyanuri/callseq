#!/bin/sh
# Installs the built extension into a VS Code with an empty profile, and runs test/index.js there
cd "$(dirname "$0")" || exit 1
set -e
./build.sh
profile=$(mktemp -d); trap 'rm -rf "$profile"' EXIT
code --user-data-dir "$profile/user" --extensions-dir "$profile/extensions" \
  --install-extension build/callseq.vsix
# VS Code only runs tests for an extension under development: this one has no code of its own
mkdir "$profile/host"
echo '{"name":"host","publisher":"test","version":"0.0.0","engines":{"vscode":"*"}}' > "$profile/host/package.json"
app=$(dirname "$(readlink -f "$(command -v code)")")/../../../MacOS
"$app"/* --user-data-dir "$profile/user" --extensions-dir "$profile/extensions" \
  --disable-workspace-trust --skip-welcome --skip-release-notes --disable-updates \
  --extensionDevelopmentPath="$profile/host" --extensionTestsPath="$PWD/test/index.js" \
  ../go/testdata/sample > "$profile/log" 2>&1 || { grep -v '^\[main' "$profile/log" | tail -30; exit 1; }
echo ok
