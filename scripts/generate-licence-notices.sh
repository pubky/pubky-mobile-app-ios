#!/usr/bin/env bash
#
# Regenerates the third-party licence notices from pinned inputs. Idempotent: a second run gives no diff.
#
# Outputs:
#   PubkyApp/Resources/Settings.bundle   iOS Settings > Pubky > Acknowledgements: Root.plist and LicensePlist's plists
#   THIRD_PARTY_NOTICES.md               the same entries as text
#
# Inputs:
#   - The Rust crates of both vendored kits, read by cargo-about with scripts/licences/about.toml and about.hbs:
#     rust/pubky-app-specs-ffi/Cargo.lock (PubkyAppSpecsKit) and pubky-core-ffi's Cargo.lock at the revision in
#     Dependencies.lock (PubkyCoreKit), cloned into a scratch directory. One entry per licence and kit.
#   - The Swift packages pinned in PubkyApp.xcodeproj's Package.resolved, read by LicensePlist from checkouts of the
#     pinned revisions.
#   - Lucide (scripts/licences/lucide-LICENSE.txt, lucide-react's LICENSE) and Inter Tight
#     (PubkyApp/Resources/Fonts/OFL.txt), as LicensePlist manual entries, like the Rust licences.
#
# Requirements: cargo-about (cargo install --locked cargo-about --features cli), LicensePlist
# (brew install licenseplist), Rust, jq, git, plutil, and the network (crates.io and GitHub).
#
# Usage:
#   scripts/generate-licence-notices.sh
#   scripts/generate-licence-notices.sh --from-local DIR   # clone pubky-core-ffi from a local checkout, not GitHub
#
# Environment:
#   PUBKY_CORE_FFI_LOCAL   same as --from-local
#
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CONFIG_DIR="$REPO_ROOT/scripts/licences"
BUNDLE="$REPO_ROOT/PubkyApp/Resources/Settings.bundle"
NOTICES="$REPO_ROOT/THIRD_PARTY_NOTICES.md"
LOCK_FILE="$REPO_ROOT/Dependencies.lock"
RESOLVED="$REPO_ROOT/PubkyApp.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved"
CORE_FFI_URL="https://github.com/pubky/pubky-core-ffi"
PREFIX="com.mono0926.LicensePlist"

LOCAL_CHECKOUT="${PUBKY_CORE_FFI_LOCAL:-}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --from-local) LOCAL_CHECKOUT="$2"; shift 2 ;;
    -h|--help) sed -n '2,26p' "$0"; exit 0 ;;
    *) echo "generate-licence-notices: unknown argument '$1'" >&2; exit 2 ;;
  esac
done

fail() { echo "generate-licence-notices: $*" >&2; exit 1; }
say() { echo "generate-licence-notices: $*"; }

for tool in cargo cargo-about license-plist jq git plutil; do
  command -v "$tool" >/dev/null 2>&1 || fail "$tool not found (see the requirements at the top of this script)"
done
ABOUT_VERSION="$(cargo about --version | awk '{ print $2 }')"
PLIST_VERSION="$(license-plist --version)"
say "cargo-about $ABOUT_VERSION, LicensePlist $PLIST_VERSION"

REVISION="$(awk '$1 == "revision" { print $2 }' "$LOCK_FILE")"
[[ "$REVISION" =~ ^[0-9a-f]{40}$ ]] || fail "Dependencies.lock has no valid 'revision <sha1>' line"
[[ -f "$RESOLVED" ]] || fail "missing $RESOLVED (run xcodegen generate)"

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/licence-notices.XXXXXX")"
trap 'rm -rf "$SCRATCH"' EXIT
MANUAL="$SCRATCH/licenseplist/manual"
mkdir -p "$MANUAL"

# Shallow checkout of one commit: $1 = repository URL or path, $2 = revision, $3 = destination.
checkout() {
  git init --quiet "$3"
  git -C "$3" fetch --quiet --depth 1 "$1" "$2"
  git -C "$3" -c advice.detachedHead=false checkout --quiet FETCH_HEAD
  [[ "$(git -C "$3" rev-parse HEAD)" == "$2" ]] || fail "$1 did not check out at $2"
}

# --- Rust crates ------------------------------------------------------------------------------------------------

CORE_FFI="$SCRATCH/pubky-core-ffi"
if [[ -n "$LOCAL_CHECKOUT" ]]; then
  say "pubky-core-ffi @ $REVISION from $LOCAL_CHECKOUT"
  # A fresh clone, so the local checkout is left as it is.
  git clone --quiet --no-checkout "$LOCAL_CHECKOUT" "$CORE_FFI"
  git -C "$CORE_FFI" -c advice.detachedHead=false checkout --quiet "$REVISION"
