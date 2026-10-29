#!/usr/bin/env bash
#
# Uploads the build's dSYMs to Sentry (org synonym-52, project pubky-app-ios) so crash reports from Release builds
# arrive with readable stack traces. Run by the app target's "Upload dSYMs to Sentry" build phase (project.yml); does
# nothing outside Release builds.
#
# Never fails the build: without sentry-cli or a token it prints an Xcode warning and skips, and a failed upload is a
# warning too. The dSYMs stay in the archive, so a skipped upload can be done later with the command in the warning.
#
# One-time setup on the Mac that archives the app:
#   brew install getsentry/tools/sentry-cli
#   sentry-cli login    # paste an organization auth token (Sentry > Settings > Auth Tokens); saved to ~/.sentryclirc
#
# A SENTRY_AUTH_TOKEN in the environment, or a git-ignored .sentryclirc at the repository root, works as well.
#
set -uo pipefail

[[ "${CONFIGURATION:-}" == "Release" ]] || exit 0

# Xcode runs build phases with a minimal PATH.
export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"

ORG="synonym-52"
PROJECT="pubky-app-ios"
DSYMS="${DWARF_DSYM_FOLDER_PATH:?not run by Xcode}"
MANUAL="sentry-cli debug-files upload --org $ORG --project $PROJECT --include-sources \"$DSYMS\""

if ! command -v sentry-cli >/dev/null 2>&1; then
  echo "warning: sentry-cli is not installed, so the dSYMs were not uploaded to Sentry. Install it with 'brew install getsentry/tools/sentry-cli' (see scripts/upload-dsyms-to-sentry.sh)."
  exit 0
fi

if ! sentry-cli info --config-status-json --no-defaults 2>/dev/null | grep -q '"successful": true'; then
  echo "warning: sentry-cli has no working auth token, so the dSYMs were not uploaded to Sentry. Run 'sentry-cli login' once (see scripts/upload-dsyms-to-sentry.sh), then upload this build's with: $MANUAL"
  exit 0
fi

if ! sentry-cli debug-files upload --org "$ORG" --project "$PROJECT" --include-sources "$DSYMS"; then
  echo "warning: uploading the dSYMs to Sentry failed. Retry with: $MANUAL"
fi
exit 0
