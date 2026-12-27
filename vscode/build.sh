#!/bin/sh
# Builds callseq.vsix for this machine: the extension together with the Go tool that it runs
cd "$(dirname "$0")" || exit 1
set -e
(cd ../go && go build -trimpath -ldflags=-s -o ../vscode/bin/gocallseq .)
version=$(node -p 'require("./package.json").version')
rm -rf build && mkdir -p build/extension
cp -R package.json extension.js calls.js readers media bin build/extension/
cp ../LICENSE build/extension/LICENSE.txt
rm -rf build/extension/readers/__pycache__
cat > build/extension.vsixmanifest <<XML
<?xml version="1.0" encoding="utf-8"?>
<PackageManifest Version="2.0.0" xmlns="http://schemas.microsoft.com/developer/vsx-schema/2011">
  <Metadata>
    <Identity Language="en-US" Id="callseq" Version="$version" Publisher="yeshwanth"/>
    <DisplayName>Call Sequence</DisplayName>
    <Description>Draws a sequence diagram of everything a Go, Python or C function calls, to any depth</Description>
  </Metadata>
  <Installation><InstallationTarget Id="Microsoft.VisualStudio.Code"/></Installation>
  <Dependencies/>
  <Assets>
    <Asset Type="Microsoft.VisualStudio.Code.Manifest" Path="extension/package.json" Addressable="true"/>
  </Assets>
</PackageManifest>
XML
cat > 'build/[Content_Types].xml' <<XML
<?xml version="1.0" encoding="utf-8"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="json" ContentType="application/json"/>
  <Default Extension="js" ContentType="application/javascript"/>
  <Default Extension="py" ContentType="text/x-python"/>
  <Default Extension="txt" ContentType="text/plain"/>
  <Default Extension="css" ContentType="text/css"/>
  <Default Extension="vsixmanifest" ContentType="text/xml"/>
  <Override PartName="/extension/bin/gocallseq" ContentType="application/octet-stream"/>
</Types>
XML
(cd build && zip -qr callseq.vsix '[Content_Types].xml' extension.vsixmanifest extension)
echo "vscode/build/callseq.vsix"
