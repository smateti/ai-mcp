#!/usr/bin/env bash
# add-jenkins-credential.sh
# Reads the deployer SA token from a namespace and stores it in Jenkins as a
# "Secret text" credential (create or update, idempotent).
#
# Usage:
#   ./add-jenkins-credential.sh -n <namespace> [options]
#
# Options:
#   -n  namespace holding the deployer SA           (required)
#   -a  service account name                        (default: deployer)
#   -c  Jenkins credential ID                       (default: <namespace>-token)
#   -f  Jenkins folder path, e.g. platform/ocp      (default: global/system store)
#   -v  verbose: print HTTP status codes
#   -h  help
#
# Required environment:
#   JENKINS_URL        e.g. https://jenkins.example.com
#   JENKINS_USER       Jenkins user that can manage credentials
#   JENKINS_API_TOKEN  that user's API token, or their password (token preferred)
# Optional:
#   JENKINS_CA_CERT    path to CA bundle if Jenkins uses an internal CA

set -euo pipefail

NAMESPACE=""
SA_NAME="deployer"
CRED_ID=""
FOLDER=""
VERBOSE="false"

usage() { sed -n '2,21p' "$0"; exit "${1:-0}"; }

while getopts ":n:a:c:f:vh" opt; do
  case "$opt" in
    n) NAMESPACE="$OPTARG" ;;
    a) SA_NAME="$OPTARG" ;;
    c) CRED_ID="$OPTARG" ;;
    f) FOLDER="$OPTARG" ;;
    v) VERBOSE="true" ;;
    h) usage 0 ;;
    \?) echo "Unknown option: -$OPTARG" >&2; usage 1 ;;
    :)  echo "Option -$OPTARG requires an argument" >&2; usage 1 ;;
  esac
done

[[ -n "$NAMESPACE" ]] || { echo "ERROR: -n <namespace> is required" >&2; usage 1; }
for v in JENKINS_URL JENKINS_USER JENKINS_API_TOKEN; do
  [[ -n "${!v:-}" ]] || { echo "ERROR: $v must be set" >&2; exit 1; }
done
command -v oc   >/dev/null || { echo "ERROR: oc not found" >&2; exit 1; }
command -v curl >/dev/null || { echo "ERROR: curl not found" >&2; exit 1; }
command -v jq   >/dev/null || { echo "ERROR: jq not found" >&2; exit 1; }

CRED_ID="${CRED_ID:-${NAMESPACE}-token}"
TOKEN_SECRET="${SA_NAME}-token"
JENKINS_URL="${JENKINS_URL%/}"

log() { printf '==> %s\n' "$*"; }
dbg() { [[ "$VERBOSE" == "true" ]] && printf '    [http %s] %s\n' "$@" >&2 || true; }

# ---------------------------------------------------------------------------
# 1. Fetch the SA token from the cluster
# ---------------------------------------------------------------------------
log "Reading token secret '$TOKEN_SECRET' from namespace '$NAMESPACE'"
SA_TOKEN="$(oc get secret "$TOKEN_SECRET" -n "$NAMESPACE" -o jsonpath='{.data.token}' | base64 -d)"
[[ -n "$SA_TOKEN" ]] || { echo "ERROR: token secret is empty or missing" >&2; exit 1; }

# ---------------------------------------------------------------------------
# 2. Jenkins store path (global or folder-scoped)
# ---------------------------------------------------------------------------
if [[ -n "$FOLDER" ]]; then
  JOB_PATH="$(printf '%s' "$FOLDER" | sed 's#/#/job/#g')"
  STORE="${JENKINS_URL}/job/${JOB_PATH}/credentials/store/folder/domain/_"
else
  STORE="${JENKINS_URL}/credentials/store/system/domain/_"
fi

# Base curl: never follow redirects (a 302 to /login means auth failed and we
# want to see that, not a 200 from the login page). No --fail flags; we read
# the HTTP status ourselves so behaviour is the same on every curl version.
#
# A cookie jar is kept across calls so the CSRF crumb stays bound to the same
# HTTP session. That is required when JENKINS_API_TOKEN holds a *password*
# (Jenkins >= 2.176); harmless when it holds an API token.
BODY_FILE="$(mktemp)"
COOKIE_JAR="$(mktemp)"
trap 'rm -f "$BODY_FILE" "$COOKIE_JAR"' EXIT

CURL=(curl -sS -u "${JENKINS_USER}:${JENKINS_API_TOKEN}" -c "$COOKIE_JAR" -b "$COOKIE_JAR")
[[ -n "${JENKINS_CA_CERT:-}" ]] && CURL+=(--cacert "$JENKINS_CA_CERT")