else
  say "pubky-core-ffi @ $REVISION from $CORE_FFI_URL"
  checkout "$CORE_FFI_URL" "$REVISION" "$CORE_FFI"
fi

# $1 = kit name (pubky-core-ffi or pubky-app-specs-ffi), $2 = its Cargo.toml. Writes one text per licence into
# $MANUAL/rust-<kit>-<SPDX id>.txt and the crate count into $SCRATCH/<kit>.crates.
rust_notices() {
  local kit="$1" manifest="$2" out="$SCRATCH/$1.about" log="$SCRATCH/$1.log"
  say "cargo-about: $kit"
  # Download every crate of the lock first, so cargo-about runs offline and reads only the published crates.
  cargo fetch --locked --quiet --manifest-path "$manifest"
  if ! cargo about --color never generate --frozen --fail --config "$CONFIG_DIR/about.toml" \
      --manifest-path "$manifest" --output-file "$out" "$CONFIG_DIR/about.hbs" 2> "$log"; then
    cat "$log" >&2
    fail "cargo-about failed for $kit"
  fi
  # A crate it could not classify, or a clarification whose checksum no longer matches, is only a warning there.
  if grep -E '\[(WARN|ERROR)\]' "$log" >&2; then
    fail "cargo-about warned for $kit; clarify the crate in scripts/licences/about.toml"
  fi
  # Some crates ship CRLF licence files; the outputs keep LF only, as git stores them (.gitattributes).
  awk -v dir="$MANUAL" -v kit="$kit" -v count="$SCRATCH/$kit.crates" '
    /^%%crates%% / { print $2 > count; next }
    /^%%licence%% / { if (file != "") close(file); file = dir "/rust-" kit "-" $2 ".txt"; next }
    file != "" { sub(/\r$/, ""); print > file }
  ' "$out"
}

rust_notices pubky-core-ffi "$CORE_FFI/Cargo.toml"
rust_notices pubky-app-specs-ffi "$REPO_ROOT/rust/pubky-app-specs-ffi/Cargo.toml"

# --- Swift packages -----------------------------------------------------------------------------------------------

# LicensePlist reads each package's LICENSE from <dir>/checkouts/<repository name>, the layout of
# xcodebuild -clonedSourcePackagesDirPath.
PACKAGES="$SCRATCH/SourcePackages"
while IFS=$'\t' read -r location revision; do
  name="$(basename "$location" .git)"
  say "Swift package $name @ $revision"
  checkout "$location" "$revision" "$PACKAGES/checkouts/$name"
done < <(jq -r '.pins[] | select(.kind == "remoteSourceControl") | [.location, .state.revision] | @tsv' "$RESOLVED")

# --- LicensePlist ---------------------------------------------------------------------------------------------------

cp "$CONFIG_DIR/lucide-LICENSE.txt" "$MANUAL/lucide.txt"
cp "$REPO_ROOT/PubkyApp/Resources/Fonts/OFL.txt" "$MANUAL/inter-tight.txt"

LP_CONFIG="$SCRATCH/licenseplist/license_plist.yml"
{
  echo "# Generated by scripts/generate-licence-notices.sh. Paths are relative to this file."
  echo "manual:"
  echo "  - name: \"Lucide\""
  echo "    source: \"https://github.com/lucide-icons/lucide\""
  echo "    file: \"manual/lucide.txt\""
  echo "  - name: \"Inter Tight\""
  echo "    source: \"https://github.com/rsms/inter-tight\""
  echo "    file: \"manual/inter-tight.txt\""
  for kit in pubky-core-ffi pubky-app-specs-ffi; do
    for file in "$MANUAL/rust-$kit-"*.txt; do
      id="$(basename "$file" .txt)"
      id="${id#rust-"$kit"-}"
      echo "  - name: \"Rust crates in $kit ($id)\""
      echo "    file: \"manual/$(basename "$file")\""
    done
  done
} > "$LP_CONFIG"

say "LicensePlist"
license-plist \
  --root-path "$REPO_ROOT" \
  --config-path "$LP_CONFIG" \
  --xcodeproj-path "$REPO_ROOT/PubkyApp.xcodeproj" \
  --package-sources-path "$PACKAGES" \
  --output-path "$SCRATCH/Settings.bundle" \
  --add-version-numbers \
  --sandbox-mode \
  --force \
  --fail-if-missing-license \
  --suppress-opening-directory \
  --silence-mode \
  --no-color

