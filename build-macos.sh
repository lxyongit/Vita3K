#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
cd "$script_dir"

source .ci/common.sh

CONFIG="Release"
PRESET=""
PLATFORM=""
OUTPUT_DIR=""
QT_ROOT="${Qt6_ROOT:-${QT6_ROOT:-}}"
DISABLE_DISCORD="true"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --preset)
            [[ $# -ge 2 ]] || { echo "Missing value for --preset" >&2; exit 1; }
            PRESET="$2"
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
        --qt-root)
            [[ $# -ge 2 ]] || { echo "Missing value for --qt-root" >&2; exit 1; }
            QT_ROOT="$2"
            shift 2
            ;;
        --disable-discord)
            DISABLE_DISCORD="true"
            shift
            ;;
        --enable-discord)
            DISABLE_DISCORD="false"
            shift
            ;;
        *)
            echo "Unknown argument: $1" >&2
            exit 1
            ;;
    esac
done

if [[ -z "$PRESET" ]]; then
    case "$(uname -m)" in
        arm64|aarch64)
            PRESET="ci-macos-arm64"
            PLATFORM="macos-arm64"
            ;;
        x86_64|amd64)
            PRESET="ci-macos-x64"
            PLATFORM="macos-x64"
            ;;
        *)
            echo "Unsupported macOS architecture: $(uname -m)" >&2
            exit 1
            ;;
    esac
else
    case "$PRESET" in
        *arm64*) PLATFORM="macos-arm64" ;;
        *x64*) PLATFORM="macos-x64" ;;
        *)
            echo "Cannot infer macOS platform from preset '$PRESET'; use a preset containing x64 or arm64." >&2
            exit 1
            ;;
    esac
fi

qt_config_file() {
    printf '%s/lib/cmake/Qt6/Qt6Config.cmake' "$1"
}

if [[ -z "$QT_ROOT" || ! -f "$(qt_config_file "$QT_ROOT")" ]]; then
    qt_candidates=()

    if command -v brew >/dev/null 2>&1; then
        qtbase_prefix="$(brew --prefix qtbase 2>/dev/null || true)"
        qt_prefix="$(brew --prefix qt 2>/dev/null || true)"
        [[ -n "$qtbase_prefix" ]] && qt_candidates+=("$qtbase_prefix")
        [[ -n "$qt_prefix" ]] && qt_candidates+=("$qt_prefix")
    fi

    qt_candidates+=(
        "/opt/homebrew/opt/qtbase"
        "/opt/homebrew/opt/qt"
        "/usr/local/opt/qtbase"
        "/usr/local/opt/qt"
    )

    for candidate in "${qt_candidates[@]}"; do
        if [[ -f "$(qt_config_file "$candidate")" ]]; then
            QT_ROOT="$candidate"
            break
        fi
    done
fi

if [[ -z "$QT_ROOT" || ! -f "$(qt_config_file "$QT_ROOT")" ]]; then
    echo "Qt6 development files were not found." >&2
    echo "Install Qt6 first, for example: brew install qt" >&2
    echo "Then run: $0 --qt-root \"\$(brew --prefix qtbase)\"" >&2
    exit 1
fi

export Qt6_ROOT="$QT_ROOT"
qt_prefixes=("$QT_ROOT")
if command -v brew >/dev/null 2>&1; then
    for formula in qt qttools qtsvg qtmultimedia; do
        qt_formula_prefix="$(brew --prefix "$formula" 2>/dev/null || true)"
        if [[ -n "$qt_formula_prefix" ]]; then
            already_added="false"
            for prefix in "${qt_prefixes[@]}"; do
                if [[ "$prefix" == "$qt_formula_prefix" ]]; then
                    already_added="true"
                    break
                fi
            done
            if [[ "$already_added" == "false" ]]; then
                qt_prefixes+=("$qt_formula_prefix")
            fi
        fi
    done
fi

qt_prefix_path=""
cmake_prefix_path=""
for prefix in "${qt_prefixes[@]}"; do
    [[ -z "$qt_prefix_path" ]] || qt_prefix_path=":$qt_prefix_path"
    qt_prefix_path="${prefix}${qt_prefix_path}"
    [[ -z "$cmake_prefix_path" ]] || cmake_prefix_path=";${cmake_prefix_path}"
    cmake_prefix_path="${prefix}${cmake_prefix_path}"
done
if [[ -n "${CMAKE_PREFIX_PATH:-}" ]]; then
    qt_prefix_path="$qt_prefix_path:$CMAKE_PREFIX_PATH"
    cmake_prefix_path="$cmake_prefix_path;$CMAKE_PREFIX_PATH"
fi
export CMAKE_PREFIX_PATH="$qt_prefix_path"

echo "Using Qt6: $Qt6_ROOT"

discord_zip="build/$PRESET/external/discord_game_sdk.zip"
if [[ -f "$discord_zip" && ! -s "$discord_zip" ]]; then
    echo "Removing incomplete Discord SDK archive: $discord_zip"
    rm -f "$discord_zip"
fi

if [[ -z "$OUTPUT_DIR" ]]; then
    OUTPUT_DIR="artifacts/vita3k-$(git_short_sha)-${PLATFORM}"
fi

echo "Configuring with preset: $PRESET"
# Homebrew installs optional Qt modules (for example qtsvg and qttools) under
# separate prefixes. Qt 6.11 searches those only through its own additional
# package path, not through CMAKE_PREFIX_PATH.
cmake_args=(
    -DQt6_ROOT="$Qt6_ROOT"
    "-DCMAKE_PREFIX_PATH=$cmake_prefix_path"
    "-DQT_ADDITIONAL_PACKAGES_PREFIX_PATH=$cmake_prefix_path"
)
if [[ "$DISABLE_DISCORD" == "true" ]]; then
    cmake_args+=(-DUSE_DISCORD_RICH_PRESENCE=OFF)
    echo "Discord Rich Presence: disabled"
fi
cmake --preset "$PRESET" "${cmake_args[@]}"

echo "Building configuration: $CONFIG"
cmake --build "build/$PRESET" --config "$CONFIG"

echo "Packaging: $OUTPUT_DIR"
bash .ci/package-desktop.sh \
    --platform "$PLATFORM" \
    --preset "$PRESET" \
    --config "$CONFIG" \
    --output-dir "$OUTPUT_DIR"

echo "macOS package created in: $OUTPUT_DIR"
