#!/usr/bin/env bash
# =============================================================================
# import-cert.sh - import certificates into a Java keystore or truststore
#
# Two modes, because "import a certificate into a keystore" means two different
# things and mixing them up is the usual cause of a broken TLS setup:
#
#   trust    Import a CA certificate so this JVM TRUSTS servers signed by it.
#            Public certificates only. This is what you need to make Liberty,
#            an HTTP client, or a Db2/MQ client accept your corporate CA.
#
#   identity Import a leaf certificate + its PRIVATE KEY so this JVM can PROVE
#            who it is (mutual TLS, or a server socket). Needs the key.
#
# The rule: a KEYSTORE answers "who am I" and holds a private key.
#           A TRUSTSTORE answers "who do I trust" and holds public certs only.
#           Never put a CA private key in either.
#
# Usage:
#   ./import-cert.sh trust    -k truststore.p12 -a corp-root -f root-ca.crt
#   ./import-cert.sh trust    -k truststore.p12 -a corp-root -s gw.example.com:443
#   ./import-cert.sh identity -k keystore.p12   -a wildcard  -f leaf.crt \
#                             --key leaf.key --chain intermediate-ca.crt
#   ./import-cert.sh list     -k truststore.p12
#
# Password: pass -p, or set KEYSTORE_PASSWORD, or be prompted. Never put a real
# password in a command line on a shared host - it lands in the process table
# and your shell history.
# =============================================================================
set -euo pipefail

MODE=""; KEYSTORE=""; ALIAS=""; CERT_FILE=""; KEY_FILE=""; CHAIN_FILE=""
SERVER=""; PASSWORD="${KEYSTORE_PASSWORD:-}"; STORETYPE="PKCS12"; FORCE=false

die()  { printf '\033[31mERROR\033[0m  %s\n' "$*" >&2; exit 1; }
warn() { printf '\033[33mWARN\033[0m   %s\n' "$*" >&2; }
info() { printf '\033[32m•\033[0m %s\n' "$*"; }

usage() { sed -n '2,/^# ====/p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }

# ---------------------------------------------------------------------------
# Arguments
# ---------------------------------------------------------------------------
[ $# -eq 0 ] && usage 1
MODE="$1"; shift
case "$MODE" in
  trust|identity|list) ;;
  -h|--help|help) usage 0 ;;
  *) die "unknown mode '$MODE' (expected: trust | identity | list)" ;;
esac

while [ $# -gt 0 ]; do
  case "$1" in
    -k|--keystore) KEYSTORE="$2"; shift 2 ;;
    -a|--alias)    ALIAS="$2";    shift 2 ;;
    -f|--file)     CERT_FILE="$2"; shift 2 ;;
    --key)         KEY_FILE="$2";  shift 2 ;;
    --chain)       CHAIN_FILE="$2"; shift 2 ;;
    -s|--server)   SERVER="$2";    shift 2 ;;
    -p|--password) PASSWORD="$2";  shift 2 ;;
    -t|--type)     STORETYPE="$2"; shift 2 ;;
    --force)       FORCE=true;     shift ;;
    -h|--help)     usage 0 ;;
    *) die "unknown option '$1'" ;;
  esac
done

command -v keytool >/dev/null || die "keytool not found - is a JDK on PATH?"
command -v openssl >/dev/null || die "openssl not found"
[ -n "$KEYSTORE" ] || die "-k/--keystore is required"

if [ -z "$PASSWORD" ]; then
  read -r -s -p "Keystore password: " PASSWORD; echo
  [ -n "$PASSWORD" ] || die "password cannot be empty"
fi
# PKCS12 rejects passwords under 6 characters on most JDKs.
[ "${#PASSWORD}" -ge 6 ] || warn "password is under 6 characters - some JDKs reject this for PKCS12"

if [ "$STORETYPE" = "JKS" ]; then
  warn "JKS is a proprietary, deprecated format. Prefer PKCS12 (-t PKCS12)."
fi

TMPDIR_WORK="$(mktemp -d)"
trap 'rm -rf "$TMPDIR_WORK"' EXIT

