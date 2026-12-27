#!/usr/bin/env bash
# Android reads targetPackage with system resources. An app resource ID cannot identify the target.
set -euo pipefail
apk=$1
package=$2
aapt2="$ANDROID_HOME/build-tools/37.0.0/aapt2"
xml=$("$aapt2" dump resources "$apk" | awk '$3 == "xml/shortcuts" { getline; print $3 }')
"$aapt2" dump xmltree --file "$xml" "$apk" | grep 'android:targetPackage(' | grep -F "=\"$package\""
