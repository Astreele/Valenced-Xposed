#!/usr/bin/env bash
# Downloads valenced.bundle, manifest.json and the pinned Discord target from a Valenced release
# into the module assets.
set -euo pipefail

TAG="${1:-latest}"
REPO="${VALENCED_REPO:-Valenced/valenced}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ASSETS="$ROOT/app/src/main/assets"
BASE="https://github.com/$REPO/releases"

if [[ "$TAG" == "latest" ]]; then
  URL="$BASE/latest/download"
else
  URL="$BASE/download/$TAG"
fi

mkdir -p "$ASSETS"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

echo "Downloading Valenced $TAG bundle from $URL"
curl -fL --retry 3 -o "$tmp/valenced.bundle" "$URL/valenced.bundle"
curl -fL --retry 3 -o "$tmp/manifest.json" "$URL/manifest.json"
curl -fL --retry 3 -o "$tmp/valenced.reseam" "$URL/valenced.reseam"

# Sanity check the manifest and derive the pinned Discord version from the release's reseam.
python3 - "$tmp/manifest.json" "$tmp/valenced.reseam" "$tmp/release-target.json" <<'PY'
import json, re, sys, zipfile

manifest_path, reseam_path, target_path = sys.argv[1:4]

with open(manifest_path, encoding="utf-8") as f:
    manifest = json.load(f)
assert manifest.get("format") == 1, "unexpected bundle manifest format"
assert manifest.get("plugins"), "bundle manifest has no plugins"
version = manifest["version"]
print("bundle manifest version:", version)

with zipfile.ZipFile(reseam_path) as z:
    toml = z.read("manifest.toml").decode("utf-8")

match = re.search(
    r'package\s*=\s*"com\.discord"\s*\n\s*versions\s*=\s*\["([^"]+)"\]',
    toml,
)
assert match, "no com.discord version in the release manifest"
target_name = match.group(1)

vm = re.fullmatch(r"(\d+)\.(\d+) - (Stable|Beta|Alpha)", target_name)
assert vm, f"unrecognized Discord version: {target_name}"
major, minor, channel = int(vm.group(1)), int(vm.group(2)), vm.group(3)
target_code = int(f"{major}{ {'Stable': 0, 'Beta': 1, 'Alpha': 2}[channel] }{minor:02d}")
print("Discord target:", target_name, target_code)

with open(target_path, "w", encoding="utf-8") as f:
    json.dump(
        {
            "version": version,
            "targetName": target_name,
            "targetCode": target_code,
            "fetchedAt": 0,
        },
        f,
        separators=(",", ":"),
    )
    f.write("\n")
PY

test "$(stat -c%s "$tmp/valenced.bundle")" -gt 100000

cp "$tmp/valenced.bundle" "$ASSETS/valenced.bundle"
cp "$tmp/manifest.json" "$ASSETS/manifest.json"
cp "$tmp/release-target.json" "$ASSETS/release-target.json"

echo "Updated:"
sha256sum "$ASSETS/valenced.bundle" "$ASSETS/manifest.json"
cat "$ASSETS/release-target.json"