# ---------------------------------------------------------------------------
# list mode
# ---------------------------------------------------------------------------
if [ "$MODE" = "list" ]; then
  [ -f "$KEYSTORE" ] || die "keystore not found: $KEYSTORE"
  info "Entries in $KEYSTORE"
  keytool -list -keystore "$KEYSTORE" -storepass "$PASSWORD" 2>/dev/null \
    | grep -E 'Entry type|Alias name|Your keystore contains' || true
  echo
  info "Expiry dates (the entry's own certificate, not its chain)"
  keytool -list -v -keystore "$KEYSTORE" -storepass "$PASSWORD" 2>/dev/null \
    | awk '/Alias name:/{a=$3; shown=0}
           /^Valid from:/ && !shown {sub(/.*until: /,""); printf "    %-24s %s\n", a, $0; shown=1}'
  exit 0
fi

[ -n "$ALIAS" ] || die "-a/--alias is required"

# An alias is how you later update or delete this entry. Two certs under one
# alias is not possible; the second import silently replaces the first in some
# tools and errors in others, so check explicitly.
if [ -f "$KEYSTORE" ] && keytool -list -keystore "$KEYSTORE" -storepass "$PASSWORD" \
     -alias "$ALIAS" >/dev/null 2>&1; then
  if [ "$FORCE" = true ]; then
    info "alias '$ALIAS' exists - deleting it first (--force)"
    keytool -delete -alias "$ALIAS" -keystore "$KEYSTORE" -storepass "$PASSWORD"
  else
    die "alias '$ALIAS' already exists in $KEYSTORE. Use --force to replace it."
  fi
fi

# ---------------------------------------------------------------------------
# Fetch from a live server if asked
# ---------------------------------------------------------------------------
if [ -n "$SERVER" ]; then
  [ -z "$CERT_FILE" ] || die "use either -f or -s, not both"
  host="${SERVER%%:*}"; port="${SERVER##*:}"
  [ "$host" = "$port" ] && port=443

  info "Fetching the certificate chain from $host:$port"
  # -servername sends SNI. Without it a gateway serving several certificates
  # hands back whichever chain its default filter chain holds, which is rarely
  # the one you want.
  echo | openssl s_client -connect "$host:$port" -servername "$host" -showcerts \
    2>/dev/null > "$TMPDIR_WORK/handshake.txt" || die "could not connect to $host:$port"

  awk '/BEGIN CERTIFICATE/,/END CERTIFICATE/' "$TMPDIR_WORK/handshake.txt" \
    > "$TMPDIR_WORK/fetched.pem"
  n=$(grep -c 'BEGIN CERTIFICATE' "$TMPDIR_WORK/fetched.pem" || true)
  [ "${n:-0}" -gt 0 ] || die "no certificate returned by $host:$port"
  info "server presented $n certificate(s)"

  # The LAST certificate in the chain is the closest to a trust anchor the
  # server sent. Trusting the leaf works until the day it is renewed; trusting
  # the issuing CA keeps working. Warn either way - fetching a certificate you
  # have not verified out of band is trust-on-first-use.
  if [ "$n" -gt 1 ]; then
    awk '/BEGIN CERTIFICATE/{c++} c=='"$n"'' "$TMPDIR_WORK/fetched.pem" > "$TMPDIR_WORK/anchor.pem"
    info "taking the last certificate in the chain (the issuing CA)"
  else
    cp "$TMPDIR_WORK/fetched.pem" "$TMPDIR_WORK/anchor.pem"
    warn "server sent only a leaf certificate - you will be trusting the leaf,"
    warn "which stops working at its next renewal. Ask for the CA certificate."
  fi
  warn "this certificate was taken from the network, not verified out of band."
  warn "confirm the fingerprint below with whoever runs the CA before relying on it."
  CERT_FILE="$TMPDIR_WORK/anchor.pem"
fi

[ -n "$CERT_FILE" ] || die "-f/--file or -s/--server is required"
[ -f "$CERT_FILE" ] || die "certificate file not found: $CERT_FILE"

# ---------------------------------------------------------------------------
# Normalise the input. Accepts PEM or DER; keytool wants one of them, and a
# file with CRLF line endings or no trailing newline is a common silent failure.
# ---------------------------------------------------------------------------
NORMALISED="$TMPDIR_WORK/cert.pem"
if grep -q 'BEGIN CERTIFICATE' "$CERT_FILE" 2>/dev/null; then
  # Re-emit through openssl: guarantees clean PEM and a trailing newline even
  # if the file arrived from a CA portal by copy-paste.
  if ! openssl x509 -in "$CERT_FILE" -out "$NORMALISED" 2>/dev/null; then
    die "file looks like PEM but openssl cannot parse it: $CERT_FILE
     A common cause is a concatenation with no trailing newline, producing
     -----END CERTIFICATE----------BEGIN CERTIFICATE----- on one line."
  fi