# http <method> <url> [extra curl args...] -> prints status code; body in $BODY_FILE
http() {
  local method="$1" url="$2"; shift 2
  "${CURL[@]}" -X "$method" -o "$BODY_FILE" -w '%{http_code}' "$url" "$@"
}

# ---------------------------------------------------------------------------
# 3. Sanity-check auth, then CSRF crumb
# ---------------------------------------------------------------------------
code="$(http GET "${JENKINS_URL}/api/json?tree=mode")"
dbg "$code" "auth check"
case "$code" in
  200) ;;
  401|403) echo "ERROR: Jenkins rejected JENKINS_USER/JENKINS_API_TOKEN (HTTP $code)" >&2; exit 1 ;;
  *)   echo "ERROR: cannot reach ${JENKINS_URL} (HTTP $code)" >&2; cat "$BODY_FILE" >&2; exit 1 ;;
esac

code="$(http GET "${JENKINS_URL}/crumbIssuer/api/json")"
dbg "$code" "crumb"
if [[ "$code" == "200" ]]; then
  CRUMB_FIELD="$(jq -r '.crumbRequestField' "$BODY_FILE")"
  CRUMB_VALUE="$(jq -r '.crumb' "$BODY_FILE")"
  CURL+=(-H "${CRUMB_FIELD}: ${CRUMB_VALUE}")
fi
# (404 = CSRF protection disabled; carry on without a crumb)

# ---------------------------------------------------------------------------
# 4. Does the credential already exist?  List IDs in the domain and look for
#    an exact match — robust across Jenkins versions, unlike probing
#    .../credential/<id>/api/json which may answer 200/302 for a missing ID.
# ---------------------------------------------------------------------------
code="$(http GET "${STORE}/api/json?tree=credentials[id]")"
dbg "$code" "list credentials"
case "$code" in
  200) ;;
  404) echo "ERROR: credential store not found: ${STORE}  (wrong -f folder path?)" >&2; exit 1 ;;
  *)   echo "ERROR: listing credentials failed (HTTP $code)" >&2; cat "$BODY_FILE" >&2; exit 1 ;;
esac

if jq -e --arg id "$CRED_ID" '.credentials[]? | select(.id == $id)' "$BODY_FILE" >/dev/null; then
  EXISTS="true"
else
  EXISTS="false"
fi

# ---------------------------------------------------------------------------
# 5. Create or update
# ---------------------------------------------------------------------------
DESCRIPTION="OpenShift ${SA_NAME} SA token for namespace ${NAMESPACE}"
CRED_JSON="$(jq -cn \
  --arg id "$CRED_ID" \
  --arg secret "$SA_TOKEN" \
  --arg desc "$DESCRIPTION" \
  '{
     "scope": "GLOBAL",
     "id": $id,
     "secret": $secret,
     "description": $desc,
     "$class": "org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl"
   }')"

if [[ "$EXISTS" == "true" ]]; then
  log "Credential '$CRED_ID' exists — updating"
  UPDATE_JSON="$(jq -c '. + {"stapler-class": .["$class"]}' <<<"$CRED_JSON")"
  code="$(http POST "${STORE}/credential/${CRED_ID}/updateSubmit" --data-urlencode "json=${UPDATE_JSON}")"
  dbg "$code" "updateSubmit"
else
  log "Creating credential '$CRED_ID'"
  CREATE_JSON="$(jq -cn --argjson c "$CRED_JSON" '{"": "0", "credentials": $c}')"
  code="$(http POST "${STORE}/createCredentials" --data-urlencode "json=${CREATE_JSON}")"
  dbg "$code" "createCredentials"
fi

# Jenkins answers 200 or 302 (redirect back to the store page) on success
case "$code" in
  200|302) ;;
  *) echo "ERROR: Jenkins returned HTTP $code" >&2; sed -n '1,40p' "$BODY_FILE" >&2; exit 1 ;;
esac

# ---------------------------------------------------------------------------
# 6. Verify it is really there now
# ---------------------------------------------------------------------------
code="$(http GET "${STORE}/api/json?tree=credentials[id]")"
if ! jq -e --arg id "$CRED_ID" '.credentials[]? | select(.id == $id)' "$BODY_FILE" >/dev/null; then
  echo "ERROR: credential '$CRED_ID' not found after write (HTTP $code)" >&2; exit 1
fi

log "Done: Jenkins credential '$CRED_ID' $( [[ "$EXISTS" == "true" ]] && echo updated || echo created ) in ${FOLDER:+folder ${FOLDER}}${FOLDER:-global store}"
