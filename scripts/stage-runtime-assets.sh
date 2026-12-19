#!/usr/bin/env sh
# Stage the SHA-256-locked open-source runtime for :app (AgyDroid Studio) and
# :app-codex full (CodexDroid) only. Never stage anything for CodexDroid Remote.
# Never download or bundle closed-source `agy` or `codex` CLI binaries.
set -eu

REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
LOCK_FILE="$REPO_ROOT/config/upstream-assets.lock.env"

if [ ! -f "$LOCK_FILE" ]; then
    echo "ERROR: Missing lockfile: $LOCK_FILE" >&2
    exit 1
fi

# shellcheck disable=SC1090
. "$LOCK_FILE"

TMP_DIR="$REPO_ROOT/build/upstream-staging"
CURL_UA="Debian APT-HTTP/1.3 (AgyDroid Asset Stager)"
mkdir -p "$TMP_DIR"

verify_sha256() {
    file_path="$1"
    expected_hash="$2"
    label="$3"
    actual_hash=$(sha256sum "$file_path" | awk '{print $1}')
    if [ "$actual_hash" != "$expected_hash" ]; then
        echo "ERROR: SHA-256 mismatch for $label" >&2
        echo "  Expected: $expected_hash" >&2
        echo "  Actual:   $actual_hash" >&2
        rm -f "$file_path"
        exit 1
    fi
    echo "[OK] Verified $label ($actual_hash)"
}

fetch_verified() {
    url="$1"
    expected_sha="$2"
    out_file="$3"
    label="$4"
    if [ -f "$out_file" ]; then
        existing_sha=$(sha256sum "$out_file" | awk '{print $1}')
        if [ "$existing_sha" = "$expected_sha" ]; then
            echo "[CACHED] $label ($existing_sha)"
            return 0
        fi
    fi
    echo "==> Downloading $label..."
    curl -fsSL --proto '=https' --proto-redir '=https' -A "$CURL_UA" --retry 3 -o "$out_file.part" "$url"
    verify_sha256 "$out_file.part" "$expected_sha" "$label"
    mv -f "$out_file.part" "$out_file"
}

fetch_verified "$TERMUX_BOOTSTRAP_URL" "$TERMUX_BOOTSTRAP_SHA256" "$TMP_DIR/bootstrap-aarch64.zip" "bootstrap-aarch64.zip"

unzip -p "$TMP_DIR/bootstrap-aarch64.zip" etc/tls/cert.pem > "$TMP_DIR/cacert.pem"
verify_sha256 "$TMP_DIR/cacert.pem" "$CURL_CACERT_SHA256" "cacert.pem"

stage_deb_so() {
    deb_url="$1"
    deb_sha="$2"
    deb_name="$3"
    member_glob="$4"
    dest_so="$5"

    if [ -z "$deb_url" ] || [ -z "$deb_sha" ]; then
        echo "ERROR: Missing URL or SHA-256 for $deb_name" >&2
        exit 1
    fi
    fetch_verified "$deb_url" "$deb_sha" "$TMP_DIR/$deb_name" "$deb_name"
    EXTRACT_DIR="$TMP_DIR/extract-$deb_name"
    rm -rf "$EXTRACT_DIR"
    mkdir -p "$EXTRACT_DIR"
    (cd "$EXTRACT_DIR" && ar x "$TMP_DIR/$deb_name" && tar -xf data.tar.*)
    FOUND_SO=$(find "$EXTRACT_DIR" -type f -name "$member_glob" -print)
    if [ ! -f "$FOUND_SO" ]; then
        echo "ERROR: Expected exactly one $member_glob inside $deb_name" >&2
        exit 1
    fi
    cp -f "$FOUND_SO" "$TMP_DIR/$dest_so"
}

stage_deb_so "${TERMUX_PROOT_DEB_URL:-}" "${TERMUX_PROOT_DEB_SHA256:-}" "proot-aarch64.deb" "proot" "libproot.so"
cp -f "$TMP_DIR/extract-proot-aarch64.deb/data/data/com.termux/files/usr/libexec/proot/loader" "$TMP_DIR/libproot-loader.so"
stage_deb_so "${TERMUX_LIBTALLOC_DEB_URL:-}" "${TERMUX_LIBTALLOC_DEB_SHA256:-}" "libtalloc-aarch64.deb" "libtalloc.so*" "libtalloc.so"
stage_deb_so "${TERMUX_SHMEM_DEB_URL:-}" "${TERMUX_SHMEM_DEB_SHA256:-}" "libandroid-shmem-aarch64.deb" "libandroid-shmem.so*" "libandroid-shmem.so"

stage_file() {
    cp -f "$TMP_DIR/$1" "$2/$1.part"
    verify_sha256 "$2/$1.part" "$3" "$2/$1"
    mv -f "$2/$1.part" "$2/$1"
}

for target in "$REPO_ROOT/app/src/main" "$REPO_ROOT/app-codex/src/full"; do
    assets="$target/assets"
    libs="$target/jniLibs/arm64-v8a"
    mkdir -p "$assets" "$libs"
    stage_file bootstrap-aarch64.zip "$assets" "$TERMUX_BOOTSTRAP_SHA256"
    stage_file cacert.pem "$assets" "$CURL_CACERT_SHA256"
    stage_file libproot.so "$libs" "$TERMUX_PROOT_SO_SHA256"
    stage_file libproot-loader.so "$libs" "$TERMUX_PROOT_LOADER_SO_SHA256"
    stage_file libtalloc.so "$libs" "$TERMUX_LIBTALLOC_SO_SHA256"
    stage_file libandroid-shmem.so "$libs" "$TERMUX_SHMEM_SO_SHA256"

    if [ "${REQUIRE_NATIVE_SO:-false}" = "true" ]; then
        for required in "$assets/bootstrap-aarch64.zip" "$assets/cacert.pem" \
            "$libs/libproot.so" "$libs/libproot-loader.so" "$libs/libtalloc.so" "$libs/libandroid-shmem.so"; do
            if [ ! -s "$required" ]; then
                echo "ERROR: REQUIRE_NATIVE_SO=true but $required is missing or empty." >&2
                exit 1
            fi
        done
    fi
done

echo "==> Runtime asset staging completed successfully."
