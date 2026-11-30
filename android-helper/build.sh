#!/bin/sh
# Builds dockside-a11y.jar (dex) into the plugin's resources. Needs the Android SDK
# (ANDROID_HOME, or ~/Library/Android/sdk) with build-tools and a platform.
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ANDROID_JAR="$(ls -d "$SDK"/platforms/android-*/android.jar | sort -V | tail -1)"
D8="$(ls "$SDK"/build-tools/*/d8 | sort -V | tail -1)"
OUT=build
rm -rf "$OUT" && mkdir -p "$OUT/classes"
javac --release 11 -cp "$ANDROID_JAR" -d "$OUT/classes" $(find src -name '*.java')
"$D8" --min-api 30 --lib "$ANDROID_JAR" --output "$OUT" $(find "$OUT/classes" -name '*.class')
DEST=../plugin/src/main/resources/android
mkdir -p "$DEST"
(cd "$OUT" && zip -q -X ../"$DEST"/dockside-a11y.jar classes.dex)
echo "Built $DEST/dockside-a11y.jar"
