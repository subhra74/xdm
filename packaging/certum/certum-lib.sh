# Shared by release.sh and sign-set.sh: Authenticode signing on the Mac with the Certum certificate on the
# SimplySign cloud card (jsign through SimplySign Desktop's PKCS#11 library). Sourced, not run.
# Settings: certum.properties; the certificate's thumbprint: signed.lock.

CERTUM_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$CERTUM_DIR/../.." && pwd)"

die() { echo "!! $*" >&2; exit 1; }
note() { echo ">> $*"; }

# prop <file> <key>: a value from a key=value file (comments and blank lines ignored).
prop() {
  local v
  v="$(sed -n "s/^[[:space:]]*$2[[:space:]]*=[[:space:]]*//p" "$1" | tail -1 | sed 's/[[:space:]]*$//')"
  [[ -n "$v" ]] || die "no $2 in $1"
  printf '%s\n' "$v"
}

CERTUM_PROPS="$CERTUM_DIR/certum.properties"
SIGNED_LOCK="$CERTUM_DIR/signed.lock"
CHAIN_PEM="$CERTUM_DIR/chain.pem"
SIGNED_REPO="$(prop "$SIGNED_LOCK" repo)"
THUMBPRINT="$(prop "$SIGNED_LOCK" thumbprint | tr -d ': ' | tr '[:lower:]' '[:upper:]')"
SIGNED_REPO_DIR="${XDM_SIGNED_REPO:-$(prop "$CERTUM_PROPS" signed.repo.dir)}"
SIGNED_REPO_DIR="${SIGNED_REPO_DIR/#\~/$HOME}"
GH_REPO="${XDM_GH_REPO:-subhra74/xdm}"
WORKFLOW=binaries-certum.yml

# A temp folder for this run (the PKCS#11 config, extracted signatures); removed on exit.
CERTUM_TMP="$(mktemp -d "${TMPDIR:-/tmp}/xdm-certum.XXXXXX")"
trap 'rm -rf "$CERTUM_TMP"' EXIT

for tool in gh java openssl shasum curl; do
  command -v "$tool" >/dev/null || die "$tool not found"
done

# download_artifacts <run> <dest> <name regex>: the run's artifacts whose names match, through the API (gh run
# download tries to unzip artifacts uploaded with archive: false, which are the file itself). An artifact named
# like a file (it has a dot) lands as <dest>/<name>; any other is a zip, unpacked into <dest>/<name>/.
download_artifacts() {
  local run="$1" dest="$2" re="$3" id name n=0 token
  token="$(gh auth token)" || die "gh isn't logged in"
  mkdir -p "$dest"
  while IFS=$'\t' read -r id name; do
    [[ "$name" =~ $re ]] || continue
    # curl, not gh api (which reads the redirect's body slowly); curl drops the token on the cross-host redirect.
    curl -fsSL --retry 3 -H "Authorization: Bearer $token" -H 'Accept: application/vnd.github+json' \
      -o "$dest/.part" "https://api.github.com/repos/$GH_REPO/actions/artifacts/$id/zip" ||
      die "could not download artifact $name"
    if [[ "$name" == *.* ]]; then
      mv "$dest/.part" "$dest/$name"
    else
      mkdir -p "$dest/$name"
      unzip -q -o "$dest/.part" -d "$dest/$name" || die "artifact $name isn't a zip"
      rm -f "$dest/.part"
    fi
    n=$((n + 1))
  done < <(gh api --paginate "repos/$GH_REPO/actions/runs/$run/artifacts" -q '.artifacts[] | select(.expired | not) | "\(.id)\t\(.name)"')
  [[ $n -gt 0 ]] || die "run $run has no artifacts matching $re"
  note "downloaded $n artifacts"
}

# need_jsign: the pinned jsign jar in ~/.cache/xdm-certum, downloaded once and checked (sets JSIGN).
need_jsign() {
  local version url sha1 dir
  version="$(prop "$CERTUM_PROPS" jsign.version)"
  url="$(prop "$CERTUM_PROPS" jsign.url)"
  sha1="$(prop "$CERTUM_PROPS" jsign.sha1)"
  dir="$HOME/.cache/xdm-certum"
  JSIGN="$dir/jsign-$version.jar"
  if [[ ! -f "$JSIGN" ]] || [[ "$(shasum -a 1 "$JSIGN" | cut -d' ' -f1)" != "$sha1" ]]; then
    mkdir -p "$dir"
    note "downloading jsign $version"
    curl -fsSL --retry 3 -o "$JSIGN.part" "$url" || die "could not download $url"
    [[ "$(shasum -a 1 "$JSIGN.part" | cut -d' ' -f1)" == "$sha1" ]] || { rm -f "$JSIGN.part"; die "jsign SHA-1 mismatch"; }
    mv "$JSIGN.part" "$JSIGN"
  fi
}

