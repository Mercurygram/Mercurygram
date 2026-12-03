#!/usr/bin/env bash
# Install a pinned Rust toolchain for the Rust jni/prebuild/build_*.sh scripts.
#
# Upstream commits the cargo-built archives; we build them instead, so every
# environment that builds this repo needs a Rust toolchain: a developer
# machine, the GitHub runners, the podman test container and the F-Droid
# buildserver. None of them ship one, and none of them agree on where one
# would live, so both homes are fixed literals here and the toolchain version
# is the one the source tree's rust-toolchain.toml pins (build.gradle reads
# it): a different rustc emits different code for identical sources. This
# script is idempotent: it exits immediately once the
# pinned toolchain and all four Android targets are present.
#
# Callers must export the same RUSTUP_HOME / CARGO_HOME (TMessagesProj's
# buildNativeLibs* tasks do).
set -Eeuo pipefail

TOOLCHAIN="${1:?usage: setup_rust.sh <toolchain-version>}"

export RUSTUP_HOME="${RUSTUP_HOME:-/var/tmp/mg-rustup}"
export CARGO_HOME="${CARGO_HOME:-/var/tmp/mg-cargo}"
export PATH="$CARGO_HOME/bin:$PATH"

TARGETS="aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android"

# Probe CARGO_HOME rather than PATH: a rustup that happens to be installed in
# the caller's home directory would drive our RUSTUP_HOME but leave the proxy
# binaries out of CARGO_HOME, and `rustup target add` then fails with
# "rustup is not installed at '$CARGO_HOME'".
RUSTUP="$CARGO_HOME/bin/rustup"
if [ ! -x "$RUSTUP" ]; then
    curl -sSf https://sh.rustup.rs \
        | sh -s -- -y --no-modify-path --profile minimal \
                   --default-toolchain "$TOOLCHAIN"
fi

"$RUSTUP" toolchain list | grep -q "^${TOOLCHAIN}-" \
    || "$RUSTUP" toolchain install "$TOOLCHAIN" --profile minimal

installed="$("$RUSTUP" target list --toolchain "$TOOLCHAIN" --installed)"
missing=""
for t in $TARGETS; do
    printf '%s\n' "$installed" | grep -qx "$t" || missing="$missing $t"
done
[ -z "$missing" ] || "$RUSTUP" target add --toolchain "$TOOLCHAIN" $missing

echo "rust $TOOLCHAIN ready in $RUSTUP_HOME (targets:$TARGETS)"
