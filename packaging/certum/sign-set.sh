#!/usr/bin/env bash
#
# Signs the natives a "Binaries (Certum)" run asked for and puts them into the private signed-natives repo.
# A run fails that way when a file changed since the last signed set (the launcher on a new version, a new
# torrent library) and uploads that build's unsigned copies as to-sign-<arch>.
#
#   packaging/certum/sign-set.sh              # sign, commit in both repos, print the push commands
#   packaging/certum/sign-set.sh --push       # the same, then push both and start the workflow again
#
# Options:
#   --run <id>   the failed run (default: the latest binaries-certum.yml run on master with to-sign artifacts)
#   --push       push the private repo and master, then run binaries-certum.yml on master again
#
# Commits: the signed files, SHA256SUMS and SOURCE in the private repo's clone (certum.properties
# signed.repo.dir, or XDM_SIGNED_REPO), and the new commit in packaging/certum/signed.lock on master.
# Needs the private clone clean, both repos up to date with origin, signed.lock untouched (other uncommitted
# work on master is fine: only signed.lock is committed), gh, Java 17+, openssl and SimplySign Desktop logged in.
#
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/certum-lib.sh"

RUN=""; PUSH=false
while [[ $# -gt 0 ]]; do
  case "$1" in
    --run) RUN="${2:?--run needs an id}"; shift 2 ;;
    --push) PUSH=true; shift ;;
    -h|--help) sed -n '3,20p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown option: $1 (see --help)" ;;
  esac
done

# SimplySign first: a logged-out session fails here, not after the download.
need_jsign
check_login

to_sign_artifacts() {
  gh api "repos/$GH_REPO/actions/runs/$1/artifacts" -q '.artifacts[] | select(.name | startswith("to-sign-")) | .name'
}

# ---- the run ------------------------------------------------------------------------------------
if [[ -z "$RUN" ]]; then
  for id in $(gh run list --repo "$GH_REPO" --workflow "$WORKFLOW" --branch master --status failure --limit 5 \
      --json databaseId -q '.[].databaseId'); do
    if [[ -n "$(to_sign_artifacts "$id")" ]]; then RUN="$id"; break; fi
  done
  [[ -n "$RUN" ]] || die "no recent failed $WORKFLOW run on master has to-sign artifacts"
fi
[[ -n "$(to_sign_artifacts "$RUN")" ]] || die "run $RUN has no to-sign artifacts"
RUN_SHA="$(gh run view "$RUN" --repo "$GH_REPO" --json headSha -q .headSha)"
RUN_URL="https://github.com/$GH_REPO/actions/runs/$RUN"
note "run $RUN on ${RUN_SHA:0:8}"

# ---- both repos clean and current ----------------------------------------------------------------
cd "$PROJECT_ROOT"
[[ "$(git rev-parse --abbrev-ref HEAD)" == master ]] || die "$PROJECT_ROOT isn't on master"
# Other work may be uncommitted here; only signed.lock must be untouched (it is the one file committed).
[[ -z "$(git status --porcelain -- packaging/certum/signed.lock)" ]] || die "packaging/certum/signed.lock has uncommitted changes"
[[ -z "$(git diff --cached --name-only)" ]] || die "$PROJECT_ROOT has staged changes; commit or unstage them first"
git fetch -q origin
[[ "$(git rev-parse HEAD)" == "$(git rev-parse origin/master)" ]] || die "master isn't at origin/master: pull or push first"
git cat-file -e "$RUN_SHA^{commit}" 2>/dev/null || die "the run's commit $RUN_SHA isn't in this checkout"
VERSION="$(git show "$RUN_SHA:xdm-app/src/main/resources/app-version.json" |
  sed -n 's/.*"currentVersion"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -1)"
[[ -n "$VERSION" ]] || die "no currentVersion in app-version.json at $RUN_SHA"

