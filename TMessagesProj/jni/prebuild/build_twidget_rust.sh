#!/usr/bin/env bash
# The Rust half of libtwidget.so (jni/twidget/twidget.cmake): the crate jni/twidget/rust, which links the widget's
# engine end in safe Rust (widget-sandbox's packages/rust from the submodule jni/twidget/widget-sandbox, twidget's
# rust/ workspace from the submodule jni/twidget/twidget, the Nova JavaScript engine from the submodule
# jni/twidget/nova-safe, where the sandbox crates look for it), as ONE static library per ABI,
# libtwidget_rust.a, with the header of its C interface (twidget_rust.h). One library, so the engine process has one
# Rust standard library.
#
#   ./build_twidget_rust.sh        (ABIS="arm64-v8a" for one ABI)
#
# All four ABIs. The 32-bit ones (armeabi-v7a, x86) are built with integer overflow checks: there a size computed
# from a widget's number can pass 2^32, and a wrapped size must stop the engine or the renderer (a panic their C
# interfaces catch), not go on as a small one.
#
# jni/twidget/rust/rust-toolchain.toml picks the Rust toolchain (rustup); its Android targets must be installed.

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$SCRIPT_DIR/common.sh"
twidget_dir=$(CDPATH= cd -- "$SCRIPT_DIR/../twidget" && pwd)
crate_dir="$twidget_dir/rust"
for required in "$crate_dir/Cargo.toml" "$twidget_dir/twidget/rust/crates/renderer/Cargo.toml" \
                "$twidget_dir/widget-sandbox/packages/rust/crates/host/Cargo.toml" "$twidget_dir/nova-safe/nova_meter/Cargo.toml"; do
  if [ ! -f "$required" ]; then
    echo "error: $required not found (git submodule update --init jni/twidget)" >&2
    exit 1
  fi
done
profile=release

if ! command -v cargo >/dev/null 2>&1 || ! command -v rustup >/dev/null 2>&1; then
  echo "error: cargo and rustup are needed (rust-toolchain.toml picks the toolchain)" >&2
  exit 1
fi

# Cargo hashes a path dependency into its symbol names (-C metadata) by its path relative to the workspace root
# when it lies inside that root, else by its absolute path. jni/twidget/rust is its own workspace root and reaches
# nova-safe, twidget and widget-sandbox through ../, so the archive changed with the checkout path. Build from a
# generated workspace root one level up, over symlinks to them (as build_rust_bundle.sh does): every path cargo
# hashes is then relative to that root.
stage_dir="$SCRIPT_DIR/build/twidget-rust-src"
rm -rf "$stage_dir"
mkdir -p "$stage_dir/rust"
cp -R "$crate_dir/src" "$crate_dir/rust-toolchain.toml" "$stage_dir/rust/"
cp "$crate_dir/Cargo.lock" "$stage_dir/Cargo.lock"
for source in nova-safe twidget widget-sandbox; do
  ln -s "$twidget_dir/$source" "$stage_dir/$source"
done
printf '[workspace]\nmembers = ["rust"]\nexclude = ["nova-safe", "twidget", "widget-sandbox"]\nresolver = "3"\n\n' \
  > "$stage_dir/Cargo.toml"
# Profiles and patches only apply from the workspace root, so move them there (a patch path is relative to the
# manifest, one level up there); drop the crate's own [workspace].
awk -v root="$stage_dir/Cargo.toml" '
  /^\[/ { section = /^\[(profile|patch)[.]/ ? "root" : /^\[workspace\]$/ ? "drop" : "" }
  section == "drop" { next }
  section == "root" { gsub(/path = "\.\.\//, "path = \""); print >> root; next }
  { print }
' "$crate_dir/Cargo.toml" > "$stage_dir/rust/Cargo.toml"

# Everything below runs in the staged crate, where rustup resolves its pinned toolchain.
cd "$stage_dir/rust"
RUSTC=$(rustup which rustc)
export RUSTC

rust_target_of() {
  case "$1" in
    arm64-v8a) echo aarch64-linux-android ;;
    armeabi-v7a) echo armv7-linux-androideabi ;;
    x86) echo i686-linux-android ;;
    x86_64) echo x86_64-linux-android ;;
    *) echo "error: unsupported ABI: $1" >&2; return 1 ;;
  esac
}

missing_targets=
installed_targets=$(rustup target list --installed)
for abi in $ABIS; do
  target=$(rust_target_of "$abi")
  if ! printf '%s\n' "$installed_targets" | grep -qx "$target"; then
    missing_targets="$missing_targets $target"
  fi
done
if [ -n "$missing_targets" ]; then
  echo "error: Rust Android targets are not installed:$missing_targets" >&2
  echo "install them with: (cd $crate_dir && rustup target add$missing_targets)" >&2
  exit 1
fi

target_dir=${CARGO_TARGET_DIR:-"$crate_dir/target/android"}
mkdir -p "$target_dir"
target_dir=$(CDPATH= cd -- "$target_dir" && pwd)
export CARGO_TARGET_DIR="$target_dir"

