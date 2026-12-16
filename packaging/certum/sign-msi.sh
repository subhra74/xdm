#!/usr/bin/env bash
#
# Signs the two MSIs of a "Binaries (Certum)" run with the Certum certificate and hands them to GitHub, which
# makes the release (.github/workflows/certum-release.yml). Only the MSIs travel through this Mac (about
# 130 MB each way); the other installers go from the run into the release on GitHub.
#
# By default a dry run: download, checks and signing, nothing uploaded.
#
#   packaging/certum/sign-msi.sh                       # dry run on the latest successful run on master
#   packaging/certum/sign-msi.sh --upload              # upload the signed MSIs, then make a draft release
#   packaging/certum/sign-msi.sh --upload --publish    # the same, published at once
#
# Options:
#   --run <id>   the workflow run (default: the latest successful binaries-certum.yml run on master)
#   --upload     upload the signed MSIs to the private repo's release msi-<run> and start certum-release.yml
#   --pre        mark the release a pre-release, tagged <version>-pre.<run number> (default tag: <version>, no "v")
#   --tag <tag>  the tag to release under
#   --publish    with --upload: publish the release instead of a draft
#   --keep       keep build/certum-msi/<run> afterwards
#
# Needs gh (logged in, repo and workflow scopes), Java 17+, openssl, and SimplySign Desktop logged in (checked
# before signing). The release's tag is made by GitHub on the run's commit; nothing is pushed from here.
#
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/certum-lib.sh"
command -v jq >/dev/null || die "jq not found"

RUN=""; PRE=false; TAG=""; UPLOAD=false; PUBLISH=false; KEEP=false
while [[ $# -gt 0 ]]; do
  case "$1" in
    --run) RUN="${2:?--run needs an id}"; shift 2 ;;
    --upload) UPLOAD=true; shift ;;
    --pre) PRE=true; shift ;;
    --tag) TAG="${2:?--tag needs a tag}"; shift 2 ;;
    --publish) PUBLISH=true; shift ;;
    --keep) KEEP=true; shift ;;
    -h|--help) sed -n '3,23p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown option: $1 (see --help)" ;;
  esac
done
$PUBLISH && ! $UPLOAD && die "--publish needs --upload"

# SimplySign first: a logged-out session fails here, not after the download.
need_jsign
check_login

# ---- the run ------------------------------------------------------------------------------------
if [[ -z "$RUN" ]]; then
  RUN="$(gh run list --repo "$GH_REPO" --workflow "$WORKFLOW" --branch master --status success --limit 1 \
    --json databaseId -q '.[0].databaseId')"
  [[ -n "$RUN" ]] || die "no successful $WORKFLOW run on master"
fi
read -r conclusion run_number < <(gh run view "$RUN" --repo "$GH_REPO" --json conclusion,number -q '"\(.conclusion) \(.number)"')
[[ "$conclusion" == success ]] || die "run $RUN did not succeed ($conclusion)"
note "run $RUN (#$run_number)"

WORK="$PROJECT_ROOT/build/certum-msi/$RUN"
rm -rf "$WORK"
mkdir -p "$WORK"
note "downloading the run's manifest and MSIs into $WORK (about 130 MB)"
download_artifacts "$RUN" "$WORK/download" '^(manifest$|xdm-.*\.msi$)'
MANIFEST="$WORK/download/manifest/manifest.json"
[[ -f "$MANIFEST" ]] || die "run $RUN has no manifest"
[[ "$(jq -r .run_id "$MANIFEST")" == "$RUN" ]] || die "the manifest is from another run"
COMMIT="$(jq -r .commit "$MANIFEST")"
VERSION="$(jq -r .version "$MANIFEST")"

# ---- the tag: checked now, so a taken one fails before signing ----------------------------------
if [[ -z "$TAG" ]]; then
  $PRE && TAG="$VERSION-pre.$run_number" || TAG="$VERSION"
fi
if gh release view "$TAG" --repo "$GH_REPO" >/dev/null 2>&1; then
  [[ "$(gh release view "$TAG" --repo "$GH_REPO" --json isDraft -q .isDraft)" == true ]] ||
    die "release $TAG is already published"
  note "a draft release $TAG exists: certum-release.yml will replace its files and download table"
fi

# ---- the MSIs as the run built them --------------------------------------------------------------
shopt -s nullglob
msis=("$WORK"/download/xdm-*.msi)
[[ ${#msis[@]} -eq 2 ]] || die "expected two MSIs (x64, arm64), found ${#msis[@]}"
for m in "${msis[@]}"; do
  want="$(jq -r --arg n "$(basename "$m")" '.files[$n] // empty' "$MANIFEST")"
  [[ -n "$want" ]] || die "$(basename "$m") isn't in the manifest"
  [[ "$(shasum -a 256 "$m" | cut -d' ' -f1)" == "$want" ]] || die "$(basename "$m") doesn't match the manifest's SHA-256"
done
note "both MSIs match the manifest (commit ${COMMIT:0:8}, version $VERSION)"

# ---- sign ----------------------------------------------------------------------------------------
mkdir -p "$WORK/signed"
for m in "${msis[@]}"; do
  is_signed "$m" && die "$(basename "$m") is already signed"
  cp "$m" "$WORK/signed/"
  sign_file "$WORK/signed/$(basename "$m")"
  verify_signed "$WORK/signed/$(basename "$m")"
done
cp "$MANIFEST" "$WORK/signed/manifest.json"
(cd "$WORK/signed" && shasum -a 256 xdm-*.msi > SHA256SUMS)

if ! $UPLOAD; then
  echo
  echo "== Dry run: nothing was uploaded or released. The signed MSIs are in $WORK/signed."
  echo "== To release, run again with --upload (makes a draft release; add --publish to publish it at once)."
  echo "== (That signs the MSIs again from the run's downloads.)"
  exit 0
fi

# ---- upload to the private repo, then GitHub makes the release ----------------------------------
MSI_TAG="msi-$RUN"
files=("$WORK"/signed/xdm-*.msi "$WORK/signed/manifest.json" "$WORK/signed/SHA256SUMS")
if gh release view "$MSI_TAG" --repo "$SIGNED_REPO" >/dev/null 2>&1; then
  note "replacing the files of $SIGNED_REPO release $MSI_TAG"
  gh release upload "$MSI_TAG" --repo "$SIGNED_REPO" --clobber "${files[@]}"
else
  note "uploading the signed MSIs to $SIGNED_REPO release $MSI_TAG"
  gh release create "$MSI_TAG" --repo "$SIGNED_REPO" --title "Signed MSIs, run $RUN (XDM $VERSION)" \
    --notes "Signed MSIs of $GH_REPO run $RUN (commit $COMMIT), for certum-release.yml." "${files[@]}"
fi

gh workflow run certum-release.yml --repo "$GH_REPO" --ref master \
  -f run_id="$RUN" -f tag="$TAG" -f prerelease="$PRE" -f publish="$PUBLISH"
note "certum-release.yml started for $TAG: https://github.com/$GH_REPO/actions/workflows/certum-release.yml"
note "it makes the release $(if $PUBLISH; then echo published; else echo 'as a draft: check it on GitHub, then publish'; fi)"
$KEEP || rm -rf "$WORK"
