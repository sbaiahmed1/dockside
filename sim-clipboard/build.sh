#!/bin/sh
# Builds dockside-sim-clipboard (a program for the iOS simulator, Apple silicon) into core's resources. Needs Xcode.
set -e
cd "$(dirname "$0")"
DEST=../core/src/main/resources/ios
mkdir -p "$DEST"
xcrun -sdk iphonesimulator clang -target arm64-apple-ios15.1-simulator -fobjc-arc -Os -Wall -Werror \
  -framework UIKit -framework Foundation -o "$DEST/dockside-sim-clipboard" main.m
strip -x "$DEST/dockside-sim-clipboard"
codesign --force --sign - "$DEST/dockside-sim-clipboard"
echo "Built $DEST/dockside-sim-clipboard"
