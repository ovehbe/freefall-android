#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}
tools="$sdk/build-tools/36.0.0"
export ANDROID_HOME="$sdk"
keydir=${FREEFALL_SIGNING_DIR:-${XDG_DATA_HOME:-$HOME/.local/share}/freefall-android/signing}
key="$keydir/release.p12"
pass="$keydir/release.pass"

case "${1-}" in
    --init-key)
        (
            umask 077
            mkdir -p "$(dirname "$keydir")"
            # Refuse to replace an existing signing identity.
            mkdir "$keydir"
            openssl rand -hex 32 > "$pass"
            keytool -genkeypair -keystore "$key" -storetype PKCS12 -storepass:file "$pass" \
                -alias freefall-android -dname "CN=Freefall Android" -keyalg RSA -keysize 3072 \
                -validity 10000 -noprompt
        )
        ;;
    "") ;;
    *) echo "Usage: $0 [--init-key]" >&2; exit 2 ;;
esac

if [[ ! -r "$key" || ! -r "$pass" ]]; then
    echo "Missing signing files. Restore them, or use --init-key for a new installation." >&2
    exit 1
fi
./gradlew --console=plain :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
release=app/build/outputs/apk/release
apk="$release/app-release-unsigned.apk"
version=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["elements"][0]["versionName"])' "$release/output-metadata.json")
[[ "$version" =~ ^[0-9A-Za-z.+-]+$ ]]
name="Freefall-Android-$version.apk"
mkdir -p dist
stage=$(mktemp -d dist/.build.XXXXXXXX)
trap 'rm -f "$stage/$name" "$stage/$name.idsig"; rmdir "$stage"' EXIT
"$tools/zipalign" -c -P 16 4 "$apk"
"$tools/apksigner" sign --ks "$key" --ks-key-alias freefall-android \
    --ks-pass "file:$pass" --v4-signing-enabled false --out "$stage/$name" "$apk"
"$tools/apksigner" verify --verbose --print-certs "$stage/$name"
"$tools/zipalign" -c -P 16 4 "$stage/$name"
mv "$stage/$name" "dist/$name"
(cd dist && sha256sum "$name" > "$name.sha256" && sha256sum -c "$name.sha256")
echo "$PWD/dist/$name"
