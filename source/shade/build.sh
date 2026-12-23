#!/bin/bash
# Builds and signs E-ink Shade on its own in a few seconds, for an app update without a ROM build:
#   source/shade/build.sh OUT.apk        (ANDROID_BUILD_TOP: a tree that has built the ROM once)
set -euo pipefail
shopt -s globstar nullglob
src=$(cd "$(dirname "$0")" && pwd); out=$(realpath -m "${1:?output apk}"); top=${ANDROID_BUILD_TOP:-/data/android17}
cd "$top"
jdk=prebuilts/jdk/jdk21/linux-x86/bin; i=out/soong/.intermediates; aapt=out/host/linux-x86/bin/aapt2
res=$i/frameworks/base/core/res/framework-res/android_common/package-res.apk
sys=$i/build/soong/java/core-libraries/stable-core-platform-api-stubs-system-modules/android_common/system
fw=$i/frameworks/base/framework-minus-apex/android_common
cp=$fw/jarjar/turbine/framework.jar:$fw/repackaged-jarjar/repackage-turbine/framework.0.jar
for j in $i/{frameworks/base,packages/modules,packages/providers}/**/framework-*.stubs.module_lib.from-text/android_common/*.from-text/*.jar; do cp=$cp:$j; done
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
mkdir "$work/cls" "$work/dex"
$aapt compile --dir "$src/res" -o "$work/res.zip"
$aapt link -I $res --manifest "$src/AndroidManifest.xml" --auto-add-overlay --java "$work/gen" -o "$work/app.apk" "$work/res.zip"
$jdk/javac -nowarn -Xlint:none -source 21 -target 21 --system=$sys -cp "$cp" -d "$work/cls" $(find "$src/src" "$work/gen" -name '*.java')
$jdk/java -cp prebuilts/r8/r8.jar com.android.tools.r8.D8 --release --min-api 35 --lib prebuilts/sdk/35/public/android.jar --output "$work/dex" $(find "$work/cls" -name '*.class')
(cd "$work/dex" && zip -q -X "$work/app.apk" classes.dex)
out/host/linux-x86/bin/zipalign -f -p 4 "$work/app.apk" "$work/aligned.apk"
key=build/make/target/product/security/platform
$jdk/java -jar prebuilts/sdk/tools/linux/lib/apksigner.jar sign --key $key.pk8 --cert $key.x509.pem --out "$out" "$work/aligned.apk"
rm -f "$out.idsig"
$aapt dump badging "$out" | head -1
