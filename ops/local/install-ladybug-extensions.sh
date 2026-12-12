#!/usr/bin/env bash
set -euo pipefail

destination="${1:?Usage: install-ladybug-extensions.sh <extension-directory>}"
version=0.23.0
case "$(uname -s)/$(uname -m)" in
  Linux/x86_64)
    platform=linux_amd64
    fts_sha=a877c7c48f8402f0f1120c9d03b1590de5f06eb42ef1fd2a154dd00f3d964b2d
    vector_sha=98bd6fba57c042295f41560c9a6b551db463e4287d881b7cc6f06f2311b5803b
    ;;
  Linux/aarch64)
    platform=linux_arm64
    fts_sha=7b4ea43cb0d34e11e39a4a1677ad9d6dd744e0fb876f5a75b63d53fb8a6f88b9
    vector_sha=5620551a09f5941a62fdfece02a42dca5c4c190962e25a6e5592dcfb384432a9
    ;;
  MINGW*/x86_64|MSYS*/x86_64)
    platform=win_amd64
    fts_sha=f6e06e6bcc32345a286a8cee014a868a3d01bf802579bd4bc744c1eba544c33b
    vector_sha=066bd5b9703f3a1733eff6f377e1e884303166c97cd0e12bd4d8b19472025c9e
    ;;
  *)
    printf 'Unsupported platform. Install LadybugDB %s FTS and VECTOR for your platform.\n' "$version" >&2
    exit 1
    ;;
esac

mkdir -p -- "$destination"
scratch="$(mktemp -d "$destination/.download.XXXXXXXX")"
install_extension() {
  local extension="$1" hash="$2" file="lib$1.lbug_extension"
  if printf '%s  %s\n' "$hash" "$destination/$file" | sha256sum --check --status 2>/dev/null; then
    return
  fi
  curl --fail --silent --show-error --location --retry 3 --max-time 180 \
    "https://extension.ladybugdb.com/v$version/$platform/$extension/$file" --output "$scratch/$file"
  printf '%s  %s\n' "$hash" "$scratch/$file" | sha256sum --check
  chmod 644 "$scratch/$file"
  mv -f -- "$scratch/$file" "$destination/$file"
}

trap 'rm -f -- "$scratch/libfts.lbug_extension" "$scratch/libvector.lbug_extension"; rmdir -- "$scratch"' EXIT
install_extension fts "$fts_sha"
install_extension vector "$vector_sha"
