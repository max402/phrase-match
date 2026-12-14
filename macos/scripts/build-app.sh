#!/usr/bin/env bash
# Assemble macos/.build/PhraseMatch.app from the SwiftPM executable.
# Repeatable: the bundle is rebuilt from scratch on every run.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MACOS_DIR="$(dirname "$SCRIPT_DIR")"

APP_NAME="PhraseMatch"
PRODUCT_NAME="PhraseMatchApp"
BUNDLE_PATH="$MACOS_DIR/.build/$APP_NAME.app"

swift build --package-path "$MACOS_DIR" --configuration release --product "$PRODUCT_NAME"
BIN_DIR="$(swift build --package-path "$MACOS_DIR" --configuration release --show-bin-path)"

rm -rf "$BUNDLE_PATH"
mkdir -p "$BUNDLE_PATH/Contents/MacOS" "$BUNDLE_PATH/Contents/Resources"
cp "$MACOS_DIR/Info.plist" "$BUNDLE_PATH/Contents/Info.plist"
cp "$BIN_DIR/$PRODUCT_NAME" "$BUNDLE_PATH/Contents/MacOS/$PRODUCT_NAME"
chmod +x "$BUNDLE_PATH/Contents/MacOS/$PRODUCT_NAME"

# Ad-hoc sign so the locally built bundle is accepted on Apple Silicon.
codesign --force --sign - "$BUNDLE_PATH"

plutil -lint "$BUNDLE_PATH/Contents/Info.plist"
echo "Built $BUNDLE_PATH"