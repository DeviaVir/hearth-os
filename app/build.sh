#!/usr/bin/env bash
set -euo pipefail

# Reproducible, zero-Gradle-bloat Android 7.0 (API 24 ARMv7) APK build for HearthOS.
# Single version source: ../VERSION (line 1 = semver, line 2 = integer versionCode).
# Persistent signing keystore lives OUTSIDE app/build/ (override with HEARTH_KEYSTORE).
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_DIR="$ROOT_DIR/app"
BUILD_DIR="$APP_DIR/build"
SDK_DIR="${ANDROID_HOME:-$HOME/Android/Sdk}"
BUILD_TOOLS="$SDK_DIR/build-tools/34.0.0"
ANDROID_JAR="$SDK_DIR/platforms/android-34/android.jar"

FILE_VERSION="$(sed -n '1p' "$ROOT_DIR/VERSION" | tr -d '[:space:]')"
FILE_VERSION_CODE="$(sed -n '2p' "$ROOT_DIR/VERSION" | tr -d '[:space:]')"
VERSION="${HEARTH_VERSION:-$FILE_VERSION}"
VERSION_CODE="${HEARTH_VERSION_CODE:-$FILE_VERSION_CODE}"

# Exact version/versionCode consistency check across VERSION, OtaManager.java, AndroidManifest.xml, pyproject.toml
python3 - "$ROOT_DIR" "$VERSION" "$VERSION_CODE" <<'PY'
import re, sys
from pathlib import Path

root, ver, code = Path(sys.argv[1]), sys.argv[2], sys.argv[3]
ota = (root / "app/src/org/hearthos/panel/OtaManager.java").read_text(encoding="utf-8")
m_v = re.search(r'CURRENT_VERSION\s*=\s*"([^"]+)"', ota)
m_c = re.search(r'CURRENT_VERSION_CODE\s*=\s*(\d+)\s*;', ota)
if not m_v or m_v.group(1) != ver:
    raise SystemExit(f"ERROR: OtaManager.java CURRENT_VERSION ({m_v.group(1) if m_v else None}) != {ver}")
if not m_c or m_c.group(1) != code:
    raise SystemExit(f"ERROR: OtaManager.java CURRENT_VERSION_CODE ({m_c.group(1) if m_c else None}) != {code}")

mf = (root / "app/AndroidManifest.xml").read_text(encoding="utf-8")
m_mv = re.search(r'android:versionName="([^"]+)"', mf)
m_mc = re.search(r'android:versionCode="(\d+)"', mf)
if not m_mv or m_mv.group(1) != ver or not m_mc or m_mc.group(1) != code:
    raise SystemExit("ERROR: AndroidManifest.xml versionName/versionCode != VERSION")

pp = (root / "pyproject.toml").read_text(encoding="utf-8")
m_pv = re.search(r'^version\s*=\s*"([^"]+)"', pp, re.MULTILINE)
if not m_pv or m_pv.group(1) != ver:
    raise SystemExit(f"ERROR: pyproject.toml version ({m_pv.group(1) if m_pv else None}) != {ver}")
PY

if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/javac" ]]; then
  JDK_BIN="$JAVA_HOME/bin"
elif [[ -x "$HOME/jdks/jdk-17.0.19+10/bin/javac" ]]; then
  JDK_BIN="$HOME/jdks/jdk-17.0.19+10/bin"
else
  JDK_BIN="$(dirname "$(command -v javac)")"
fi
export PATH="$JDK_BIN:$PATH"

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR"/{res_flat,gen,classes,dex,apk}

echo "[1/6] Compiling resources with aapt2 (v${VERSION}, code ${VERSION_CODE})..."
"$BUILD_TOOLS/aapt2" compile --dir "$APP_DIR/res" -o "$BUILD_DIR/res_flat/res.zip"
"$BUILD_TOOLS/aapt2" link \
  -I "$ANDROID_JAR" \
  --manifest "$APP_DIR/AndroidManifest.xml" \
  --version-name "$VERSION" \
  --version-code "$VERSION_CODE" \
  --java "$BUILD_DIR/gen" \
  --min-sdk-version 24 \
  --target-sdk-version 24 \
  -o "$BUILD_DIR/apk/unaligned.apk" \
  "$BUILD_DIR/res_flat/res.zip"

