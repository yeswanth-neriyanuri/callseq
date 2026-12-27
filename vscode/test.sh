#!/bin/sh
# Installs the built extension into a VS Code with an empty profile, and runs test/index.js there
cd "$(dirname "$0")" || exit 1
set -e
./build.sh
profile=$(mktemp -d); trap 'rm -rf "$profile"' EXIT
# The languages' own extensions are borrowed from this user's VS Code
mkdir "$profile/extensions"
for name in ms-python.python ms-python.vscode-pylance ms-vscode.cpptools; do
  found=$(ls -d ~/.vscode/extensions/$name-[0-9]* 2>/dev/null | tail -1)
  [ -n "$found" ] || { echo "The test needs the $name extension"; exit 1; }
  ln -s "$found" "$profile/extensions/"
done
code --user-data-dir "$profile/user" --extensions-dir "$profile/extensions" \
  --install-extension build/callseq.vsix
# VS Code only runs tests for an extension under development: this one has no code of its own
mkdir "$profile/host"
echo '{"name":"host","publisher":"test","version":"0.0.0","engines":{"vscode":"*"}}' > "$profile/host/package.json"
app=$(dirname "$(readlink -f "$(command -v code)")")/../../../MacOS
"$app"/* --user-data-dir "$profile/user" --extensions-dir "$profile/extensions" \
  --disable-workspace-trust --skip-welcome --skip-release-notes --disable-updates \
  --extensionDevelopmentPath="$profile/host" --extensionTestsPath="$PWD/test/index.js" \
  "$PWD/test/all.code-workspace" > "$profile/log" 2>&1 || { grep -v '^\[main' "$profile/log" | tail -80; exit 1; }
echo ok
