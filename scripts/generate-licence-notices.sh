#!/usr/bin/env bash
#
# Regenerates the third-party licence notices from pinned inputs. Idempotent: a second run gives no diff.
#
# Outputs:
#   PubkyApp/Resources/Settings.bundle   iOS Settings > Pubky > Acknowledgements: Root.plist and LicensePlist's plists
#   THIRD_PARTY_NOTICES.md               the same entries as text
#
# Inputs:
#   - The Rust crates of PubkyAppSpecsKit (rust/pubky-app-specs-ffi/Cargo.lock), read by cargo-about with
#     scripts/licences/about.toml and about.hbs. One entry per licence.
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
#
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CONFIG_DIR="$REPO_ROOT/scripts/licences"
BUNDLE="$REPO_ROOT/PubkyApp/Resources/Settings.bundle"
NOTICES="$REPO_ROOT/THIRD_PARTY_NOTICES.md"
RESOLVED="$REPO_ROOT/PubkyApp.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved"
KIT="pubky-app-specs-ffi"
PREFIX="com.mono0926.LicensePlist"

while [[ $# -gt 0 ]]; do
  case "$1" in
    -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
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

# $1 = the crate's Cargo.toml. Writes one text per licence into $MANUAL/rust-$KIT-<SPDX id>.txt and the crate count into
# $SCRATCH/$KIT.crates.
rust_notices() {
  local manifest="$1" out="$SCRATCH/$KIT.about" log="$SCRATCH/$KIT.log"
  say "cargo-about: $KIT"
  # Download every crate of the lock first, so cargo-about runs offline and reads only the published crates.
  cargo fetch --locked --quiet --manifest-path "$manifest"
  if ! cargo about --color never generate --frozen --fail --config "$CONFIG_DIR/about.toml" \
      --manifest-path "$manifest" --output-file "$out" "$CONFIG_DIR/about.hbs" 2> "$log"; then
    cat "$log" >&2
    fail "cargo-about failed for $KIT"
  fi
  # A crate it could not classify, or a clarification whose checksum no longer matches, is only a warning there.
  if grep -E '\[(WARN|ERROR)\]' "$log" >&2; then
    fail "cargo-about warned for $KIT; clarify the crate in scripts/licences/about.toml"
  fi
  # Some crates ship CRLF licence files; the outputs keep LF only, as git stores them (.gitattributes).
  awk -v dir="$MANUAL" -v kit="$KIT" -v count="$SCRATCH/$KIT.crates" '
    /^%%crates%% / { print $2 > count; next }
    /^%%licence%% / { if (file != "") close(file); file = dir "/rust-" kit "-" $2 ".txt"; next }
    file != "" { sub(/\r$/, ""); print > file }
  ' "$out"
}

rust_notices "$REPO_ROOT/rust/pubky-app-specs-ffi/Cargo.toml"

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
  for file in "$MANUAL/rust-$KIT-"*.txt; do
    id="$(basename "$file" .txt)"
    id="${id#rust-"$KIT"-}"
    echo "  - name: \"Rust crates in $KIT ($id)\""
    echo "    file: \"manual/$(basename "$file")\""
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
specs_crates="$(cat "$SCRATCH/$KIT.crates")"
packages="$(jq -r '.pins[] | "  - \(.location | sub("^https://github.com/[^/]+/"; "") | sub("\\.git$"; "")) \(.state.version), \(.location)"' "$RESOLVED")"

{
  cat <<EOF
# Third-party notices

<!-- Generated by scripts/generate-licence-notices.sh; edit the script or scripts/licences/, not this file. -->

The app ships third-party open-source code and assets, and their notices go with it: iOS Settings > Pubky >
Acknowledgements shows the entries below (\`PubkyApp/Resources/Settings.bundle\`). Both are generated from the pinned
inputs by \`scripts/generate-licence-notices.sh\`, with cargo-about $ABOUT_VERSION and LicensePlist $PLIST_VERSION.

- **PubkyAppSpecsKit**: a dynamic framework that \`scripts/bootstrap.sh\` builds from \`rust/pubky-app-specs-ffi/\` over
  the published \`pubky-app-specs\`, \`pubky-social-specs\` and \`pubky\` crates. Its $specs_crates Rust crates
  (\`rust/pubky-app-specs-ffi/Cargo.lock\`, iOS targets, without build and dev dependencies) are under "Rust crates in
  pubky-app-specs-ffi", one entry per licence.
- **Swift packages**, linked from source and pinned exactly in \`project.yml\` (\`Package.resolved\`):
$packages

  PhoneNumberKit's metadata is derived from Google's libphonenumber (Apache License 2.0).
- **Lucide** icons in the asset catalogue (\`scripts/import-lucide-icons.mjs\`), from lucide-react: ISC, with an MIT
  part for the icons derived from Feather.
- **Inter Tight** fonts in \`PubkyApp/Resources/Fonts\`: SIL Open Font License 1.1.

The Pubky Ring logo, the Bitkit logo, the Synonym and Tether logos, the X logo and the App Store badge are trademarks of their owners, not open-source licences: they have no entry.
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
licences="$(cd "$MANUAL" && ls rust-"$KIT"-*.txt | sed "s/^rust-$KIT-//; s/\.txt$//" | paste -sd, -)"
texts="$(cat "$MANUAL"/rust-"$KIT"-*.txt | grep -c '^Used by: ')"
say "$KIT: $(cat "$SCRATCH/$KIT.crates") crates, $texts licence texts, licences $licences"
say "wrote $entries entries to ${BUNDLE#"$REPO_ROOT"/} and ${NOTICES#"$REPO_ROOT"/}"
