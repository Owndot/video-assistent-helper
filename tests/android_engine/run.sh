#!/usr/bin/env bash
# Gerätetest der Netzschicht des Systems (EngineHttp, android.net.http.HttpEngine) auf einem Emulator ab Android 14.
# Baut ohne Gradle eine kleine eigene Test-APK (de.evp.helfer.enginetest; Wegwerf-Schlüssel, nur lokaler HTTPS-Server im
# selben Prozess), installiert sie, führt sie aus und entfernt sie wieder. Die App selbst wird weder gebaut noch berührt.
# Aufruf: tests/android_engine/run.sh CACHE_DIR [--build-only APK]   (CACHE_DIR wie tests/java/net/run.sh; ANDROID_HOME nötig)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "$HERE/../.." && pwd)"; CACHE="${1:?CACHE_DIR}"
BT="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"; PLATFORM="$(ls -d "$ANDROID_HOME"/platforms/android-* | sort -V | tail -1)/android.jar"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/c" "$WORK/raw/raw" "$WORK/assets" "$WORK/dex"
key() { keytool -genkeypair -storetype PKCS12 -keystore "$1" -storepass throwaway -keypass throwaway -alias "$2" -keyalg EC -groupname secp256r1 -validity 2 -dname "CN=localhost" -ext "SAN=dns:localhost" > /dev/null 2>&1; }
key "$WORK/assets/server.p12" server; key "$WORK/assets/other.p12" server
keytool -exportcert -rfc -keystore "$WORK/assets/server.p12" -storepass throwaway -alias server > "$WORK/raw/raw/server.pem" 2> /dev/null
NET="$ROOT/app/src/main/java/de/evp/helfer/net"
CP="$PLATFORM:$CACHE/okhttp-jvm-5.5.1.jar:$CACHE/okio-jvm-3.18.1.jar:$CACHE/kotlin-stdlib-2.2.21.jar"
javac -encoding UTF-8 -Xlint:-options --release 17 -d "$WORK/c" -cp "$CP" $(ls "$NET"/*.java | grep -vE '/SafeHttp\.java$') "$HERE"/src/de/evp/helfer/net/EngineProbe.java
# In die Test-APK kommt nur EngineHttp mit seinen Schnittstellen, nichts von OkHttp
( cd "$WORK/c" && "$BT/d8" --min-api 34 --lib "$PLATFORM" --classpath "$WORK/c" --output "$WORK/dex" $(find . -name 'Engine*.class' -o -name 'Answer.class' -o -name 'PlatformHttp.class' -o -name 'SafeHttpClient$Cancellation.class') )
"$BT/aapt2" compile --dir "$HERE/res" -o "$WORK/res.zip"; "$BT/aapt2" compile --dir "$WORK/raw" -o "$WORK/raw.zip"
"$BT/aapt2" link -I "$PLATFORM" --manifest "$HERE/AndroidManifest.xml" -A "$WORK/assets" -o "$WORK/t.apk" "$WORK/res.zip" "$WORK/raw.zip"
( cd "$WORK/dex" && zip -q "$WORK/t.apk" classes.dex )
"$BT/zipalign" 4 "$WORK/t.apk" "$WORK/a.apk"
key "$WORK/sign.p12" sign
"$BT/apksigner" sign --ks "$WORK/sign.p12" --ks-pass pass:throwaway --key-pass pass:throwaway --out "$WORK/test.apk" "$WORK/a.apk"
if [ "${2:-}" = --build-only ]; then cp "$WORK/test.apk" "$3"; echo "built $3"; exit 0; fi
bash "$HERE/device.sh" "$WORK/test.apk"
