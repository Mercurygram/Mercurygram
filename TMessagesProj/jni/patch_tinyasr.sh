#!/bin/bash
set -e

LOCK=tinyasr/Cargo.lock

# Idempotency: a lock file already in place is left alone.
[ -f "$LOCK" ] && exit 0

# prebuild/build_tinyasr.sh runs cargo with --locked, but the tinyasr
# repository gitignores Cargo.lock, so a fresh checkout has none and cargo
# refuses to create it ("cannot create the lock file ... because --locked was
# passed"). Upstream builds from a tree that already has one. The crate has no
# dependencies, so the lock file only names the crate itself; install the one
# kept here instead of dropping --locked from upstream's script.
cp patches/tinyasr/Cargo.lock "$LOCK"

echo "tinyasr: Cargo.lock installed"
