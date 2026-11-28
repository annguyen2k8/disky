#!/usr/bin/env bash
set -euo pipefail

ALLOW_UNSIGNED=0
APK_PATH="app/build/outputs/apk/release/disky-release-v2.2.0.apk"

for arg in "$@"; do
    case "$arg" in
        --allow-unsigned)
            ALLOW_UNSIGNED=1
            ;;
        *)
            APK_PATH="$arg"
            ;;
    esac
done

if [ ! -f "$APK_PATH" ]; then
    echo "ERROR: APK not found at $APK_PATH" >&2
    exit 1
fi

case "$(basename "$APK_PATH")" in
    *debug*)
        echo "ERROR: Refusing debug APK artifact ($APK_PATH) in release verification" >&2
        exit 1
        ;;
esac

ANDROID_SDK="${ANDROID_HOME:-$HOME/.android-sdk}"
APKSIGNER_JAR=$(find "$ANDROID_SDK/build-tools" -name "apksigner.jar" 2>/dev/null | sort -V | tail -n 1 || true)

echo "=== Artifact Checksum ==="
sha256sum "$APK_PATH"

echo "=== AAPT2 Badging ==="
BADGING=$(aapt2 dump badging "$APK_PATH")
echo "$BADGING" | head -n 5
echo "$BADGING" | grep -q "package: name='de.felixnuesse.disky'"
echo "$BADGING" | grep -q "versionCode='15'"
echo "$BADGING" | grep -q "versionName='2.2.0'"
echo "$BADGING" | grep -q "minSdkVersion:'30'"
echo "$BADGING" | grep -q "targetSdkVersion:'36'"

echo "=== Manifest Permissions ==="
aapt2 dump permissions "$APK_PATH"

echo "=== Release DEX Verification ==="
python3 - "$APK_PATH" <<'PY'
import sys, zipfile
apk = sys.argv[1]
with zipfile.ZipFile(apk) as z:
    dex = b"".join(z.read(n) for n in z.namelist() if n.endswith(".dex"))
required = [
    b"Lde/felixnuesse/disky/background/ErrorCopyReceiver;",
    b"Lde/felixnuesse/disky/background/ScanService;",
    b"Lde/felixnuesse/disky/cache/AppMetadataCache;",
    b"Lde/felixnuesse/disky/cache/SingleFlightDeduplicator;",
    b"Lde/felixnuesse/disky/cache/VolumeSnapshotCache;",
    b"Lde/felixnuesse/disky/scanner/FullyMulticoreFsScanner;",
    b"Lde/felixnuesse/disky/scanner/ScanConfig;",
]
missing = [c.decode() for c in required if c not in dex]
if missing:
    print("ERROR: Missing classes in DEX:", missing, file=sys.stderr)
    sys.exit(1)
print("DEX verification passed for", len(required), "classes.")
PY

echo "=== Signature Verification ==="
if [ -n "$APKSIGNER_JAR" ]; then
    if java -jar "$APKSIGNER_JAR" verify --verbose --print-certs "$APK_PATH"; then
        echo "Signature verification PASSED."
    else
        if [ "$ALLOW_UNSIGNED" -eq 1 ]; then
            echo "WARNING: APK is unsigned (permitted via --allow-unsigned)."
        else
            echo "ERROR: APK signature verification FAILED." >&2
            exit 1
        fi
    fi
else
    echo "ERROR: apksigner.jar not found under $ANDROID_SDK/build-tools" >&2
    exit 1
fi