echo "[2/6] Compiling Java 8 bytecode for Android 7.0 API 24..."
find "$APP_DIR/src" "$BUILD_DIR/gen" -name "*.java" > "$BUILD_DIR/sources.list"
"$JDK_BIN/javac" \
  --release 8 \
  -cp "$ANDROID_JAR" \
  -d "$BUILD_DIR/classes" \
  @"$BUILD_DIR/sources.list"

echo "[3/6] Dexing with d8 (min-api 24)..."
"$BUILD_TOOLS/d8" \
  --min-api 24 \
  --lib "$ANDROID_JAR" \
  --output "$BUILD_DIR/dex" \
  $(find "$BUILD_DIR/classes" -name "*.class")

echo "[4/6] Packaging classes.dex and aligning APK..."
python3 -c "import zipfile, sys; z=zipfile.ZipFile(sys.argv[1],'a'); z.write(sys.argv[2],'classes.dex'); z.close()" "$BUILD_DIR/apk/unaligned.apk" "$BUILD_DIR/dex/classes.dex"
"$BUILD_TOOLS/zipalign" -f -p 4 "$BUILD_DIR/apk/unaligned.apk" "$BUILD_DIR/apk/hearth-os-aligned.apk"

echo "[5/6] Signing APK with persistent keystore (v1 + v2 for Android 7.0 API 24)..."
KEYSTORE="${HEARTH_KEYSTORE:-$HOME/.hearthos/hearth-dev.keystore}"
export HEARTH_SIGNING_PASS="${HEARTH_KEYSTORE_PASS:-hearthos-dev-key}"
(
  umask 077
  mkdir -p "$(dirname "$KEYSTORE")"
  if [[ ! -f "$KEYSTORE" ]]; then
    if [[ "${HEARTH_REQUIRE_RELEASE_KEY:-0}" == "1" ]]; then
      echo "ERROR: HEARTH_REQUIRE_RELEASE_KEY=1 set but keystore missing at $KEYSTORE" >&2
      exit 1
    fi
    "$JDK_BIN/keytool" -genkeypair -noprompt \
      -keystore "$KEYSTORE" \
      -alias hearthos \
      -keyalg RSA -keysize 2048 -validity 10000 \
      -storepass:env HEARTH_SIGNING_PASS -keypass:env HEARTH_SIGNING_PASS \
      -dname "CN=HearthOS, OU=OpenSource, O=HearthOS, C=NL"
  fi
)

OUT_APK="$ROOT_DIR/dist/hearth-os-panel-v${VERSION}.apk"
mkdir -p "$ROOT_DIR/dist"
"$BUILD_TOOLS/apksigner" sign \
  --min-sdk-version 21 \
  --ks "$KEYSTORE" \
  --ks-key-alias hearthos \
  --ks-pass env:HEARTH_SIGNING_PASS \
  --key-pass env:HEARTH_SIGNING_PASS \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --out "$OUT_APK" \
  "$BUILD_DIR/apk/hearth-os-aligned.apk"

echo "[6/6] Verifying APK signature and manifest badging..."
"$BUILD_TOOLS/apksigner" verify --verbose --print-certs "$OUT_APK"
BADGING="$("$BUILD_TOOLS/aapt2" dump badging "$OUT_APK")"
echo "$BADGING" | sed -n '1,14p'
echo "$BADGING" | grep -q "versionName='${VERSION}'" || { echo "ERROR: APK versionName mismatch!" >&2; exit 1; }
echo "$BADGING" | grep -q "versionCode='${VERSION_CODE}'" || { echo "ERROR: APK versionCode mismatch!" >&2; exit 1; }
ls -lh "$OUT_APK"
