#!/usr/bin/env bash
# Builds libaether.so (the Aether binary, executed as a program) from
# source for this app's two ABIs, following the PattNG compile recipe
# pattern: NDK clang linker, 16K page-size link flags, boring-sys
# static C++ runtime, and a hard failure if the output still needs
# libc++_shared.so (Android does not ship it).
#
# Builder environment required (NOT present in the patch-sandbox):
#   - Android NDK (ANDROID_NDK_HOME set)
#   - Rustup + cargo, targets aarch64-linux-android
#     and armv7-linux-androideabi installed
#   - git, and an Aether checkout whose layout contains
#     <src>/aether/Cargo.toml and the quiche repo beside it
#     (<src>/quiche), as Aether's build requires.
#
# Usage:
#   git clone https://github.com/CluvexStudio/Aether.git third_party/aether
#   AETHER_SRC="$PWD/third_party/aether" ./tools/build-aether.sh
#
# Outputs:
#   app/src/main/jniLibs/arm64-v8a/libaether.so
#   app/src/main/jniLibs/armeabi-v7a/libaether.so
#   app/src/main/assets/aether/AETHER_COMMIT.txt   (exact pinned commit)
#
# API LEVEL WARNING: PattNG builds at API 29; this app is minSdk 24.
# Default here is 24. If the upstream build fails at 24, do NOT ship
# an API-29 binary against minSdk 24 without adding an SDK_INT gate
# in app code and hiding WARP below that level.
set -euo pipefail

AETHER_TAG="${AETHER_TAG:-v1.5.0}"
AETHER_API="${AETHER_API:-24}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
AETHER_SRC="${AETHER_SRC:-$ROOT_DIR/third_party/aether}"
AETHER_MANIFEST_DIR="$AETHER_SRC/aether"

die() { echo "ERROR: $*" >&2; exit 1; }

command -v cargo >/dev/null 2>&1 || die "cargo not found; install Rustup first"
command -v rustup >/dev/null 2>&1 || die "rustup not found"
command -v git >/dev/null 2>&1 || die "git not found"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to your NDK root}"

case "$(uname -s)-$(uname -m)" in
  Linux-x86_64)  NDK_HOST_TAG="linux-x86_64" ;;
  Darwin-x86_64) NDK_HOST_TAG="darwin-x86_64" ;;
  Darwin-arm64)  NDK_HOST_TAG="darwin-arm64" ;;
  *) die "unsupported builder host: $(uname -s)-$(uname -m)" ;;
esac
TOOLCHAIN_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$NDK_HOST_TAG/bin"
READELF="$TOOLCHAIN_BIN/llvm-readelf"
[ -x "$READELF" ] || die "llvm-readelf not found at $READELF"

if [ ! -d "$AETHER_SRC" ]; then
  die "Aether checkout missing. Clone it first:
  git clone https://github.com/CluvexStudio/Aether.git \"$AETHER_SRC\""
fi
if [ -d "$AETHER_SRC/.git" ]; then
  git -C "$AETHER_SRC" fetch --tags --depth=1 || true
  git -C "$AETHER_SRC" checkout "$AETHER_TAG"
fi
[ -f "$AETHER_MANIFEST_DIR/Cargo.toml" ] \
  || die "expected Aether manifest at $AETHER_MANIFEST_DIR/Cargo.toml"
[ -d "$AETHER_SRC/quiche" ] \
  || die "expected the quiche repo beside aether/ at $AETHER_SRC/quiche (Aether build requirement)"

AETHER_COMMIT="$(git -C "$AETHER_SRC" rev-parse HEAD)"
mkdir -p "$ROOT_DIR/app/src/main/assets/aether"
printf '%s\n' "$AETHER_COMMIT" > "$ROOT_DIR/app/src/main/assets/aether/AETHER_COMMIT.txt"
{
  echo "aether_tag=$AETHER_TAG"
  echo "aether_commit=$AETHER_COMMIT"
  echo "android_api=$AETHER_API"
  rustc --version
  cargo --version
  "$TOOLCHAIN_BIN/clang" --version | head -n 1 || true
} > "$ROOT_DIR/tools/build-aether-toolchain.txt"

rustup target add aarch64-linux-android armv7-linux-androideabi