# The bundle holds exactly this run's entries; LicensePlist's cache file (latest_result.txt) is not shipped.
rm -rf "$BUNDLE"
mkdir -p "$BUNDLE"
cp -R "$SCRATCH/Settings.bundle/$PREFIX" "$SCRATCH/Settings.bundle/$PREFIX.plist" "$BUNDLE/"
cat > "$BUNDLE/Root.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>PreferenceSpecifiers</key>
	<array>
		<dict>
			<key>File</key>
			<string>$PREFIX</string>
			<key>Title</key>
			<string>Acknowledgements</string>
			<key>Type</key>
			<string>PSChildPaneSpecifier</string>
		</dict>
	</array>
</dict>
</plist>
EOF

# --- THIRD_PARTY_NOTICES.md -------------------------------------------------------------------------------------

plist_json() { plutil -convert json -o - "$1"; }
core_crates="$(cat "$SCRATCH/pubky-core-ffi.crates")"
specs_crates="$(cat "$SCRATCH/pubky-app-specs-ffi.crates")"
packages="$(jq -r '.pins[] | "  - \(.location | sub("^https://github.com/[^/]+/"; "") | sub("\\.git$"; "")) \(.state.version), \(.location)"' "$RESOLVED")"

{
  cat <<EOF
# Third-party notices

<!-- Generated by scripts/generate-licence-notices.sh; edit the script or scripts/licences/, not this file. -->

The app ships third-party open-source code and assets, and their notices go with it: iOS Settings > Pubky >
Acknowledgements shows the entries below (\`PubkyApp/Resources/Settings.bundle\`). Both are generated from the pinned
inputs by \`scripts/generate-licence-notices.sh\`, with cargo-about $ABOUT_VERSION and LicensePlist $PLIST_VERSION.

- **PubkyCoreKit**: prebuilt artifacts (static library, UniFFI bindings) of https://github.com/pubky/pubky-core-ffi at
  \`$REVISION\` (\`Dependencies.lock\`), fetched by \`scripts/bootstrap.sh\` and not committed.
  Its $core_crates Rust crates (that revision's \`Cargo.lock\`, iOS targets, without build and dev dependencies) are under
  "Rust crates in pubky-core-ffi", one entry per licence.
- **PubkyAppSpecsKit**: a dynamic framework that \`scripts/bootstrap.sh\` builds from \`rust/pubky-app-specs-ffi/\` over
  the published \`pubky-app-specs\` crate. Its $specs_crates Rust crates (\`rust/pubky-app-specs-ffi/Cargo.lock\`) are
  under "Rust crates in pubky-app-specs-ffi".
- **Swift packages**, linked from source and pinned exactly in \`project.yml\` (\`Package.resolved\`):
$packages

  PhoneNumberKit's metadata is derived from Google's libphonenumber (Apache License 2.0).
- **Lucide** icons in the asset catalogue (\`scripts/import-lucide-icons.mjs\`), from lucide-react: ISC, with an MIT
  part for the icons derived from Feather.
- **Inter Tight** fonts in \`PubkyApp/Resources/Fonts\`: SIL Open Font License 1.1.

The Pubky Ring logo and the App Store badge are trademarks of their owners, not open-source licences: they have no entry.
EOF
  while IFS=$'\t' read -r title file; do
    # LicensePlist splits a text into groups at its horizontal rules; joined back, it reads as one text again.
    body="$(plist_json "$BUNDLE/$file.plist" | jq -r '[.PreferenceSpecifiers[].FooterText] | join("\n\n")')"
    [[ "$body" != *"~~~"* ]] || fail "the text of $title contains ~~~, which would end its fence"
    printf '\n## %s\n\n~~~text\n%s\n~~~\n' "$title" "$body"
  done < <(plist_json "$BUNDLE/$PREFIX.plist" \
    | jq -r '.PreferenceSpecifiers[] | select(.Type == "PSChildPaneSpecifier") | [.Title, .File] | @tsv')
} > "$NOTICES"

entries="$(plist_json "$BUNDLE/$PREFIX.plist" | jq '[.PreferenceSpecifiers[] | select(.Type == "PSChildPaneSpecifier")] | length')"
for kit in pubky-core-ffi pubky-app-specs-ffi; do
  licences="$(cd "$MANUAL" && ls rust-"$kit"-*.txt | sed "s/^rust-$kit-//; s/\.txt$//" | paste -sd, -)"
  texts="$(cat "$MANUAL"/rust-"$kit"-*.txt | grep -c '^Used by: ')"
  say "$kit: $(cat "$SCRATCH/$kit.crates") crates, $texts licence texts, licences $licences"
done
say "wrote $entries entries to ${BUNDLE#"$REPO_ROOT"/} and ${NOTICES#"$REPO_ROOT"/}"
