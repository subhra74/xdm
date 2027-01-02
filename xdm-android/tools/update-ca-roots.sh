#!/bin/sh
# Rebuilds app/src/main/res/raw/mozilla_roots.pem from Mozilla's root store, as extracted by curl
# (https://curl.se/docs/caextract.html). The network security config trusts these on top of the
# system's own, so older Android versions (7.0 lacks ISRG Root X1, for one) reach sites whose roots
# came later. Run it for every release; the date of the list goes in the commit message.
set -eu
cd "$(dirname "$0")/.."
out=app/src/main/res/raw/mozilla_roots.pem
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

curl -fsS -o "$tmp/cacert.pem" https://curl.se/ca/cacert.pem
curl -fsS -o "$tmp/cacert.pem.sha256" https://curl.se/ca/cacert.pem.sha256
want=$(cut -d' ' -f1 "$tmp/cacert.pem.sha256")
have=$(shasum -a 256 "$tmp/cacert.pem" | cut -d' ' -f1)
[ "$want" = "$have" ] || { echo "checksum mismatch: $have, expected $want" >&2; exit 1; }

# Certificates only: Android reads the file with CertificateFactory, which wants nothing between them.
awk '/-----BEGIN CERTIFICATE-----/{p=1} p{print} /-----END CERTIFICATE-----/{p=0}' "$tmp/cacert.pem" > "$tmp/roots.pem"
count=$(grep -c 'BEGIN CERTIFICATE' "$tmp/roots.pem")
[ "$count" -ge 100 ] || { echo "only $count certificates, refusing" >&2; exit 1; }
mv "$tmp/roots.pem" "$out"
echo "$(grep -m1 'as of:' "$tmp/cacert.pem" | sed 's/^## *//'): $count roots -> $out"
