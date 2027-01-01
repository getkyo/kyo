#!/bin/bash
# Full clean rebuild for kyo-ffi Native integration tests.
# Required when codegen changes need to propagate through the sbt plugin's bundled classloader.
#
# Build chain: kyo-ffi (shared API) → codegen → plugin (bundles codegen) → meta-build → IT codegen
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

echo "==> Step 1: Clean + rebuild kyo-ffi + codegen + plugin..."
scripts/sbt.sh compile \
    'kyo-ffiNative/clean' \
    'kyo-ffi-codegen/clean' \
    'kyo-ffi-plugin/clean' \
    'kyo-ffiNative/compile' \
    'kyo-ffi-plugin/package' \
    2>&1 | tail -5

echo "==> Step 2: Clear meta-build cache + IT Native target..."
rm -rf project/target target/out/native*/scala-*/kyo-ffi-it kyo-ffi/it/native/target

echo "==> Step 3: Run Native IT tests (fresh sbt picks up new plugin)..."
scripts/sbt.sh run 'kyo-ffi-itNative/test'
