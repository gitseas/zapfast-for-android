#!/usr/bin/env bash
# Builds the release APK, with the activity's Java dexed into it.
#
# cargo-apk writes the manifest and the native library but packages no Java,
# so the activity here needs this one extra step. Set ANDROID_HOME and
# JAVA_HOME. Builds use ~/.android/zapfast-release.keystore when it exists,
# with its password in ~/.android/zapfast-release-password.txt; without one
# they fall back to the local debug key.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
: "${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}"
: "${JAVA_HOME:?set JAVA_HOME to a JDK}"
build_tools=$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
platform=$(find "$ANDROID_HOME/platforms" -mindepth 1 -maxdepth 1 -type d -name 'android-*' | sort -V | tail -1)
work="$here/../target/android-java"
rm -rf "$work"
mkdir -p "$work/classes"

find "$here/java" -name '*.java' -print0 |
    xargs -0 "$JAVA_HOME/bin/javac" --release 8 \
        -classpath "$platform/android.jar" -d "$work/classes"
find "$work/classes" -name '*.class' -print0 |
    xargs -0 "$build_tools/d8" --lib "$platform/android.jar" --min-api 26 --output "$work"

# Publishable builds use the release key. A checkout without one, such as a
# contributor's, still gets a locally installable debug-signed APK.
key="${CARGO_APK_RELEASE_KEYSTORE:-$HOME/.android/zapfast-release.keystore}"
password="${CARGO_APK_RELEASE_KEYSTORE_PASSWORD:-}"
if [[ -f "$key" ]]; then
    if [[ -z "$password" ]]; then
        password=$(cat "$HOME/.android/zapfast-release-password.txt")
    fi
elif [[ -z "${CARGO_APK_RELEASE_KEYSTORE:-}" ]]; then
    key="$HOME/.android/debug.keystore"
    password="${password:-android}"
fi
export CARGO_APK_RELEASE_KEYSTORE="$key"
export CARGO_APK_RELEASE_KEYSTORE_PASSWORD="$password"
(cd "$here" && cargo apk build --release --lib)

apk="$here/../target/release/apk/zapfast-android.apk"
cp "$apk" "$work/unsigned.apk"
(cd "$work" && python3 -c '
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "a", zipfile.ZIP_STORED) as apk:
    apk.write("classes.dex", "classes.dex")
' unsigned.apk)
"$build_tools/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
"$build_tools/apksigner" sign \
    --ks "$CARGO_APK_RELEASE_KEYSTORE" \
    --ks-pass "pass:$CARGO_APK_RELEASE_KEYSTORE_PASSWORD" \
    --out "$apk" "$work/aligned.apk"
"$build_tools/apksigner" verify "$apk"
echo "Built $apk"