else
  info "input is not PEM - trying DER"
  openssl x509 -inform DER -in "$CERT_FILE" -out "$NORMALISED" 2>/dev/null \
    || die "could not parse $CERT_FILE as PEM or DER"
fi

echo
info "Certificate being imported:"
openssl x509 -in "$NORMALISED" -noout -subject -issuer -dates \
  | sed 's/^/    /'
openssl x509 -in "$NORMALISED" -noout -ext subjectAltName 2>/dev/null \
  | grep -v 'X509v3 Subject Alternative Name' | sed 's/^/    SAN:/' || true
echo -n "    SHA-256 "
openssl x509 -in "$NORMALISED" -noout -fingerprint -sha256 | cut -d= -f2
echo

# Expiry check - importing an already-expired certificate is a surprisingly
# common way to spend an afternoon.
if ! openssl x509 -in "$NORMALISED" -noout -checkend 0 >/dev/null 2>&1; then
  die "this certificate has already EXPIRED - importing it will not help"
fi
if ! openssl x509 -in "$NORMALISED" -noout -checkend 2592000 >/dev/null 2>&1; then
  warn "expires within 30 days"
fi

IS_CA=false
openssl x509 -in "$NORMALISED" -noout -ext basicConstraints 2>/dev/null \
  | grep -q 'CA:TRUE' && IS_CA=true

# ---------------------------------------------------------------------------
# trust mode
# ---------------------------------------------------------------------------
if [ "$MODE" = "trust" ]; then
  if [ "$IS_CA" = false ]; then
    warn "this is a LEAF certificate, not a CA (basicConstraints CA:FALSE)."
    warn "trusting a leaf works until it is renewed, then breaks without warning."
    warn "prefer importing the root CA certificate instead."
  fi

  # -trustcacerts is what marks the entry as a trusted anchor rather than a
  # bare certificate entry.
  keytool -importcert -noprompt -trustcacerts \
    -alias "$ALIAS" \
    -file "$NORMALISED" \
    -keystore "$KEYSTORE" \
    -storetype "$STORETYPE" \
    -storepass "$PASSWORD"

  info "imported as trusted entry '$ALIAS' into $KEYSTORE"

