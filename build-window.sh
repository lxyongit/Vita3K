#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
cd "$script_dir"

source .ci/common.sh

CONFIG="Release"
PRESET="ci-windows-msvc"
PLATFORM="windows-x64"
OUTPUT_DIR=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        --preset)
            [[ $# -ge 2 ]] || { echo "Missing value for --preset" >&2; exit 1; }
            PRESET="$2"
            shift 2
            ;;
        --platform)
            [[ $# -ge 2 ]] || { echo "Missing value for --platform" >&2; exit 1; }
            PLATFORM="$2"
            shift 2
            ;;
        --config)
            [[ $# -ge 2 ]] || { echo "Missing value for --config" >&2; exit 1; }
            CONFIG="$2"
            shift 2
            ;;
        --output-dir)
            [[ $# -ge 2 ]] || { echo "Missing value for --output-dir" >&2; exit 1; }
            OUTPUT_DIR="$2"
            shift 2
            ;;
        *)
            echo "Unknown argument: $1" >&2
            exit 1
            ;;
    esac
done

case "$PRESET" in
    *msys2*)
        if [[ "$PLATFORM" == "windows-x64" ]]; then
            PLATFORM="windows-arm64"
        fi
        ;;
    *)
        if [[ "$PLATFORM" == "windows-arm64" ]]; then
            echo "The MSYS2 preset is required for windows-arm64." >&2
            exit 1
        fi
        ;;
esac

case "$PLATFORM" in
    windows-x64|windows-arm64) ;;
    *)
        echo "Unsupported Windows platform: $PLATFORM" >&2
        exit 1
        ;;
esac

if [[ -z "$OUTPUT_DIR" ]]; then
    OUTPUT_DIR="artifacts/vita3k-$(git_short_sha)-${PLATFORM}"
fi

echo "Configuring and building with preset: $PRESET"
if [[ "$PRESET" == *msys2* ]]; then
    bash .ci/build-windows-msys2.sh \
        --preset "$PRESET" \
        --config "$CONFIG"
else
    bash .ci/build-desktop.sh \
        --preset "$PRESET" \
        --config "$CONFIG" \
        --skip-tests
fi

echo "Packaging: $OUTPUT_DIR"
bash .ci/package-desktop.sh \
    --platform "$PLATFORM" \
    --preset "$PRESET" \
    --config "$CONFIG" \
    --output-dir "$OUTPUT_DIR"

echo "Windows package created in: $OUTPUT_DIR"