[[ -d "$SIGNED_REPO_DIR/.git" ]] || die "no clone of $SIGNED_REPO at $SIGNED_REPO_DIR (git clone https://github.com/$SIGNED_REPO.git $SIGNED_REPO_DIR)"
git -C "$SIGNED_REPO_DIR" fetch -q origin
[[ "$(git -C "$SIGNED_REPO_DIR" rev-parse --abbrev-ref HEAD)" == main ]] || die "$SIGNED_REPO_DIR isn't on main"
[[ -z "$(git -C "$SIGNED_REPO_DIR" status --porcelain)" ]] || die "$SIGNED_REPO_DIR has uncommitted changes"
git -C "$SIGNED_REPO_DIR" merge -q --ff-only origin/main || die "$SIGNED_REPO_DIR can't fast-forward to origin/main"

# ---- download and sign ---------------------------------------------------------------------------
WORK="$PROJECT_ROOT/build/certum-sign/$RUN"
rm -rf "$WORK"; mkdir -p "$WORK"
download_artifacts "$RUN" "$WORK" '^to-sign-'
files=()
while IFS= read -r f; do files+=("$f"); done < <(find "$WORK" -type f \( -name '*.dll' -o -name '*.exe' \) | sort)
[[ ${#files[@]} -gt 0 ]] || die "the to-sign artifacts hold no DLL/EXE"

signed_names=()
for f in "${files[@]}"; do
  arch_dir="$(basename "$(dirname "$f")")"
  [[ "$arch_dir" == windows-x64 || "$arch_dir" == windows-arm64 ]] || die "unexpected layout: $f"
  is_signed "$f" && die "${f#"$WORK"/} is already signed"
  sign_file "$f"
  verify_signed "$f"
  mkdir -p "$SIGNED_REPO_DIR/$arch_dir"
  cp "$f" "$SIGNED_REPO_DIR/$arch_dir/$(basename "$f")"
  signed_names+=("$arch_dir/$(basename "$f")")
done

# ---- commit in the private repo ------------------------------------------------------------------
cd "$SIGNED_REPO_DIR"
shasum -a 256 windows-*/* > SHA256SUMS
{
  echo "XDM $VERSION ($GH_REPO ${RUN_SHA:0:8}), signed $(date +%Y-%m-%d) with jsign $(prop "$CERTUM_PROPS" jsign.version) through"
  echo "SimplySign, RFC 3161 timestamp from $(prop "$CERTUM_PROPS" tsa.url). Re-signed from $RUN_URL:"
  for n in "${signed_names[@]}"; do echo "  $n"; done
} > SOURCE
git add -A
git commit -q -s -m "Signed set: XDM $VERSION (${signed_names[*]})"
NEW_SET="$(git rev-parse HEAD)"
note "private repo: committed ${NEW_SET:0:8}"

# ---- pin it on master ----------------------------------------------------------------------------
cd "$PROJECT_ROOT"
sed -i '' "s/^commit=.*/commit=$NEW_SET/" "$SIGNED_LOCK"
git add "$SIGNED_LOCK"
git commit -q -s -o packaging/certum/signed.lock -m "Signed set for XDM $VERSION: ${signed_names[*]}"
note "master: signed.lock -> ${NEW_SET:0:8} ($(git rev-parse --short HEAD))"
rm -rf "$WORK"

if ! $PUSH; then
  echo
  echo "== Committed, not pushed. Next:"
  echo "   git -C $SIGNED_REPO_DIR push origin main"
  echo "   git -C $PROJECT_ROOT push origin master"
  echo "   gh workflow run $WORKFLOW --repo $GH_REPO --ref master"
  exit 0
fi
git -C "$SIGNED_REPO_DIR" push -q origin main
git push -q origin master
gh workflow run "$WORKFLOW" --repo "$GH_REPO" --ref master
note "pushed both; $WORKFLOW started on master: https://github.com/$GH_REPO/actions/workflows/$WORKFLOW"