# rustc records source, dependency and sysroot paths in object files. Give every machine the same virtual paths
# so the archives do not depend on the checkout location or the user account (as build_rust_bundle.sh does).
rust_sysroot=$("$RUSTC" --print sysroot)
unset RUSTFLAGS
CARGO_ENCODED_RUSTFLAGS=
append_rustflag() {
  if [ -n "$CARGO_ENCODED_RUSTFLAGS" ]; then
    CARGO_ENCODED_RUSTFLAGS="$CARGO_ENCODED_RUSTFLAGS$(printf '\037')"
  fi
  CARGO_ENCODED_RUSTFLAGS="$CARGO_ENCODED_RUSTFLAGS$1"
}
append_rustflag "--remap-path-prefix=$twidget_dir=/twidget"
append_rustflag "--remap-path-prefix=$stage_dir=/twidget"
append_rustflag "--remap-path-prefix=$target_dir=/twidget-target"
append_rustflag "--remap-path-prefix=$rust_sysroot=/rust-sysroot"
append_rustflag "-Cdebuginfo=0"
export CARGO_ENCODED_RUSTFLAGS
export CARGO_INCREMENTAL=0
export SOURCE_DATE_EPOCH=1
export TZ=UTC
export LC_ALL=C

# The commits the archives are built from (COMMITS); nova's is also what a widget's engine names itself with.
commit_of() {
  local dir=$1; shift
  local commit
  commit=$(git -C "$dir" rev-parse --short=12 HEAD 2>/dev/null || echo unknown)
  if [ -n "$(git -C "$dir" status --porcelain -- "$@" 2>/dev/null)" ]; then
    commit="$commit-dirty"
  fi
  echo "$commit"
}
# Upstream reads "$twidget_dir/nova", the submodule's path before it became nova-safe: absent in a fresh checkout
# (the stamp becomes "unknown"), a stale old checkout elsewhere. Either way the engine's version string, compiled
# into the archive, would depend on leftovers in the tree.
nova_commit=$(commit_of "$twidget_dir/nova-safe" nova_vm nova_embed nova_embed_ffi nova_meter small_string wtf8 regress nova_vm_derive Cargo.toml)
twidget_commit=$(commit_of "$twidget_dir/twidget" rust litehtml/include/litehtml/master_css.h)
sandbox_commit=$(commit_of "$twidget_dir/widget-sandbox" packages/rust packages/core/profile.json)
client_commit=$(commit_of "$twidget_dir" rust)
export NOVA_EMBED_COMMIT="$nova_commit"

echo "Building the twidget Rust archives"
echo "  crate:      $crate_dir ($client_commit)"
echo "  twidget:    $twidget_commit, widget-sandbox: $sandbox_commit, nova: $nova_commit"
echo "  rustc:      $("$RUSTC" --version)"
echo "  profile:    $profile"
echo "  target dir: $target_dir"

temporary_archive=
cleanup() {
  if [ -n "$temporary_archive" ] && [ -f "$temporary_archive" ]; then
    unlink "$temporary_archive"
  fi
}
trap cleanup EXIT HUP INT TERM

for abi in $ABIS; do
  rust_target=$(rust_target_of "$abi")
  case "$abi" in
    armeabi-v7a|x86) overflow_checks=true ;;
    *) overflow_checks=false ;;
  esac

  destination="$(abi_output_dir "$abi")/libtwidget_rust.a"

  echo "Building $abi ($rust_target)"
  # `cargo rustc --crate-type staticlib`, not `cargo build`: the crate is an rlib too (its tests), and cargo applies
  # the profile's fat LTO only when the static library is the one output.
  CARGO_PROFILE_RELEASE_OVERFLOW_CHECKS=$overflow_checks \
    cargo rustc --lib --locked --profile "$profile" --target "$rust_target" --crate-type staticlib

  artifact="$target_dir/$rust_target/$profile/libtwidget_rust.a"
  if [ ! -f "$artifact" ]; then
    echo "error: Cargo did not emit $artifact" >&2
    exit 1
  fi

  mkdir -p "$(dirname "$destination")"
  temporary_archive=$(mktemp "$(dirname "$destination")/.libtwidget_rust.a.XXXXXX")
  cp "$artifact" "$temporary_archive"
  chmod 0644 "$temporary_archive"
  mv -f "$temporary_archive" "$destination"
  temporary_archive=
  # Rust's standard library comes with its debug info: without it the archive is a quarter of the size.
  finalize_archive "$destination"

  bytes=$(wc -c < "$destination" | tr -d ' ')
  echo "Wrote $destination ($bytes bytes)"
done

headers="$INCLUDE_DIR/twidget_rust"
mkdir -p "$headers"
cp "$crate_dir/include/twidget_rust.h" "$headers/twidget_rust.h"
# Nova's own C interface is no longer linked: the sandbox crates call nova_embed.
rm -f "$headers/nova_engine.h"
# COMMITS has one line per ABI, "<abi> client=<c> twidget=<t> widget-sandbox=<w> nova=<n>": a run may build some of
# the ABIs, and the others keep theirs.
record="$headers/COMMITS"
touch "$record"
for abi in $ABIS; do
  { grep -v "^$abi " "$record" || true
    printf '%s client=%s twidget=%s widget-sandbox=%s nova=%s\n' "$abi" "$client_commit" "$twidget_commit" "$sandbox_commit" "$nova_commit"
  } | sort > "$record.tmp"
  mv -f "$record.tmp" "$record"
done
echo "Wrote $headers (twidget_rust.h, COMMITS)"

echo "All twidget Rust archives are ready."
