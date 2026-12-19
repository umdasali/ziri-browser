#!/bin/bash
# Signs rules/ziri-rules.txt so the browser will accept it. Run after every edit, then commit rules/ziri-rules.txt and rules/ziri-rules.txt.sig.
#   tools/sign-rules.sh            raise "! Version: N" by one, then sign
#   tools/sign-rules.sh --no-bump  sign without changing the version (only to re-sign the same content)
# The private key never goes in this repository. Default location: ~/.ziri-signing/rules-private.pem (override with ZIRI_SIGNING_KEY).
set -euo pipefail
KEY="${ZIRI_SIGNING_KEY:-$HOME/.ziri-signing/rules-private.pem}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FILE="$ROOT/rules/ziri-rules.txt"
[ -f "$KEY" ] || { echo "No signing key at $KEY" >&2; exit 1; }
grep -q '^! Version: [0-9][0-9]*$' "$FILE" || { echo "rules/ziri-rules.txt needs a line like '! Version: 1'" >&2; exit 1; }
if [ "${1:-}" != "--no-bump" ]; then
  N=$(grep -m1 '^! Version: ' "$FILE" | sed 's/^! Version: //')
  sed -i.bak "s/^! Version: .*/! Version: $((N + 1))/" "$FILE" && rm -f "$FILE.bak"
fi
openssl dgst -sha256 -sign "$KEY" "$FILE" | openssl base64 -A > "$FILE.sig"
# Check the result with the public half of the key before anyone commits it.
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
openssl ec -in "$KEY" -pubout -out "$TMP/pub.pem" 2>/dev/null
openssl base64 -d -A -in "$FILE.sig" > "$TMP/sig.bin"
openssl dgst -sha256 -verify "$TMP/pub.pem" -signature "$TMP/sig.bin" "$FILE" >/dev/null
echo "Signed $(grep -m1 '^! Version: ' "$FILE") -> rules/ziri-rules.txt.sig"