# The PKCS#11 config jsign and keytool read.
pkcs11_cfg() {
  local lib cfg="$CERTUM_TMP/simplysign.cfg"
  if [[ ! -f "$cfg" ]]; then
    lib="$(prop "$CERTUM_PROPS" pkcs11.library)"
    [[ -f "$lib" ]] || die "no SimplySign PKCS#11 library at $lib: install SimplySign Desktop"
    printf 'name = SimplySign\nlibrary = %s\n' "$lib" > "$cfg"
  fi
  printf '%s\n' "$cfg"
}

# check_login: the key is visible on the SimplySign card (SimplySign Desktop logged in).
check_login() {
  local alias cfg
  alias="$(prop "$CERTUM_PROPS" key.alias)"
  cfg="$(pkcs11_cfg)"
  if ! keytool -list -keystore NONE -storetype PKCS11 -providerClass sun.security.pkcs11.SunPKCS11 \
      -providerArg "$cfg" -storepass x 2>/dev/null | grep -qi "^$alias,"; then
    die "the signing key isn't visible: log in to SimplySign Desktop (code from the SimplySign mobile app), then run this again"
  fi
  note "SimplySign: key $alias available"
}

# is_signed <file>: true when the file has an Authenticode signature.
is_signed() {
  local copy="$CERTUM_TMP/probe-$RANDOM-$(basename "$1")"
  local rc=0
  cp "$1" "$copy"
  java -jar "$JSIGN" extract --format PEM "$copy" >/dev/null 2>&1 || rc=1
  rm -f "$copy" "$copy.sig.pem"
  return $rc
}

# sign_file <file>: signs in place (SHA-256, RFC 3161 timestamp, retried).
sign_file() {
  local alias tsa cfg
  alias="$(prop "$CERTUM_PROPS" key.alias)"
  tsa="$(prop "$CERTUM_PROPS" tsa.url)"
  cfg="$(pkcs11_cfg)"
  note "signing $(basename "$1")"
  java -jar "$JSIGN" --storetype PKCS11 --keystore "$cfg" --storepass x --alias "$alias" \
    --certfile "$CHAIN_PEM" --alg SHA-256 --tsaurl "$tsa" --tsmode RFC3161 --tsretries 3 --tsretrywait 10 \
    "$1" || die "jsign failed for $1"
}

# verify_signed <file>: signed with the certificate pinned in signed.lock, with an RFC 3161 timestamp.
verify_signed() {
  local copy="$CERTUM_TMP/verify-$RANDOM-$(basename "$1")" sig prints
  cp "$1" "$copy"
  java -jar "$JSIGN" extract --format PEM "$copy" >/dev/null 2>&1 || die "$(basename "$1") has no signature"
  sig="$copy.sig.pem"
  prints="$(openssl pkcs7 -inform PEM -in "$sig" -print_certs 2>/dev/null | awk '/BEGIN/,/END/' |
    while openssl x509 -noout -fingerprint -sha1 2>/dev/null; do :; done | sed 's/.*=//; s/://g')"
  grep -qx "$THUMBPRINT" <<<"$prints" || die "$(basename "$1") isn't signed with certificate $THUMBPRINT"
  # Authenticode's RFC 3161 countersignature (SPC_RFC3161_OBJID) holding a TSTInfo.
  local objs
  objs="$(openssl asn1parse -inform PEM -in "$sig" | grep OBJECT)"
  grep -q '1\.3\.6\.1\.4\.1\.311\.3\.3\.1' <<<"$objs" && grep -q 'id-smime-ct-TSTInfo' <<<"$objs" ||
    die "$(basename "$1") has no RFC 3161 timestamp"
  rm -f "$copy" "$sig"
  note "verified $(basename "$1"): certificate $THUMBPRINT, timestamped"
}
