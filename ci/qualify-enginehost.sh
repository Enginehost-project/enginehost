#!/usr/bin/env bash
# No SDK, repository or host policy changes. Build sources from the reviewed
# revision and exact Gitlinks, and run under a separate image-local UID.
set -euo pipefail
root=$1
mode=$2
artifact=$3
test "$(id -u)" != 0
# Preserve the runner's system Python; the reviewed bundle scripts use
# Python 3.10+ annotations. The admitted native image includes Python 3.12
# at an isolated PATH prefix sourced from the audited Python CI image.
export PATH=/opt/omw/enginehost-ci/python312-bin:$PATH
python3 -c 'import sys; assert sys.version_info >= (3, 10), sys.version'
python3 --version
cd "$root"
work="$(mktemp -d /tmp/enginehost-build.XXXXXX)"
export ANDROID_HOME=/opt/omw/android-ci/sdk
export ANDROID_SDK_ROOT="$ANDROID_HOME"
ndk="$ANDROID_HOME/ndk/27.0.12077973"
cmake="$ANDROID_HOME/cmake/3.22.1/bin/cmake"
test -x "$cmake"
test -f "$ndk/build/cmake/android.toolchain.cmake"
test "$(git -C vendor/sandbox rev-parse HEAD)" = fd93ad4051971ba209a9b0c506c50bbdf5b427f4
printf 'mode=%s\n' "$mode" >> "$artifact/receipt.txt"

# The actual Enginehost VFS/audio wrapper tests from its existing build job.
sh app/src/test/native/run.sh "$work/host-tests" 2>&1 | tee "$artifact/host-native.log"
python3 -m unittest discover -s scripts -p 'test_*.py' 2>&1 | tee "$artifact/bundle-scripts.log"
python3 scripts/check-copy.py | tee "$artifact/copy.log"

# Compile the actual Android-facing C consumer at both ABIs. The upstream
# library's native confinement suite is a separate gate, not replaced here.
for abi in arm64-v8a x86_64; do
    "$cmake" -S app/src/main/cpp -B "$work/$abi" \
        -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-26 2>&1 | tee "$artifact/cmake-$abi.log"
    "$cmake" --build "$work/$abi" --parallel 4 2>&1 | tee "$artifact/build-$abi.log"
    lib="$work/$abi/libenginehost_sandbox.so"
    test -s "$lib"
    readelf -h "$lib" | tee "$artifact/elf-$abi.txt"
    case "$abi" in
        arm64-v8a) grep -q 'AArch64' "$artifact/elf-$abi.txt" ;;
        x86_64) grep -q 'X86-64' "$artifact/elf-$abi.txt" ;;
    esac
    sha256sum "$lib" >> "$artifact/receipt.txt"
done
printf 'native_consumer=passed\n' >> "$artifact/receipt.txt"
if [ "$mode" = native ]; then
    printf 'android_app_and_junit=not-run (native-only mode)\n' >> "$artifact/receipt.txt"
    exit 0
fi
test "$mode" = android

