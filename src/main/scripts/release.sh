#!/usr/bin/env bash
# Makes a draft release on GitHub, for the release workflows of the engine and the plugins:
#
#   release.sh check                                  stop early: branch, signing key, unfinished drafts
#   release.sh publishComponent <jar>                 the engine or a plugin
#   release.sh publishRule <ruleset.json> [options]   only a ruleset; options as in Publisher.java
#
# With the path of the installer in INSTALLER, publishComponent adds it to the release. A release of only a ruleset takes over the
# installer of the one before, because players download it from the latest release.
#
# Nobody sees a draft until you publish it on GitHub, and then all its files are there at once. Needs the engine jar in
# target/, the GitHub CLI, and in the environment GH_TOKEN, GH_REPO, GITHUB_REF, GITHUB_SHA and
# BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY.
set -euo pipefail

stop() {
  echo "::error::$1"
  exit 1
}

command="$1"
shift
engine="$(cd "$(dirname "$0")/../../.." && pwd)"

[ "$GITHUB_REF" = refs/heads/main ] || stop "releases are only made from main, not from $GITHUB_REF"
[ -n "${BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY:-}" ] ||
  stop "the Actions secret BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY is not set; see docs/RULESET_RELEASE.md of the engine"

releases="$(gh release list --limit 1000 --json tagName,isDraft,isLatest \
  --jq '.[] | "\(.tagName) \(if .isDraft then "draft" elif .isLatest then "latest" else "older" end)"')"
# Two drafts would both start from the same manifest, and the second would undo the first.
draft="$(awk '$2 == "draft" { print $1; exit }' <<<"$releases")"
[ -z "$draft" ] || stop "there is a draft release already, $draft; publish or delete it first"
[ "$command" != check ] || exit 0
installer="${INSTALLER:-}"
[ -z "$installer" ] || [ -s "$installer" ] || stop "there is no installer at $installer"

work="$PWD/target/release"
rm -rf "$work"
mkdir -p "$work/current"
current=()
if [ -n "$releases" ]; then
  latest="$(awk '$2 == "latest" { print $1; exit }' <<<"$releases")"
  [ -n "$latest" ] || stop "there are releases, but none is the latest; clients cannot find any"
  gh release download "$latest" --pattern manifest.json --pattern manifest.json.sig --dir "$work/current"
  if [ "$command" = publishRule ]; then
    setup=BetterJagexLauncherSetup.exe
    if gh release view "$latest" --json assets --jq '.assets[].name' | tr -d '\r' | grep -x "$setup" >/dev/null; then
      gh release download "$latest" --pattern "$setup" --dir "$work/installer"
      installer="$work/installer/$setup"
    fi
  fi
  current=("--current=target/release/current")
fi

# The addresses of the files contain the tag, which follows from the version in the file. So prepare it once to get the tag.
prepare() {
  java -jar "$(ls "$engine"/target/launcher-patcher-*.jar)" "$command" "$1" "$2" "${@:3}" ${current[@]+"${current[@]}"}
}
file="$1"
shift
tag="$(prepare "$file" target/release/trial "$@" | tr -d '\r' | sed -n 's/^publish: tag=//p')"
[ -n "$tag" ] || stop "could not prepare the release"
exists="$(gh api "repos/$GH_REPO/git/matching-refs/tags/$tag" --jq '.[].ref')"
! grep -qx "refs/tags/$tag" <<<"$exists" || stop "$tag exists already; raise the version first"
prepare "$file" target/release/files "$@" "--base-url=https://github.com/$GH_REPO/releases/download/$tag"

gh release create "$tag" target/release/files/* ${installer:+"$installer"} --draft --target "$GITHUB_SHA" --title "$tag" \
  --notes "Prepared by the release workflow. Before you publish it: keep \"Set as the latest release\" on, because that is where clients look."
echo "The draft $tag is ready. Nobody sees it until you publish it: https://github.com/$GH_REPO/releases" |
  tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
