#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK_DIR="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS="${SDK_DIR}/build-tools/35.0.0"
PLATFORM_JAR="${SDK_DIR}/platforms/android-35/android.jar"

OUT_DIR="${PROJECT_DIR}/build"
GEN_DIR="${OUT_DIR}/gen"
OBJ_DIR="${OUT_DIR}/obj"
DEX_DIR="${OUT_DIR}/dex"
RES_ZIP="${OUT_DIR}/res.zip"
UNALIGNED_APK="${OUT_DIR}/search-ai-router-unaligned.apk"
ALIGNED_APK="${OUT_DIR}/search-ai-router-aligned.apk"
FINAL_APK="${OUT_DIR}/search-ai-router.apk"
KEYSTORE="${OUT_DIR}/debug.keystore"

rm -rf "${OUT_DIR}"
mkdir -p "${GEN_DIR}" "${OBJ_DIR}" "${DEX_DIR}"

echo "[1/6] Compiling Android resources with aapt2..."
"${BUILD_TOOLS}/aapt2" compile --dir "${PROJECT_DIR}/res" -o "${RES_ZIP}"

echo "[2/6] Linking manifest, resources, and assets..."
"${BUILD_TOOLS}/aapt2" link \
  -o "${UNALIGNED_APK}" \
  -I "${PLATFORM_JAR}" \
  --manifest "${PROJECT_DIR}/AndroidManifest.xml" \
  --java "${GEN_DIR}" \
  -A "${PROJECT_DIR}/assets" \
  "${RES_ZIP}"

echo "[3/6] Compiling Java sources..."
mapfile -t JAVA_FILES < <(find "${PROJECT_DIR}/src" "${GEN_DIR}" -name '*.java' | sort)
javac \
  --release 11 \
  -cp "${PLATFORM_JAR}" \
  -d "${OBJ_DIR}" \
  "${JAVA_FILES[@]}"

echo "[4/6] Converting bytecode to DEX with d8..."
mapfile -t CLASS_FILES < <(find "${OBJ_DIR}" -name '*.class' | sort)
"${BUILD_TOOLS}/d8" \
  --lib "${PLATFORM_JAR}" \
  --min-api 26 \
  --output "${DEX_DIR}" \
  "${CLASS_FILES[@]}"

echo "[5/6] Packaging classes.dex and aligning APK..."
(cd "${DEX_DIR}" && zip -q -u "${UNALIGNED_APK}" classes.dex)
"${BUILD_TOOLS}/zipalign" -f -p 4 "${UNALIGNED_APK}" "${ALIGNED_APK}"

echo "[6/6] Signing APK with debug keystore..."
keytool -genkeypair \
  -keystore "${KEYSTORE}" \
  -storepass android \
  -keypass android \
  -alias androiddebugkey \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000 \
  -dname "CN=SearchAI Router,O=Local,C=US" \
  >/dev/null 2>&1

"${BUILD_TOOLS}/apksigner" sign \
  --ks "${KEYSTORE}" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "${FINAL_APK}" \
  "${ALIGNED_APK}"

"${BUILD_TOOLS}/apksigner" verify --print-certs "${FINAL_APK}" | head -n 5
ls -lh "${FINAL_APK}"
echo "SUCCESS: Built ${FINAL_APK}"