# The established Android project pins different Gradle and dependency
# versions from the currently qualified OniiDroid image. Never substitute
# those versions or allow a silent download from Gradle's own tasks.
inputs=/opt/omw/enginehost-ci/inputs
test -s "$inputs/ENGINEHOST-INPUTS-SHA256SUMS" || {
    echo "Exact Enginehost Android toolchain/dependency inputs have not been admitted." >&2
    exit 1
}
printf '%s  %s\n' c0425bd831eb7c40c1d71e3c43b03bec9a4e27661c48119b29449ce9fec235a9 "$inputs/ENGINEHOST-INPUTS-SHA256SUMS" | sha256sum -c -
(cd "$inputs"; sha256sum -c ENGINEHOST-INPUTS-SHA256SUMS)
test -s "$ANDROID_HOME/build-tools/35.0.0/package.xml"
printf '%s  %s\n' b266d5ff6b90eada6dc3b20cb090e3731302e553a27c5d3e4df1f0d76beaff06 "$inputs/gradle-9.3.1-bin.zip" | sha256sum -c -
printf '%s  %s\n' 633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96 "$inputs/sherpa-onnx-1.13.8.aar" | sha256sum -c -
test -d /opt/omw/enginehost-ci/jdk17
export JAVA_HOME=/opt/omw/enginehost-ci/jdk17
export PATH="$JAVA_HOME/bin:$PATH"
java -version 2>&1 | tee "$artifact/java.txt"
unzip -q "$inputs/gradle-9.3.1-bin.zip" -d "$work"
export GRADLE_USER_HOME="$work/gradle-home"
mkdir -p "$GRADLE_USER_HOME/caches/enginehost"
tar -xf "$inputs/verified-maven-modules-2.tar" -C "$GRADLE_USER_HOME/caches"
(cd "$GRADLE_USER_HOME/caches"; sha256sum -c "$inputs/MAVEN-SHA256SUMS" >/dev/null)
install -m 600 "$inputs/sherpa-onnx-1.13.8.aar" "$GRADLE_USER_HOME/caches/enginehost/sherpa-onnx-1.13.8.aar"
"$work/gradle-9.3.1/bin/gradle" --offline --no-daemon --max-workers=4 -Pandroid.builder.sdkDownload=false \
    :app:testDebugUnitTest :plugin-web:testDebugUnitTest :app:assembleDebug --stacktrace 2>&1 | tee "$artifact/gradle.log"
# Require real JUnit results, including all changed contract suites. A
# skipped suite or an unexecuted test is not accepted.
python3 - "$artifact" <<'PY'
import pathlib, shutil, sys, xml.etree.ElementTree as ET
out=pathlib.Path(sys.argv[1])/'junit'
out.mkdir()
required={'dev.enginehost.TrustedCallersTest','dev.enginehost.SavesOutboxTest','dev.enginehost.OfferedEngineGamesTest','dev.enginehost.CallerAccessTest'}
seen=set()
total=suites=0
for module in ('app','plugin-web'):
    paths=list(pathlib.Path(module,'build/test-results/testDebugUnitTest').glob('TEST-*.xml'))
    if not paths:
        raise SystemExit(f'No actual JUnit results for {module}')
    target=out/module
    target.mkdir()
    for path in paths:
        suite=ET.parse(path).getroot()
        name=suite.attrib.get('name')
        if name in required:
            assert int(suite.attrib['tests'])>0 and int(suite.attrib.get('skipped',0))==0, name
            seen.add(name)
        assert int(suite.attrib.get('failures',0))==0 and int(suite.attrib.get('errors',0))==0, name
        assert int(suite.attrib.get('skipped',0))==0, ('skipped test',name)
        suites+=1
        total+=int(suite.attrib['tests'])
        shutil.copy2(path,target/path.name)
assert seen==required, ('missing changed suites',required-seen)
(out.parent/'junit-summary.txt').write_text(f'{suites} suites, {total} tests, no failures/errors/skips\n')
PY
apk=app/build/outputs/apk/debug/app-debug.apk
test -s "$apk"
python3 - "$apk" <<'PY'
import sys,zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    names=set(z.namelist())
    assert len(names)==len(z.namelist())
    assert z.testzip() is None
    for abi in ('arm64-v8a','x86_64'):
        assert f'lib/{abi}/libenginehost_sandbox.so' in names
PY
"$ANDROID_HOME/build-tools/35.0.0/aapt2" dump badging "$apk" > "$artifact/apk-badging.txt"
grep -q "^package: name='dev.enginehost'" "$artifact/apk-badging.txt"
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose --print-certs "$apk" > "$artifact/apk-signature.txt"
cp "$apk" "$artifact/enginehost-debug-NOT-FOR-INSTALL.apk"
sha256sum "$artifact/enginehost-debug-NOT-FOR-INSTALL.apk" >> "$artifact/receipt.txt"
printf 'android_app_and_junit=passed; debug key only, NOT FOR INSTALL over the existing app\n' >> "$artifact/receipt.txt"
