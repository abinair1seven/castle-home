#!/bin/sh
# Builds Castle Home (app.tvhome.hogwarts) from src/ into "Castle Home.apk" next to this script.
#   src/AndroidManifest.xml, src/res   resources (aapt2)
#   src/java                           the TV app (javac + d8)
#   src/www                            the castle page and its pictures (copied into assets/www)
# Signed with signing.jks; its password is in the login Keychain (service castle-home-signing, account signing.jks).
# Install over the current copy:  adb -s <tv>:5555 install -r "Castle Home.apk"
# Needs: Android SDK (platform 34, build-tools 34, cmdline-tools) and Android Studio's bundled Java.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
export JAVA_HOME=${JAVA_HOME:-"/Applications/Android Studio.app/Contents/jbr/Contents/Home"}
export PATH="$JAVA_HOME/bin:$PATH"
T=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-34/android.jar
D8=$(ls "$SDK"/cmdline-tools/*/bin/d8 | head -1)   # build-tools 34's d8 crashes on this app's anonymous classes
W=$(mktemp -d /tmp/castle-build.XXXX)
trap 'rm -rf "$W"' EXIT

"$T/aapt2" compile --dir "$HERE/src/res" -o "$W/res.zip"
mkdir "$W/gen" "$W/classes" "$W/dex"
"$T/aapt2" link -o "$W/app.apk" -I "$AJ" --manifest "$HERE/src/AndroidManifest.xml" \
  --min-sdk-version 24 --target-sdk-version 34 --version-code 10 --version-name 1.9 --java "$W/gen" "$W/res.zip"

javac --release 8 -Xlint:-options -cp "$AJ" -d "$W/classes" "$HERE"/src/java/app/tvhome/hogwarts/*.java "$W"/gen/app/tvhome/hogwarts/R.java
jar cf "$W/classes.jar" -C "$W/classes" .
"$D8" --release --min-api 24 --lib "$AJ" --output "$W/dex" "$W/classes.jar"

mkdir -p "$W/pack/assets"
cp -R "$HERE/src/www" "$W/pack/assets/www"
cp "$W/dex/classes.dex" "$W/pack/"
(cd "$W/pack" && zip -q -r -0 "$W/app.apk" assets -x '*.DS_Store' && zip -q "$W/app.apk" classes.dex)
"$T/zipalign" -f -p 4 "$W/app.apk" "$W/aligned.apk"

CASTLE_KS_PASS=$(security find-generic-password -s castle-home-signing -a signing.jks -w)
export CASTLE_KS_PASS
"$T/apksigner" sign --ks "$HERE/signing.jks" --ks-key-alias castle --ks-pass env:CASTLE_KS_PASS --key-pass env:CASTLE_KS_PASS \
  --v4-signing-enabled false --out "$HERE/Castle Home.apk" "$W/aligned.apk"
unset CASTLE_KS_PASS
"$T/apksigner" verify "$HERE/Castle Home.apk"
echo "Built $HERE/Castle Home.apk"