# ---------------------------------------------------------------------------
# identity mode
# ---------------------------------------------------------------------------
else
  [ -n "$KEY_FILE" ] || die "identity mode needs --key (the private key for this certificate)"
  [ -f "$KEY_FILE" ] || die "private key not found: $KEY_FILE"

  if [ "$IS_CA" = true ]; then
    die "refusing to build an identity keystore from a CA certificate.
     A CA private key must never live in an application keystore."
  fi

  # The key must actually belong to the certificate. Mismatched pairs produce a
  # keystore that loads fine and fails at handshake time with an opaque error.
  cert_mod=$(openssl x509 -noout -modulus -in "$NORMALISED" 2>/dev/null | openssl md5)
  key_mod=$(openssl rsa  -noout -modulus -in "$KEY_FILE"  2>/dev/null | openssl md5 || true)
  if [ -z "$key_mod" ]; then
    # Not RSA - try EC, where the check is public-key comparison instead.
    cert_pub=$(openssl x509 -in "$NORMALISED" -noout -pubkey 2>/dev/null | openssl md5)
    key_pub=$(openssl pkey -in "$KEY_FILE" -pubout 2>/dev/null | openssl md5 || true)
    [ -n "$key_pub" ] || die "could not read the private key: $KEY_FILE"
    [ "$cert_pub" = "$key_pub" ] || die "private key does NOT match the certificate"
  else
    [ "$cert_mod" = "$key_mod" ] || die "private key does NOT match the certificate"
  fi
  info "private key matches the certificate"

  # Build the chain file: leaf first, then intermediates. The root is omitted
  # deliberately - a client that does not already trust it will not start
  # trusting it because the server sent it.
  BUNDLE="$TMPDIR_WORK/bundle.pem"
  cp "$NORMALISED" "$BUNDLE"
  if [ -n "$CHAIN_FILE" ]; then
    [ -f "$CHAIN_FILE" ] || die "chain file not found: $CHAIN_FILE"
    # Normalise each certificate in the chain file the same way.
    openssl crl2pkcs7 -nocrl -certfile "$CHAIN_FILE" 2>/dev/null \
      | openssl pkcs7 -print_certs -out "$TMPDIR_WORK/chain.pem" 2>/dev/null \
      || die "could not parse the chain file: $CHAIN_FILE"
    cat "$TMPDIR_WORK/chain.pem" >> "$BUNDLE"
    c=$(grep -c 'BEGIN CERTIFICATE' "$TMPDIR_WORK/chain.pem" || echo 0)
    info "adding $c intermediate certificate(s)"
  else
    warn "no --chain given. Without the intermediate, browsers often still work"
    warn "(they cache intermediates) while a fresh JVM fails. Supply --chain."
  fi

  # openssl builds the PKCS12; keytool cannot import a private key directly.
  openssl pkcs12 -export \
    -name "$ALIAS" \
    -inkey "$KEY_FILE" \
    -in "$BUNDLE" \
    -passout "pass:$PASSWORD" \
    -out "$TMPDIR_WORK/new.p12"

  if [ -f "$KEYSTORE" ]; then
    info "merging into the existing keystore"
    keytool -importkeystore -noprompt \
      -srckeystore "$TMPDIR_WORK/new.p12" -srcstoretype PKCS12 -srcstorepass "$PASSWORD" \
      -destkeystore "$KEYSTORE" -deststoretype "$STORETYPE" -deststorepass "$PASSWORD" \
      -alias "$ALIAS" 2>&1 | grep -v '^$' || true
  else
    if [ "$STORETYPE" = "PKCS12" ]; then
      cp "$TMPDIR_WORK/new.p12" "$KEYSTORE"
    else
      keytool -importkeystore -noprompt \
        -srckeystore "$TMPDIR_WORK/new.p12" -srcstoretype PKCS12 -srcstorepass "$PASSWORD" \
        -destkeystore "$KEYSTORE" -deststoretype "$STORETYPE" -deststorepass "$PASSWORD" 2>&1 \
        | grep -v '^$' || true
    fi
  fi

  info "imported private key entry '$ALIAS' into $KEYSTORE"
fi

chmod 600 "$KEYSTORE" 2>/dev/null || true

# ---------------------------------------------------------------------------
# Verify what actually landed
# ---------------------------------------------------------------------------
echo
info "Keystore now contains:"
keytool -list -keystore "$KEYSTORE" -storepass "$PASSWORD" 2>/dev/null \
  | grep -E '^[a-zA-Z0-9_.-]+,' | sed 's/^/    /'

BASE="$(basename "$KEYSTORE")"
if [ "$MODE" = "trust" ]; then
cat <<EOF

Next steps
----------
Open Liberty (server.xml) - this is a TRUSTSTORE:

    <keyStore id="defaultTrustStore" location="$BASE"
              type="$STORETYPE" password="\${trustStorePassword}"/>
    <ssl id="defaultSSLConfig" trustStoreRef="defaultTrustStore"
         verifyHostname="true"/>

Ad-hoc JVM flags (testing only - prefer configuring the container):

    -Djavax.net.ssl.trustStore=$KEYSTORE
    -Djavax.net.ssl.trustStoreType=$STORETYPE

Confirm the JVM actually trusts the server:

    java -Djavax.net.ssl.trustStore=$KEYSTORE \\
         -Djavax.net.ssl.trustStoreType=$STORETYPE \\
         -Djavax.net.debug=ssl:handshake YourClient 2>&1 | grep -i 'trust\|valid'
EOF
else
cat <<EOF

Next steps
----------
Open Liberty (server.xml) - this is a KEYSTORE (it holds a private key):

    <keyStore id="defaultKeyStore" location="$BASE"
              type="$STORETYPE" password="\${keyStorePassword}"/>
    <ssl id="defaultSSLConfig" keyStoreRef="defaultKeyStore"
         trustStoreRef="defaultTrustStore" verifyHostname="true"/>

Keep this file out of version control and off shared paths - it contains a
private key. A truststore is a separate file built with 'trust' mode.

Confirm the chain is complete (leaf first, then intermediates, no root):

    openssl pkcs12 -in $KEYSTORE -nokeys | grep subject=
EOF
fi