build_one() {
  local abi="$1" rust_target="$2" clang="$3"
  [ -x "$clang" ] || die "NDK clang not executable: $clang"

  local triple_env
  triple_env="$(printf '%s' "$rust_target" | tr '[:lower:]-' '[:upper:]_')"
  local linker_var="CARGO_TARGET_${triple_env}_LINKER"
  local boring_var="BORING_BSSL_RUST_CPPLIB_${triple_env}"
  export "${linker_var}=$clang"
  export "${boring_var}=static:-bundle=c++"
  # Fix (B): NDK r27c ships only API-suffixed clang wrappers, so the C
  # build step (boringssl-sys/quiche via cc-rs) cannot find a compiler.
  # Export the C toolchain per target. cc-rs reads the LOWERCASE forms
  # first (CC_<target> with dashes, then with underscores — see
  # target_envs in the vendored cc source; no uppercased form is ever
  # checked). The dashed form (CC_aarch64-linux-android) is NOT a valid
  # bash identifier and cannot be exported, so only the underscored
  # form is set — cc-rs checks it right after the dashed one, so it is
  # sufficient. The uppercased forms mirror the CARGO_TARGET linker
  # pattern for completeness. $clang is already the API-suffixed
  # wrapper (<triple>${AETHER_API}-clang), so CC is $clang and CXX is
  # ${clang}++.
  local triple_under="${rust_target//-/_}"
  export "CC_${triple_under}=$clang"
  export "CXX_${triple_under}=${clang}++"
  export "AR_${triple_under}=$TOOLCHAIN_BIN/llvm-ar"
  export "RANLIB_${triple_under}=$TOOLCHAIN_BIN/llvm-ranlib"
  export "CC_${triple_env}=$clang"
  export "CXX_${triple_env}=${clang}++"
  export "AR_${triple_env}=$TOOLCHAIN_BIN/llvm-ar"
  export "RANLIB_${triple_env}=$TOOLCHAIN_BIN/llvm-ranlib"
  # Fix (C): bindgen 0.72.1 (pinned by Aether's Cargo.lock) needs a
  # host libclang.so at build time. No system libclang existed, and
  # the NDK's only libclang.so is musl-linked and unusable here, so
  # install system libclang (libclang-dev, provides the unversioned
  # symlink) and point bindgen at its directory. LIBCLANG_PATH is a
  # directory, not the .so itself. Do NOT use the NDK musl libclang.so
  # or the build-tools libclang_android.so.
  export LIBCLANG_PATH="/usr/lib/llvm-18/lib"
  # Fix (D): bare -Wl,... in RUSTFLAGS never reaches the linker. rustc
  # parses -Wl, as a lint flag (-W + lint name): it warns
  # "unknown lint: `l,_z,max_page_size=16384`" and drops the argument,
  # which is why the aarch64 binary came out with all LOAD aligns
  # 0x1000 despite the export being set. Verified with a linker-wrapper
  # logger: the real cc invocations contained zero max-page-size
  # occurrences. -C link-arg= is forwarded by rustc and appended at the
  # END of the linker invocation (after -o), i.e. after the NDK clang
  # driver's own max-page-size=4096 default, so 16384 wins (lld: last
  # occurrence wins). Two singular -C link-arg= flags are used, not the
  # plural -C link-args="..." form: cargo splits RUSTFLAGS on
  # whitespace, which would split the plural form's value and swallow
  # the second flag as a bare -Wl lint again (verified: plural via cargo
  # delivered max-page-size but lost common-page-size).
  export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"

  ( cd "$AETHER_MANIFEST_DIR" && \
    cargo build --release --locked \
      --target "$rust_target" --bin aether )

  local built="$AETHER_MANIFEST_DIR/target/$rust_target/release/aether"
  local out_dir="$ROOT_DIR/app/src/main/jniLibs/$abi"
  local out="$out_dir/libaether.so"
  [ -s "$built" ] || die "expected build output missing: $built"
  mkdir -p "$out_dir"
  cp "$built" "$out"
  chmod 755 "$out"

  if "$READELF" -d "$out" | grep -E 'NEEDED.*libc\+\+_shared\.so'; then
    die "$abi: binary still needs libc++_shared.so (static C++ runtime fix failed)"
  fi

  local align_ok=0 align dec
  while read -r align; do
    dec=$((align))
    if [ "$dec" -ge 16384 ]; then align_ok=1; fi
  done < <("$READELF" -lW "$out" | awk '$1=="LOAD"{print $NF}')
  [ "$align_ok" = "1" ] || die "$abi: no LOAD segment aligned >= 16K (page-size flags ineffective)"

  echo "OK $abi -> $out (commit $AETHER_COMMIT)"
}

build_one "arm64-v8a" \
  "aarch64-linux-android" \
  "$TOOLCHAIN_BIN/aarch64-linux-android${AETHER_API}-clang"

build_one "armeabi-v7a" \
  "armv7-linux-androideabi" \
  "$TOOLCHAIN_BIN/armv7a-linux-androideabi${AETHER_API}-clang"

echo "Done. Record commit $AETHER_COMMIT in the release checklist"
echo "together with tools/build-aether-toolchain.txt before packaging."
