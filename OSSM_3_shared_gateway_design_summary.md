# OSSM 3 shared gateway design summary

Dec 11, 2026 · @shyam · **revision 2**

## What changed in this revision

The first version of this summary assumed OpenShift Routes with HAProxy in front of the gateways, and made `haproxy.router.openshift.io/timeout` the primary timeout control. That assumption no longer holds.

The router has been removed from the ingress path. Traffic now reaches Envoy directly on a MetalLB VIP, with F5 doing TLS **passthrough** in front. This was not a preference — HAProxy terminating TLS is what caused the SSL 404s and broke end-to-end HTTP/2, because SNI and ALPN did not survive the hop.

| | Revision 1 | Revision 2 |
|---|---|---|
| Ingress path | OCP Route → HAProxy → gateway | F5 (passthrough) → MetalLB VIP → gateway |
| Default timeout | HAProxy Route annotation | Envoy per-route, defaulted by admission mutation |
| Longer timeout for one host | Extra Route with a higher annotation | VirtualService match order only — no second object |
| Environments | `prod`, `prod2` | `prod1`, `prod2`, `prod3` |
| Update strategy | `InPlace` | `RevisionBased` |
| Namespace label | `mesh=<env>` | `istio-discovery=<env>` |
| Exposure | not addressed | hostname-encoded, enforced by SPIFFE identity |

The gateway tuning, access-logging and multi-control-plane sections carry over largely intact — those conclusions did not depend on the router.

---

## Summary

One shared wildcard gateway pair per environment replaces per-application gateways. Three isolated control planes share one cluster.

| Environment | Control plane | Internal VIP | External VIP | Mesh domain |
|---|---|---|---|---|
| `prod1` | `istio-system-prod1` | `10.40.178.221` | `10.40.178.222` | `*.apps.prod1.example.com` |
| `prod2` | `istio-system-prod2` | `10.40.178.223` | `10.40.178.224` | `*.apps.prod2.example.com` |
| `prod3` | `istio-system-prod3` | `10.40.178.225` | — none | `*.apps.prod3.example.com` |

| Topic | Decision |
|---|---|
| Default timeout | 120s as an Envoy per-route value, present on every VirtualService. Emitted by the onboarding template and injected by a Kyverno mutate rule when absent. |
| Shorter timeout for one service | `timeout` in that service's VirtualService. |
| Longer timeout for one endpoint | A specific `match` with a higher `timeout` **above** the catch-all in the same VirtualService. No second object. |
| Three environments | Three `Istio` CRs, three revision tags, disjoint discovery selectors. `prod3` has no external gateway component at all. |
| Gateway scaling | Replica floor 4, ceiling 20, aggressive scale-up, slow scale-down, spread across nodes and zones, 60s drain. |
| Access logs | A `Telemetry` resource per control plane logging only `response.code >= 400`. |
| Exposure | Hostname suffix declares it; `AuthorizationPolicy` on gateway SPIFFE identity enforces it. |

The sample YAML is untested and uses placeholder names, so each file needs adapting and a trial on a non-production cluster first.

---

## Timeouts without the router

Two timeouts apply to every external call and the shorter wins:

1. **F5 virtual server idle / receive timeout** — the outer ceiling.
2. **Envoy `timeout` on the VirtualService route** — the real control.

Three facts drive the design:

- **An Istio `Gateway` has no timeout field.** There is nowhere shared to put a default.
- **Istio has no mesh-wide default request timeout.** If a route omits `timeout`, Envoy applies none at all — the request can hang until the F5 ceiling.
- **The HAProxy annotation no longer exists as a control**, because there is no router hop.

So the 120s default cannot live on one shared object. It has to be present on every route, across roughly a thousand services. Two mechanisms, used together:

| Mechanism | What it gives you |
|---|---|
| Onboarding template always emits `timeout: 120s` | The author sees it and can change it deliberately |
| Kyverno **mutate** rule injects it when missing | It is true even for hand-written or legacy objects |

Neither alone is sufficient. The template is bypassable; the mutation is invisible.

| Case | Example | What to configure |
|---|---|---|
| Default | `app1.apps.prod1.example.com` needs 120s | Nothing. Template and mutation both supply it. |
| Shorter | A service that should fail after 30s | `timeout: 30s` in its VirtualService. |
| Longer | One endpoint needs 5 minutes | A `match` on the slow URI prefix with `timeout: 300s`, placed **above** the catch-all at 120s. Confirm the F5 virtual server for that hostname allows at least 300s. |

Points to keep in mind:

- **VirtualService matches are evaluated in order.** The specific match must come first. Reverse them and every request on that host gets 300s.
- **Set the F5 ceiling above the longest Envoy timeout you intend to allow.** If F5 cuts first, the Envoy timeout and any retry policy behind it never run, and the failure surfaces as a connection reset rather than a clean 504.
- **Never retry a long call.** `retries.attempts: 0` on a 300s route, or three attempts turn a five-minute timeout into fifteen minutes of held gateway capacity.
- **For the migration**, list every current per-application timeout above 120s. That list is now a set of VirtualService edits rather than a set of extra Routes — strictly less work than revision 1 implied.

---

## Three environments in one cluster

`prod1`, `prod2` and `prod3` run as three independent control planes, so any one can be upgraded, rolled back, or broken without touching the others.

**Why not one control plane with three tags.** A revision tag is an alias for a revision, and revisions are produced by an `Istio` CR. One `Istio` CR at one version produces exactly one revision, so three tags against it would be three names for the same istiod — upgrading `prod1` would upgrade all three. Tags separate rollout tracks *within* a control plane; separate `Istio` CRs separate *control planes*.

1. **Control planes:** three `Istio` resources named `prod1`, `prod2`, `prod3`, each in its own namespace, with `RevisionBased` update strategy so a canary upgrade is possible without a big-bang proxy restart.
2. **Revision tags:** three `IstioRevisionTag`s, each targeting its own `Istio` CR. Namespaces reference the tag, never a revision name, so an upgrade does not mean relabelling a thousand namespaces.
3. **Discovery selectors:** each control plane watches only namespaces labelled `istio-discovery=<env>`. The control-plane namespace needs that label too.
4. **Application namespaces:** two labels each, `istio-discovery=<env>` and `istio.io/rev=<env>`, and they must agree.
5. **Ingress:** each environment has its own gateway deployments, Gateway CRs, VIPs and certificate.

**The disjoint-selector rule is the one to get right.** If two control planes select the same namespace, both istiods watch it, both inject, and both push config to proxies that only ever connect to one of them. The symptom is config that looks correct and never takes effect, or takes effect intermittently. Using the environment name as the label *value* — rather than `enabled` — makes overlap impossible to create by accident.

**Only the cluster-wide Istio CNI is shared.** It is a node-level DaemonSet, not a per-mesh component: exactly one per cluster regardless of control-plane count. A second one causes two DaemonSets to fight over the same node CNI configuration directory.

**Each control plane has its own root CA**, so a `prod1` workload and a `prod2` workload cannot establish mTLS with each other at all — the trust bundles do not overlap. This suits the requirement that no traffic flows between environments, and it is stronger than a policy: cross-environment traffic must traverse an ingress gateway, and cannot be opened up by an `AuthorizationPolicy` edit alone.

### Version skew

Three CRs may run three different `spec.version` values, which is the main thing independence buys. Two constraints:

- Stay within one or two minor versions across environments. The shared `IstioCNI` and Kubernetes API are the common substrate.
- **Upgrade `IstioCNI` first**, to at least the newest control-plane version you intend to run. A CNI older than a control plane is the unsupported direction.

A typical promotion: raise `prod3`, confirm its workloads restart cleanly onto the new revision, then `prod2`, then `prod1`.

---

## Exposure model

`prod1` and `prod2` serve public traffic. `prod3` does not — and the control is that **the external gateway component does not exist there**. No Deployment, no Service, no VIP, no public certificate, no ServiceAccount named `gw-external`. An exposure mistake in `prod3` has nothing to land on.

The hostname declares exposure:

| Domain | Meaning | Reachable from |
|---|---|---|
| `*.apps.<env>.example.com` | mesh-internal applications | intranet only |
| `app-x-<env>.example.com` | applications approved for public exposure | intranet **and** internet |

Every application gets an internal name. Exposed applications get an **additional** public name. Because the suffix is visible in the VirtualService, promotion appears in a code-review diff rather than being inferred from a label.

**The `-<env>` suffix on public names is mandatory.** Both `prod1` and `prod2` authorize `*.example.com` on their gateways, so without the suffix they would compete for one hostname and external DNS could only point at one.

### Which gateway a request reaches is decided by DNS

Istio has no say in it:

| Where the user is | `app-a.apps.prod1...` | `app-x-prod1.example.com` | anything `.prod3.` |
|---|---|---|---|
| Intranet | `.221` → prod1 gw-internal | `.221` → **prod1 gw-internal** | `.225` → prod3 gw-internal |
| Internet | no record → NXDOMAIN | `.222` → prod1 gw-external | no record → NXDOMAIN |

Note the second column. An intranet user reaching an *exposed* app still lands on the **internal** gateway, because internal DNS points every name at the internal VIP. That is why `gw-internal` in `prod1` and `prod2` carries the public certificate and serves `*.example.com` as a second TLS server. Omit it and every exposed application works perfectly from the internet and 404s from inside the company — a failure nobody tests for.

### Two layers, not one

Routing alone fails open: one wrong line and an app is reachable from a gateway it should not be. An `AuthorizationPolicy` keyed on the gateway's SPIFFE identity makes exposure require **two** independent mistakes:

```
cluster.local/ns/istio-ingress-prod1/sa/gw-internal
cluster.local/ns/istio-ingress-prod1/sa/gw-external
cluster.local/ns/istio-ingress-prod2/sa/gw-internal
cluster.local/ns/istio-ingress-prod2/sa/gw-external
cluster.local/ns/istio-ingress-prod3/sa/gw-internal
```

Because the gateway *namespace* is part of the identity, the same policy also blocks reach from another environment's gateways. This requires STRICT mTLS in each mesh root namespace — without it `source.principal` is empty and the policy denies everything.

### Port names are load-bearing

`gw-internal` in `prod1` and `prod2` has **two TLS servers on one listener**, selected by SNI. Istio keys the route configuration partly on the server's port name, so `https-apps` and `https-pub` must stay distinct. Name both `https` and the route configs collide on merge: one domain silently stops resolving while both objects keep reporting healthy. That is the classic SSL 404.

Port names do **not** need to be unique across environments — merging only happens between Gateway CRs sharing a selector and port, and selectors match within a namespace.

---

## Gateway pod tuning

Traffic swings between roughly 10 and 10,000 transactions per second, so the gateways are sized for the start of a peak and scale quickly from there. Values are starting points to confirm with load tests — `scripts/loadtest-gateway.sh` is built for exactly that.

| Area | Setting | Why |
|---|---|---|
| CPU and memory | Request 2 CPU / 1Gi, limit 4 CPU / 2Gi | Envoy is CPU-bound, and a tight limit shows up as p99 latency rather than as visible throttling. |
| Replica floor | Minimum 4, maximum 20 | An HPA reacts only after a spike lands, so the floor must absorb the first minute. |
| HPA target | 50% CPU | Leaves headroom for bursts. |
| Scale-up | No stabilization window, may double every 30s | Reacts immediately to a surge. |
| Scale-down | After 10 calm minutes, at most 10% per minute | Avoids shrinking between bursts of a batch window. |
| Draining | `terminationDrainDuration: 60s`, grace period 90s | Scale-down and rollouts do not cut live requests. Drain must be shorter than the grace period, or the kubelet kills the proxy mid-drain. |
| Spread | Topology spread across nodes and zones | One node failure cannot take out most gateways. |
| Disruption budget | At most one pod unavailable | Protects capacity during node drains. |
| Rollouts | `maxUnavailable: 0` | Capacity never drops during an upgrade. |
| Config size | `PILOT_FILTER_GATEWAY_CLUSTER_CONFIG: "true"` | Each gateway receives config only for the apps routed through it. At 1000 apps this is the difference between a ~400MB proxy and a ~40MB one. |

### Price this before committing

Five gateways at a floor of 4 replicas requesting 2 CPU each is **40 CPU and 20 GiB reserved** before a single application runs — plus six istiod pods. On a shared cluster that is a real conversation with whoever owns capacity.

Two levers if that is too much:

- Lower the floor in `prod3`, which is internal-only and probably does not see the 10k TPS peaks.
- Drop the request to 1 CPU and keep the 4 CPU limit, accepting burstable QoS. This halves the reservation but makes the pods evictable under node pressure — a poor trade for an ingress tier.

### Two further options for the uneven load

- **Scheduled scaling.** Batch windows are predictable, so the custom metrics autoscaler can raise the replica floor before they start. It **replaces** the HPA — only one of the two may target a deployment.
- **Separate batch gateway.** A dedicated gateway deployment for batch-style traffic stops a batch surge from starving online users. With three environments this is worth considering in whichever one carries the batch load, rather than everywhere.

The F5 virtual servers in front of the gateways need the same sizing attention the router pods used to.

### What the gateway does not give you: DDoS protection

Envoy has **overload protection**, which keeps the gateway from falling over and shields backends. That is not DDoS mitigation. A volumetric attack saturates the circuit before Envoy sees a packet, and an L7 flood still costs TLS handshake CPU even when rejected.

Two things specific to this design:

- **F5 SNAT makes per-IP rate limiting useless at the gateway.** Envoy sees the F5 self-IP as the client for every request. Rate limiting must key on JWT subject, API key or hostname — or you need PROXY protocol on the F5 virtual server.
- **TLS passthrough means F5 cannot do L7 inspection.** ASM/Advanced WAF cannot see inside the stream. That is the cost of preserving SNI and ALPN, and it is worth stating to the security team explicitly rather than discovering it during an incident.

Worth doing now: set `max_concurrent_streams` explicitly on the gateway listener. HTTP/2 rapid reset (CVE-2023-44487) exploits stream multiplexing, and this design is deliberately end-to-end h2. Patched Istio versions handle it; an explicit cap is cheap insurance. The `GatewayConnectionSurge` alert in `09-monitoring.yaml` matters more than any Envoy-level mitigation — detecting the anomaly beats absorbing it.

---

## Access logging: errors only

An Istio `Telemetry` resource with a CEL filter on the response code stops the proxies logging every call. At 10,000 TPS this is the largest single log source in the cluster.

- **Filter:** `response.code >= 400` logs client and server errors. `>= 500` logs server errors only.
- **Mesh-wide:** a `Telemetry` resource in the control-plane namespace covers every gateway and sidecar on that revision, so all three environments need one.
- **Gateways only:** the same resource in the gateway namespace with a selector on the gateway label leaves sidecars unchanged.
- **Trade-off:** successful calls no longer appear in the logs, so traffic volume and latency have to come from metrics. In this design that is already true — Instana owns application metrics and the gateway `PodMonitor` owns Envoy's.

**Prefer `>= 400` over `>= 500`.** The 404 triage workflow depends on access logs: `response_flags: NR` (no route) appears on a 404, which a `>= 500` filter would hide. That is the single most useful line when a VirtualService is misconfigured.

For an investigation, a narrower `Telemetry` in the application namespace restores full logging for one workload without editing the mesh-wide resource. Delete it afterwards.

---

## Monitoring

With three control planes, **every metric must carry an environment label** or the alerts become unusable — a rejected config push in `prod3` looks identical to one in `prod1`. The `ServiceMonitor` and `PodMonitor` objects relabel to `mesh_env`, and every alert groups by it.

`IstioConfigRejected` is the highest-value alert: a rejected xDS push means every gateway in that environment is serving a **stale** route table, which presents to application teams as intermittent, inexplicable 404s on apps that worked yesterday.

`IstioEnvironmentMissingMetrics` catches the quiet failure — a control plane whose `ServiceMonitor` was never applied looks healthy precisely because it alerts on nothing.

---

## Bundle contents

Everything below ships in `ossm3-shared-gateway.zip`. Nothing has been run against a cluster; all YAML parses and all scripts pass `bash -n`.

```
ossm3-shared-gateway/
├── OSSM_3_shared_gateway_design_summary.md   this document
├── three-env-dataflow.svg                    ingress data flow diagram
├── scripts/
│   ├── 00-bootstrap-namespaces.sh            namespaces + labels, with verification
│   ├── render-gateways.sh                    template → per-environment manifests
│   ├── gen-pki.sh                            two-tier CA + wildcard leaf (verified)
│   ├── validate-mesh.sh                      full-stack checks, exit 1 on failure
│   └── loadtest-gateway.sh                   drive load, sample HPA, read the timeline
├── manifests/
│   ├── 01-metallb.yaml                       pool + L2 (BGP alternative commented)
│   ├── 02-istio-cni.yaml                     ONE for the cluster
│   ├── 03-istio-controlplanes.yaml           3 Istio CRs + 3 revision tags
│   ├── 04-gateway-workloads.template.yaml    SA, Deployment, Service, PDB, HPA
│   ├── 05-gateways.yaml                      5 Gateway CRs
│   ├── 06-security.yaml                      PeerAuthentication ×3 + authz examples
│   ├── 07-telemetry-access-logs.yaml         errors-only logging per mesh
│   ├── 08-app-onboarding-examples.yaml       VirtualService / Sidecar / DestinationRule
│   ├── 09-monitoring.yaml                    ServiceMonitor, PodMonitor, alerts
│   └── 10-kyverno-guardrails.yaml            timeout mutation + environment rules
└── rendered/                                 output of render-gateways.sh
    ├── 04-gateway-workloads-prod1.yaml       10 objects (internal + external)
    ├── 04-gateway-workloads-prod2.yaml       10 objects (internal + external)
    └── 04-gateway-workloads-prod3.yaml        5 objects (internal only)
```

### Apply order

```bash
./scripts/00-bootstrap-namespaces.sh prod1:app-a prod1:app-x prod3:batch-svc

oc apply -f manifests/01-metallb.yaml
oc apply -f manifests/02-istio-cni.yaml          # wait for Healthy
oc apply -f manifests/03-istio-controlplanes.yaml
# verify three DISTINCT revisions before continuing:
for e in prod1 prod2 prod3; do
  echo -n "$e -> "; oc get istiorevisiontag $e -o jsonpath='{.status.istiodRef.name}{"\n"}'
done

./scripts/gen-pki.sh                             # lab only; use Vault/cert-manager for real
# create wildcard-apps-cert in each istio-ingress-<env>
# create wildcard-pub-cert in prod1 and prod2 ONLY

./scripts/render-gateways.sh
for e in prod1 prod2 prod3; do
  oc apply -f rendered/04-gateway-workloads-$e.yaml
done

oc apply -f manifests/05-gateways.yaml
oc apply -f manifests/06-security.yaml
oc apply -f manifests/07-telemetry-access-logs.yaml
oc apply -f manifests/09-monitoring.yaml
oc apply -f manifests/10-kyverno-guardrails.yaml  # start in Audit mode

./scripts/validate-mesh.sh
```

---

## Embedded file contents

The full text of every file follows, so this document stands alone if the zip is separated from it.

### `scripts/00-bootstrap-namespaces.sh`

```bash
#!/usr/bin/env bash
# =============================================================================
# Create and label every namespace the mesh needs.
#
#   - one shared CNI namespace               (cluster-wide, all environments)
#   - one control-plane namespace per env    (istio-system-<env>)
#   - one gateway namespace per env          (istio-ingress-<env>)
#   - optional application namespaces        (passed as arguments)
#
# The labels are the load-bearing part. Two labels must agree on every
# namespace that participates in a mesh:
#
#   istio-discovery=<env>   which control plane WATCHES the namespace
#   istio.io/rev=<env>      which control plane INJECTS into the namespace
#
# Setting them to different environments produces a namespace watched by one
# control plane and injected by another. Nothing errors; config simply never
# takes effect. This script always writes them together so that cannot happen.
#
# Usage:
#   ./00-bootstrap-namespaces.sh                      # platform namespaces only
#   ./00-bootstrap-namespaces.sh prod1:app-a prod1:app-b prod3:batch-svc
#
# Each argument is <env>:<namespace>.
# =============================================================================
set -euo pipefail

ENVIRONMENTS=("prod1" "prod2" "prod3")
EXTERNAL_ENVIRONMENTS=("prod1" "prod2")   # prod3 is internal-only, by design
CNI_NAMESPACE="istio-cni"

say() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }

ensure_ns() {
  local ns="$1"
  if oc get ns "$ns" >/dev/null 2>&1; then
    echo "    namespace/$ns already exists"
  else
    oc create ns "$ns"
  fi
}

is_external_env() {
  local e="$1"
  for x in "${EXTERNAL_ENVIRONMENTS[@]}"; do [ "$x" = "$e" ] && return 0; done
  return 1
}

# -----------------------------------------------------------------------------
# 1. Shared CNI namespace
# -----------------------------------------------------------------------------
# IstioCNI is a NODE-level DaemonSet, not a per-mesh component. There is exactly
# one for the whole cluster no matter how many control planes run on it. A
# second one causes two DaemonSets to fight over the same node CNI config
# directory.
say "Shared CNI namespace"
ensure_ns "$CNI_NAMESPACE"

# -----------------------------------------------------------------------------
# 2. Control-plane and gateway namespaces, one pair per environment
# -----------------------------------------------------------------------------
for env in "${ENVIRONMENTS[@]}"; do
  say "Environment: $env"

  cp_ns="istio-system-$env"
  gw_ns="istio-ingress-$env"

  ensure_ns "$cp_ns"
  ensure_ns "$gw_ns"

  # The control-plane namespace must carry its own discovery label, or istiod
  # does not watch the namespace it is running in.
  oc label ns "$cp_ns" "istio-discovery=$env" --overwrite

  # The gateway namespace needs both: discovery so its istiod watches it,
  # and the revision label so gateway pods get injected from the right tag.
  oc label ns "$gw_ns" "istio-discovery=$env" --overwrite
  oc label ns "$gw_ns" "istio.io/rev=$env"    --overwrite

  if is_external_env "$env"; then
    oc label ns "$gw_ns" "mesh-external=true" --overwrite
    echo "    $env: internal + external gateways"
  else
    oc label ns "$gw_ns" "mesh-external=false" --overwrite
    echo "    $env: internal gateway only (no external components)"
  fi
done

# -----------------------------------------------------------------------------
# 3. Application namespaces passed on the command line
# -----------------------------------------------------------------------------
if [ "$#" -gt 0 ]; then
  say "Application namespaces"
  for spec in "$@"; do
    env="${spec%%:*}"
    ns="${spec#*:}"

    if [ "$env" = "$spec" ] || [ -z "$ns" ]; then
      echo "    SKIP '$spec' — expected <env>:<namespace>" >&2
      continue
    fi

    valid=false
    for e in "${ENVIRONMENTS[@]}"; do [ "$e" = "$env" ] && valid=true; done
    if [ "$valid" != true ]; then
      echo "    SKIP '$spec' — unknown environment '$env'" >&2
      continue
    fi

    ensure_ns "$ns"
    oc label ns "$ns" "istio-discovery=$env" --overwrite
    oc label ns "$ns" "istio.io/rev=$env"    --overwrite
    oc label ns "$ns" "exposure=internal"    --overwrite
    echo "    $ns -> $env (exposure=internal)"
  done

  cat <<'NOTE'

    exposure=internal is the default for every new namespace.
    Only the platform team promotes a namespace to exposure=external, and only
    in prod1 or prod2. prod3 rejects the label at admission - there is no
    external gateway for it to unlock.
NOTE
fi

# -----------------------------------------------------------------------------
# 4. Verify every label pair agrees
# -----------------------------------------------------------------------------
say "Label verification"
printf '%-28s %-16s %-16s %s\n' NAMESPACE istio-discovery istio.io/rev VERDICT
oc get ns -o json | python3 -c '
import json, sys
data = json.load(sys.stdin)
bad = 0
for item in data["items"]:
    labels = item["metadata"].get("labels", {})
    disc = labels.get("istio-discovery")
    rev  = labels.get("istio.io/rev")
    if disc is None and rev is None:
        continue
    name = item["metadata"]["name"]
    if disc == rev:
        verdict = "ok"
    elif rev is None:
        verdict = "watched, not injected"
    elif disc is None:
        verdict = "MISMATCH: injected but not watched"
        bad += 1
    else:
        verdict = "MISMATCH: different environments"
        bad += 1
    print("%-28s %-16s %-16s %s" % (name, disc or "-", rev or "-", verdict))
sys.exit(1 if bad else 0)
' || {
  echo
  echo "One or more namespaces have disagreeing labels. Fix before continuing:" >&2
  echo "  oc label ns <ns> istio-discovery=<env> istio.io/rev=<env> --overwrite" >&2
  exit 1
}

say "Done"
cat <<'NEXT'
Namespaces are ready. Apply the manifests in order:

  oc apply -f manifests/01-metallb-pool.yaml
  oc apply -f manifests/02-istio-cni.yaml            # ONE for the cluster
  oc apply -f manifests/03-istio-controlplanes.yaml  # three Istio CRs
  oc apply -f manifests/04-revision-tags.yaml
  ...

"watched, not injected" is expected on control-plane namespaces: istiod runs
there, it is not injected with a sidecar.
NEXT
```

### `scripts/render-gateways.sh`

```bash
#!/usr/bin/env bash
# =============================================================================
# Render per-environment gateway manifests from the template.
#
# Produces:
#   rendered/04-gateway-workloads-prod1.yaml   internal + external
#   rendered/04-gateway-workloads-prod2.yaml   internal + external
#   rendered/04-gateway-workloads-prod3.yaml   internal ONLY
#
# For prod3 the block between the EXTERNAL-BEGIN and EXTERNAL-END markers is
# removed entirely, so the rendered file contains no external Deployment,
# Service, ServiceAccount or HPA. That is the point: prod3 has no external
# component to misconfigure.
#
# Usage:  ./render-gateways.sh [output-dir]
# =============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
TEMPLATE="$SCRIPT_DIR/../manifests/04-gateway-workloads.template.yaml"
OUT_DIR="${1:-$SCRIPT_DIR/../rendered}"

[ -f "$TEMPLATE" ] || { echo "Template not found: $TEMPLATE" >&2; exit 1; }
mkdir -p "$OUT_DIR"

# env : internal VIP : external VIP ("-" means no external gateway)
TARGETS=(
  "prod1:10.40.178.221:10.40.178.222"
  "prod2:10.40.178.223:10.40.178.224"
  "prod3:10.40.178.225:-"
)

for target in "${TARGETS[@]}"; do
  IFS=':' read -r env vip_int vip_ext <<<"$target"
  out="$OUT_DIR/04-gateway-workloads-$env.yaml"

  if [ "$vip_ext" = "-" ]; then
    # Strip the external block, markers included.
    awk '/^# EXTERNAL-BEGIN$/{skip=1} !skip{print} /^# EXTERNAL-END$/{skip=0}' \
      "$TEMPLATE" > "$out.tmp"
    note="internal only"
  else
    # Keep everything, drop just the marker comment lines.
    grep -v -E '^# EXTERNAL-(BEGIN|END)$' "$TEMPLATE" > "$out.tmp"
    note="internal + external"
  fi

  sed -e "s|__ENV__|$env|g" \
      -e "s|__VIP_INTERNAL__|$vip_int|g" \
      -e "s|__VIP_EXTERNAL__|$vip_ext|g" \
      "$out.tmp" > "$out"
  rm -f "$out.tmp"

  # Fail loudly rather than shipping a manifest with an unsubstituted field.
  if grep -q '__[A-Z_]*__' "$out"; then
    echo "ERROR: unresolved placeholder in $out" >&2
    grep -n '__[A-Z_]*__' "$out" >&2
    exit 1
  fi

  printf '  %-44s %s\n' "$(basename "$out")" "$note"
done

echo
echo "Rendered into: $OUT_DIR"
echo "Apply with:"
echo "  for e in prod1 prod2 prod3; do oc apply -f $OUT_DIR/04-gateway-workloads-\$e.yaml; done"
```

### `scripts/validate-mesh.sh`

```bash
#!/usr/bin/env bash
# =============================================================================
# Full-stack validation for the three-environment mesh.
#
# Read-only. Run it after every platform change and before handing the cluster
# to application teams.
#
#   ./validate-mesh.sh              platform checks only
#   ./validate-mesh.sh --with-dns   also check DNS and live TLS (needs dig)
#
# Exit code 0 = all checks passed, 1 = at least one FAIL.
# =============================================================================
set -uo pipefail

ENVIRONMENTS=("prod1" "prod2" "prod3")
EXTERNAL_ENVIRONMENTS=("prod1" "prod2")
declare -A VIP_INTERNAL=( [prod1]=10.40.178.221 [prod2]=10.40.178.223 [prod3]=10.40.178.225 )
declare -A VIP_EXTERNAL=( [prod1]=10.40.178.222 [prod2]=10.40.178.224 )

WITH_DNS=false
[ "${1:-}" = "--with-dns" ] && WITH_DNS=true

PASS=0; FAIL=0; WARN=0
ok()   { printf '  \033[32mPASS\033[0m  %s\n' "$*"; PASS=$((PASS+1)); }
bad()  { printf '  \033[31mFAIL\033[0m  %s\n' "$*"; FAIL=$((FAIL+1)); }
warn() { printf '  \033[33mWARN\033[0m  %s\n' "$*"; WARN=$((WARN+1)); }
head() { printf '\n\033[1m== %s\033[0m\n' "$*"; }

has_external() {
  for e in "${EXTERNAL_ENVIRONMENTS[@]}"; do [ "$e" = "$1" ] && return 0; done
  return 1
}

# -----------------------------------------------------------------------------
head "1. IstioCNI - exactly one for the cluster"
# -----------------------------------------------------------------------------
cni_count=$(oc get istiocni --no-headers 2>/dev/null | wc -l | tr -d ' ')
if [ "$cni_count" = "1" ]; then
  state=$(oc get istiocni -o jsonpath='{.items[0].status.state}' 2>/dev/null)
  [ "$state" = "Healthy" ] && ok "one IstioCNI, Healthy" || bad "IstioCNI state is '$state'"
else
  bad "found $cni_count IstioCNI objects - must be exactly 1 (two DaemonSets fight over node CNI config)"
fi

# -----------------------------------------------------------------------------
head "2. Three control planes, three distinct revisions"
# -----------------------------------------------------------------------------
declare -A SEEN_REVISION
for e in "${ENVIRONMENTS[@]}"; do
  state=$(oc get istio "$e" -o jsonpath='{.status.state}' 2>/dev/null)
  [ "$state" = "Healthy" ] && ok "Istio/$e Healthy" || bad "Istio/$e state is '${state:-missing}'"

  rev=$(oc get istiorevisiontag "$e" -o jsonpath='{.status.istiodRef.name}' 2>/dev/null)
  if [ -z "$rev" ]; then
    bad "tag $e does not resolve to a revision"
  elif [ -n "${SEEN_REVISION[$rev]:-}" ]; then
    bad "tag $e resolves to '$rev', already used by '${SEEN_REVISION[$rev]}' - these are NOT separate control planes"
  else
    SEEN_REVISION[$rev]="$e"
    ok "tag $e -> $rev"
  fi
done

# -----------------------------------------------------------------------------
head "3. Discovery selectors are disjoint"
# -----------------------------------------------------------------------------
# Two control planes selecting one namespace is the subtlest failure in this
# design: config looks correct and never takes effect, or does so intermittently.
dup=$(oc get ns -o json | python3 -c '
import json,sys,collections
d=collections.Counter()
for i in json.load(sys.stdin)["items"]:
    v=i["metadata"].get("labels",{}).get("istio-discovery")
    if v: d[v]+=1
print(" ".join(sorted(d)))
')
ok "istio-discovery values in use: ${dup:-none}"
for e in "${ENVIRONMENTS[@]}"; do
  sel=$(oc get istio "$e" -o jsonpath='{.spec.values.meshConfig.discoverySelectors[0].matchLabels.istio-discovery}' 2>/dev/null)
  [ "$sel" = "$e" ] && ok "$e selects istio-discovery=$e" \
                    || bad "$e selects '${sel:-unset}' - expected '$e'"
done

# -----------------------------------------------------------------------------
head "4. Namespace labels agree"
# -----------------------------------------------------------------------------
mismatch=$(oc get ns -o json | python3 -c '
import json,sys
out=[]
for i in json.load(sys.stdin)["items"]:
    l=i["metadata"].get("labels",{})
    d,r=l.get("istio-discovery"),l.get("istio.io/rev")
    if r and d!=r: out.append("%s (discovery=%s rev=%s)"%(i["metadata"]["name"],d,r))
print("; ".join(out))
')
[ -z "$mismatch" ] && ok "every injected namespace is watched by the same control plane" \
                   || bad "label mismatch: $mismatch"

# -----------------------------------------------------------------------------
head "5. Gateways, VIPs and certificates"
# -----------------------------------------------------------------------------
for e in "${ENVIRONMENTS[@]}"; do
  ns="istio-ingress-$e"

  ip=$(oc -n "$ns" get svc istio-gw-internal -o jsonpath='{.status.loadBalancer.ingress[0].ip}' 2>/dev/null)
  [ "$ip" = "${VIP_INTERNAL[$e]}" ] && ok "$e internal VIP $ip" \
                                    || bad "$e internal VIP is '${ip:-pending}', expected ${VIP_INTERNAL[$e]}"

  oc -n "$ns" get secret wildcard-apps-cert >/dev/null 2>&1 \
    && ok "$e wildcard-apps-cert present" \
    || bad "$e wildcard-apps-cert MISSING - gateway will reset TLS connections with 0 bytes read"

  if has_external "$e"; then
    ip=$(oc -n "$ns" get svc istio-gw-external -o jsonpath='{.status.loadBalancer.ingress[0].ip}' 2>/dev/null)
    [ "$ip" = "${VIP_EXTERNAL[$e]}" ] && ok "$e external VIP $ip" \
                                      || bad "$e external VIP is '${ip:-pending}', expected ${VIP_EXTERNAL[$e]}"
    oc -n "$ns" get secret wildcard-pub-cert >/dev/null 2>&1 \
      && ok "$e wildcard-pub-cert present on both gateways" \
      || bad "$e wildcard-pub-cert MISSING - exposed apps 404 from the intranet"
  else
    # prod3: absence is the control. Anything external here is a finding.
    if oc -n "$ns" get deploy,svc,sa 2>/dev/null | grep -qi external; then
      bad "$e has external components - it is meant to be internal-only"
    else
      ok "$e has no external gateway components"
    fi
    if oc -n "$ns" get secret wildcard-pub-cert >/dev/null 2>&1; then
      bad "$e holds the public certificate - that key has no business in an internal-only environment"
    else
      ok "$e holds no public key material"
    fi
  fi
done

# -----------------------------------------------------------------------------
head "6. mTLS STRICT in every mesh root"
# -----------------------------------------------------------------------------
# Without this, source.principal is empty and every AuthorizationPolicy that
# matches on principals denies everything.
for e in "${ENVIRONMENTS[@]}"; do
  mode=$(oc -n "istio-system-$e" get peerauthentication default -o jsonpath='{.spec.mtls.mode}' 2>/dev/null)
  [ "$mode" = "STRICT" ] && ok "$e mTLS STRICT" \
                         || bad "$e mTLS is '${mode:-missing}' - exposure enforcement will not work"
done

# -----------------------------------------------------------------------------
head "7. Gateway capacity headroom"
# -----------------------------------------------------------------------------
for e in "${ENVIRONMENTS[@]}"; do
  for g in internal external; do
    has_external "$e" || [ "$g" = internal ] || continue
    hpa="istio-gw-$g"
    cur=$(oc -n "istio-ingress-$e" get hpa "$hpa" -o jsonpath='{.status.currentReplicas}' 2>/dev/null)
    max=$(oc -n "istio-ingress-$e" get hpa "$hpa" -o jsonpath='{.spec.maxReplicas}' 2>/dev/null)
    [ -z "$cur" ] && continue
    if [ "$cur" -ge "$max" ] 2>/dev/null; then
      warn "$e/$g at max replicas ($cur/$max) - no headroom"
    else
      ok "$e/$g replicas $cur/$max"
    fi
  done
done

# -----------------------------------------------------------------------------
head "8. Cross-environment isolation"
# -----------------------------------------------------------------------------
# Each mesh hostname must be served ONLY by its own internal gateway. A
# hostname appearing on another environment's gateway is a leak, not a 404.
for target in "${ENVIRONMENTS[@]}"; do
  host_suffix="apps.$target.example.com"
  for via in "${ENVIRONMENTS[@]}"; do
    pod=$(oc -n "istio-ingress-$via" get pod -l istio=gw-internal \
            -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
    [ -z "$pod" ] && continue
    n=$(istioctl -n "istio-ingress-$via" proxy-config routes "$pod" -o json 2>/dev/null \
          | grep -c "$host_suffix")
    if [ "$via" = "$target" ]; then
      [ "$n" -gt 0 ] && ok "$host_suffix served by $via" \
                     || warn "$host_suffix has no routes on $via (no apps onboarded yet?)"
    else
      [ "$n" -eq 0 ] && ok "$host_suffix absent from $via" \
                     || bad "LEAK: $host_suffix has $n routes on $via"
    fi
  done
done

# -----------------------------------------------------------------------------
head "9. Config validity"
# -----------------------------------------------------------------------------
for e in "${ENVIRONMENTS[@]}"; do
  if istioctl analyze -A --revision "$e" >/tmp/analyze-$e.txt 2>&1; then
    ok "$e: istioctl analyze clean"
  else
    warn "$e: istioctl analyze reported findings (see /tmp/analyze-$e.txt)"
  fi
done

# -----------------------------------------------------------------------------
if $WITH_DNS; then
head "10. DNS and live TLS"
# -----------------------------------------------------------------------------
  command -v dig >/dev/null || warn "dig not installed - skipping DNS checks"
  if command -v dig >/dev/null; then
    for e in "${ENVIRONMENTS[@]}"; do
      got=$(dig +short "app-probe.apps.$e.example.com" | tail -1)
      [ "$got" = "${VIP_INTERNAL[$e]}" ] && ok "$e wildcard resolves to ${VIP_INTERNAL[$e]}" \
                                         || bad "$e wildcard resolves to '${got:-NXDOMAIN}'"
    done
  fi
  for e in "${ENVIRONMENTS[@]}"; do
    host="app-probe.apps.$e.example.com"
    out=$(echo | timeout 10 openssl s_client -connect "${VIP_INTERNAL[$e]}:443" \
            -servername "$host" -alpn h2 2>/dev/null)
    echo "$out" | grep -q 'ALPN protocol: h2' \
      && ok "$e negotiates HTTP/2" \
      || bad "$e did not negotiate h2 - is something terminating TLS in front of Envoy?"
  done
fi

# -----------------------------------------------------------------------------
printf '\n\033[1m== Summary\033[0m\n  %d passed, %d failed, %d warnings\n' "$PASS" "$FAIL" "$WARN"
[ "$FAIL" -eq 0 ] || exit 1
```

### `scripts/loadtest-gateway.sh`

```bash
#!/usr/bin/env bash
# =============================================================================
# Gateway load test and HPA observation.
#
# The tuning values in 04-gateway-workloads.template.yaml are starting points.
# This script is how you turn them into measured values. It drives load at a
# target gateway while sampling HPA replicas and per-pod CPU every 5 seconds,
# then prints a timeline so you can read off two numbers that matter:
#
#   1. How long the replica FLOOR holds before the HPA reacts.
#      The HPA only sees CPU after a spike has landed, then needs a scrape
#      interval plus its own period. If the floor cannot absorb that window,
#      raise minReplicas - do not tune the HPA harder.
#
#   2. How long scale-up actually takes to add capacity.
#      Compare against the 30s doubling policy. If pods take 40s to become
#      ready, the effective reaction time is the sum, not the policy period.
#
# Usage:
#   ./loadtest-gateway.sh <host> <vip> [duration-seconds] [concurrency]
#
#   ./loadtest-gateway.sh app-a.apps.prod1.example.com 10.40.178.221 180 200
#
# Requires: hey (preferred) or wrk. Falls back to parallel curl, which is
# fine for a smoke test but will not reach peak-realistic rates.
#
# Run against a NON-PRODUCTION environment, or a production environment during
# an agreed window. This generates real load.
# =============================================================================
set -uo pipefail

HOST="${1:?usage: $0 <host> <vip> [duration] [concurrency]}"
VIP="${2:?usage: $0 <host> <vip> [duration] [concurrency]}"
DURATION="${3:-180}"
CONCURRENCY="${4:-200}"
PATH_SUFFIX="${PATH_SUFFIX:-/health}"

# Derive the gateway namespace from the hostname's environment label.
ENV_NAME=$(echo "$HOST" | sed -n 's/.*\.apps\.\([^.]*\)\.example\.com/\1/p')
[ -z "$ENV_NAME" ] && ENV_NAME="prod1"
GW_NS="istio-ingress-$ENV_NAME"
GW_LABEL="${GW_LABEL:-istio=gw-internal}"

echo "Host         : $HOST"
echo "VIP          : $VIP"
echo "Gateway ns   : $GW_NS  ($GW_LABEL)"
echo "Duration     : ${DURATION}s at concurrency $CONCURRENCY"
echo

BASELINE=$(oc -n "$GW_NS" get deploy -l "$GW_LABEL" -o jsonpath='{.items[0].status.readyReplicas}' 2>/dev/null)
echo "Baseline ready replicas: ${BASELINE:-unknown}"
echo

SAMPLES="$(mktemp)"
trap 'rm -f "$SAMPLES"' EXIT

# --- sampler ----------------------------------------------------------------
sample_loop() {
  local start; start=$(date +%s)
  while true; do
    local now elapsed desired ready cpu
    now=$(date +%s); elapsed=$((now - start))
    desired=$(oc -n "$GW_NS" get hpa -o jsonpath='{.items[0].status.desiredReplicas}' 2>/dev/null)
    ready=$(oc -n "$GW_NS" get deploy -l "$GW_LABEL" -o jsonpath='{.items[0].status.readyReplicas}' 2>/dev/null)
    cpu=$(oc -n "$GW_NS" adm top pod -l "$GW_LABEL" --no-headers 2>/dev/null \
            | awk '{gsub(/m$/,"",$2); s+=$2} END {if (NR) printf "%.1f", s/NR/1000; else print "-"}')
    printf '%4ss  desired=%-4s ready=%-4s avgCPU=%s\n' \
      "$elapsed" "${desired:--}" "${ready:--}" "${cpu:--}" | tee -a "$SAMPLES"
    sleep 5
  done
}

sample_loop &
SAMPLER=$!
trap 'kill $SAMPLER 2>/dev/null; rm -f "$SAMPLES"' EXIT

# --- load generator ---------------------------------------------------------
URL="https://${HOST}${PATH_SUFFIX}"
echo "Generating load against $URL"
echo

if command -v hey >/dev/null 2>&1; then
  hey -z "${DURATION}s" -c "$CONCURRENCY" -disable-keepalive=false \
      -host "$HOST" "https://${VIP}${PATH_SUFFIX}" 2>&1 | tail -30
elif command -v wrk >/dev/null 2>&1; then
  wrk -t8 -c"$CONCURRENCY" -d"${DURATION}s" \
      -H "Host: $HOST" "https://${VIP}${PATH_SUFFIX}" 2>&1 | tail -20
else
  echo "Neither hey nor wrk found - falling back to parallel curl."
  echo "Rates will be far below peak. Install hey for a real test."
  END=$(( $(date +%s) + DURATION ))
  for _ in $(seq 1 "$CONCURRENCY"); do
    (
      while [ "$(date +%s)" -lt "$END" ]; do
        curl -sk -o /dev/null --resolve "${HOST}:443:${VIP}" "$URL"
      done
    ) &
  done
  wait
fi

kill $SAMPLER 2>/dev/null
sleep 1

# --- report -----------------------------------------------------------------
cat <<'REPORT'

================================ READ THE TIMELINE ============================

Look for three moments in the samples above:

  t=0          load starts. Replicas should still be at the FLOOR.
  t=?          desired replicas first increases. That gap is your blind spot -
               the window the floor alone has to absorb. If requests failed
               before this point, minReplicas is too low.
  t=?          ready catches up to desired. The difference between "desired
               rose" and "ready caught up" is pod startup plus readiness, and
               it adds to every scale-up regardless of HPA policy.

Then check against the tuning targets:

  avgCPU at steady state     should sit near 50% of the 4-core limit (~2.0)
                             Much lower: the floor is over-provisioned.
                             Near 4.0: requests are queueing - raise the limit
                             or the floor, and expect p99 latency spikes.

  desired never reached max  if it pinned at 20, the ceiling is too low and
                             GatewayAtMaxReplicas would have fired.

Scale-down is deliberately slow (10 calm minutes, then 10%/min). Watch for the
fleet shrinking BETWEEN bursts of a batch window - if it does, lengthen
scaleDown.stabilizationWindowSeconds rather than raising the floor.
===============================================================================
REPORT

echo
echo "Post-test state:"
oc -n "$GW_NS" get hpa
oc -n "$GW_NS" get deploy -l "$GW_LABEL"
```

### `scripts/gen-pki.sh`

```bash
#!/usr/bin/env bash
# =============================================================================
# Two-tier self-signed PKI: Root CA -> Intermediate CA -> Wildcard leaf
# For development / lab / PoC use.
# =============================================================================
set -euo pipefail

# ---- Configuration ----------------------------------------------------------
DOMAIN="${DOMAIN:-mesh.example.com}"
ORG="${ORG:-Example Corp}"
COUNTRY="${COUNTRY:-US}"
OUTDIR="${OUTDIR:-./pki}"

ROOT_DAYS=3650      # 10 years
INT_DAYS=1825       # 5 years
LEAF_DAYS=397       # max accepted by modern browsers

rm -rf "$OUTDIR"; mkdir -p "$OUTDIR"; cd "$OUTDIR"

# =============================================================================
# 1. ROOT CA
# =============================================================================
cat > root-ca.cnf <<EOF
[req]
distinguished_name = dn
x509_extensions    = v3_ca
prompt             = no

[dn]
C  = $COUNTRY
O  = $ORG
CN = $ORG Root CA

[v3_ca]
basicConstraints       = critical, CA:TRUE, pathlen:1
keyUsage               = critical, keyCertSign, cRLSign
subjectKeyIdentifier   = hash
EOF

openssl genrsa -out root-ca.key 4096
chmod 400 root-ca.key

openssl req -x509 -new -key root-ca.key -sha256 -days "$ROOT_DAYS" \
  -config root-ca.cnf -out root-ca.crt

echo "==> Root CA created"

# =============================================================================
# 2. INTERMEDIATE CA
# =============================================================================
cat > intermediate-ca.cnf <<EOF
[req]
distinguished_name = dn
prompt             = no

[dn]
C  = $COUNTRY
O  = $ORG
CN = $ORG Intermediate CA
EOF

# Extensions applied by the ROOT when signing the intermediate.
# pathlen:0 means this CA cannot issue further CAs -- only leaf certs.
cat > intermediate-ext.cnf <<EOF
basicConstraints       = critical, CA:TRUE, pathlen:0
keyUsage               = critical, keyCertSign, cRLSign
subjectKeyIdentifier   = hash
authorityKeyIdentifier = keyid:always, issuer
EOF

openssl genrsa -out intermediate-ca.key 4096
chmod 400 intermediate-ca.key

openssl req -new -key intermediate-ca.key -config intermediate-ca.cnf \
  -out intermediate-ca.csr

openssl x509 -req -in intermediate-ca.csr \
  -CA root-ca.crt -CAkey root-ca.key -CAcreateserial \
  -out intermediate-ca.crt -days "$INT_DAYS" -sha256 \
  -extfile intermediate-ext.cnf

echo "==> Intermediate CA created"

# =============================================================================
# 3. LEAF: WILDCARD SERVER CERTIFICATE
# =============================================================================
cat > leaf.cnf <<EOF
[req]
distinguished_name = dn
prompt             = no

[dn]
C  = $COUNTRY
O  = $ORG
CN = *.$DOMAIN
EOF

# SAN is what actually matters. Modern clients (Java 8u181+, all browsers)
# ignore CN entirely when any SAN is present.
#
# A DNS wildcard matches EXACTLY ONE label:
#   *.mesh.example.com  matches  app-a.mesh.example.com
#   *.mesh.example.com  does NOT match  app-a.eu.mesh.example.com
# Add each additional level explicitly.
cat > leaf-ext.cnf <<EOF
basicConstraints       = critical, CA:FALSE
keyUsage               = critical, digitalSignature, keyEncipherment
extendedKeyUsage       = serverAuth, clientAuth
subjectKeyIdentifier   = hash
authorityKeyIdentifier = keyid:always, issuer
subjectAltName         = @alt_names

[alt_names]
DNS.1 = *.$DOMAIN
DNS.2 = $DOMAIN
DNS.3 = *.eu.$DOMAIN
EOF

openssl genrsa -out leaf.key 2048
chmod 400 leaf.key

openssl req -new -key leaf.key -config leaf.cnf -out leaf.csr

openssl x509 -req -in leaf.csr \
  -CA intermediate-ca.crt -CAkey intermediate-ca.key -CAcreateserial \
  -out leaf.crt -days "$LEAF_DAYS" -sha256 \
  -extfile leaf-ext.cnf

echo "==> Leaf wildcard certificate created"

# =============================================================================
# 4. CHAIN ASSEMBLY
# =============================================================================
# tls.crt for the gateway = leaf FIRST, then intermediate. NO root.
# Order matters: TLS requires each cert to certify the one before it.
# The root is omitted because the client must already trust it -- shipping it
# wastes handshake bytes and does not make an untrusting client trust you.
cat leaf.crt intermediate-ca.crt > fullchain.crt

# CA bundle for clients / truststores
cat intermediate-ca.crt root-ca.crt > ca-bundle.crt

echo "==> Chains assembled"

# =============================================================================
# 5. VERIFICATION
# =============================================================================
echo
echo "=== Verify chain ==="
openssl verify -CAfile root-ca.crt -untrusted intermediate-ca.crt leaf.crt

echo
echo "=== Leaf SANs and EKU ==="
openssl x509 -in leaf.crt -noout -subject -issuer \
  -ext subjectAltName,extendedKeyUsage,basicConstraints

echo
echo "=== Intermediate constraints ==="
openssl x509 -in intermediate-ca.crt -noout -subject -issuer -ext basicConstraints,keyUsage

echo
echo "=== Key/cert modulus match ==="
diff <(openssl x509 -noout -modulus -in leaf.crt) \
     <(openssl rsa  -noout -modulus -in leaf.key) >/dev/null \
  && echo "OK: leaf.key matches leaf.crt" || echo "MISMATCH"

echo
echo "Files in $(pwd):"
ls -1 *.crt *.key
```

### `manifests/01-metallb.yaml`

```yaml
# =============================================================================
# 01 - MetalLB address pool and L2 advertisement
# =============================================================================
# Five VIPs are drawn from this pool:
#   10.40.178.221  prod1 internal      10.40.178.222  prod1 external
#   10.40.178.223  prod2 internal      10.40.178.224  prod2 external
#   10.40.178.225  prod3 internal      (prod3 has no external VIP, by design)
#
# autoAssign: false is deliberate. Only Services that name this pool by
# annotation get an address, so an application team's stray LoadBalancer
# Service cannot consume an ingress VIP.
#
# Do NOT set metallb.io/allow-shared-ip on the gateway Services. Sharing an
# address requires non-overlapping ports, and every gateway wants 80/443.
# =============================================================================
apiVersion: metallb.io/v1beta1
kind: IPAddressPool
metadata:
  name: mesh-ingress-pool
  namespace: metallb-system
spec:
  addresses:
    - 10.40.178.220-10.40.178.230
  autoAssign: false
  avoidBuggyIPs: true
---
# L2 mode: one node answers ARP for each VIP. No network-team configuration
# needed, but all five VIPs can land on the same node, and that node's NIC
# becomes the throughput ceiling for every environment at once.
#
# For production at 10k TPS prefer BGPAdvertisement instead (see 01a below)
# so several nodes announce each VIP and the upstream router does ECMP.
apiVersion: metallb.io/v1beta1
kind: L2Advertisement
metadata:
  name: mesh-ingress-l2
  namespace: metallb-system
spec:
  ipAddressPools:
    - mesh-ingress-pool
  interfaces:
    - enp1s0          # CHANGE: node NIC on the VIP's L2 segment
  # nodeSelectors:
  #   - matchLabels:
  #       node-role.kubernetes.io/infra: ""
---
# ---------------------------------------------------------------------------
# 01a - BGP alternative. Apply INSTEAD of the L2Advertisement above, not
#       alongside it. Requires peering details from the network team.
# ---------------------------------------------------------------------------
# apiVersion: metallb.io/v1beta2
# kind: BGPPeer
# metadata:
#   name: tor-switch-1
#   namespace: metallb-system
# spec:
#   myASN: 64512
#   peerASN: 64512
#   peerAddress: 10.40.178.1
# ---
# apiVersion: metallb.io/v1beta1
# kind: BGPAdvertisement
# metadata:
#   name: mesh-ingress-bgp
#   namespace: metallb-system
# spec:
#   ipAddressPools:
#     - mesh-ingress-pool
#   peers:
#     - tor-switch-1
```

### `manifests/02-istio-cni.yaml`

```yaml
# =============================================================================
# 02 - IstioCNI : ONE for the entire cluster
# =============================================================================
# IstioCNI is a node-level DaemonSet that writes the CNI plugin configuration
# on each node. It is NOT a per-mesh component. There is exactly one of these
# no matter how many control planes run on the cluster.
#
# Creating a second IstioCNI causes two DaemonSets to fight over the same node
# CNI configuration directory. This is the most common mistake when going from
# one control plane to several.
#
# Required on OpenShift because SCC does not grant NET_ADMIN / NET_RAW to
# workload init containers, so traffic redirection cannot use istio-init.
#
# VERSION: the field is a closed enum. Read the allowed values first:
#
#   oc get crd istios.sailoperator.io -o jsonpath=\
#   '{.spec.versions[0].schema.openAPIV3Schema.properties.spec.properties.version.enum}'
#
# The CNI version must be at least as new as the newest control plane it
# serves. Upgrade CNI first, control planes second.
# =============================================================================
apiVersion: sailoperator.io/v1
kind: IstioCNI
metadata:
  name: default
spec:
  version: v1.30.2          # CHANGE: must be a value from the CRD enum
  namespace: istio-cni
```

### `manifests/03-istio-controlplanes.yaml`

```yaml
# =============================================================================
# 03 - Three Istio control planes and their revision tags
# =============================================================================
# Three separate Istio CRs, not one CR with three tags.
#
# A revision tag is an alias for a revision, and revisions are produced by an
# Istio CR. One Istio CR at one version produces exactly ONE revision, so three
# tags against it would be three names for the same istiod: upgrading prod1
# would upgrade all three, and a bad config push would reach every environment.
#
# Tags separate rollout tracks WITHIN a control plane.
# Separate Istio CRs separate CONTROL PLANES.
#
# The three values that must differ per environment are marked CHANGE.
# The discoverySelectors label value is the critical one - see the note at the
# bottom of this file.
# =============================================================================
apiVersion: sailoperator.io/v1
kind: Istio
metadata:
  name: prod1                                   # CHANGE
spec:
  version: v1.30.2                              # may differ per environment
  namespace: istio-system-prod1                 # CHANGE
  updateStrategy:
    type: RevisionBased
    inactiveRevisionDeletionGracePeriodSeconds: 2592000   # 30d
  values:
    meshConfig:
      discoverySelectors:
        - matchLabels:
            istio-discovery: prod1              # CHANGE - must be disjoint
      accessLogFile: /dev/stdout
      accessLogEncoding: JSON
      outboundTrafficPolicy:
        mode: REGISTRY_ONLY
      defaultConfig:
        holdApplicationUntilProxyStarts: true
        # Gateways and sidecars drain in-flight requests for this long before
        # the proxy exits. Must be shorter than the pod terminationGracePeriod.
        terminationDrainDuration: 60s
        proxyStatsMatcher:
          inclusionPrefixes:
            - cluster_manager
            - listener_manager
            - server
            - cluster.outbound
    pilot:
      resources:
        requests: { cpu: "1", memory: 4Gi }
        limits:   { memory: 8Gi }
      autoscaleEnabled: true
      autoscaleMin: 2
      autoscaleMax: 10
      env:
        PILOT_ENABLE_STATUS: "true"
        PILOT_DEBOUNCE_AFTER: "500ms"
        PILOT_DEBOUNCE_MAX: "10s"
        # Each gateway receives config only for the services actually routed
        # through it, instead of every service in the mesh. At 1000 apps this
        # is the difference between a ~400MB gateway proxy and a ~40MB one.
        PILOT_FILTER_GATEWAY_CLUSTER_CONFIG: "true"
    global:
      proxy:
        resources:
          requests: { cpu: 50m, memory: 128Mi }
          limits:   { cpu: "2", memory: 1Gi }
      logAsJson: true
---
apiVersion: sailoperator.io/v1
kind: Istio
metadata:
  name: prod2
spec:
  version: v1.30.2
  namespace: istio-system-prod2
  updateStrategy:
    type: RevisionBased
    inactiveRevisionDeletionGracePeriodSeconds: 2592000
  values:
    meshConfig:
      discoverySelectors:
        - matchLabels:
            istio-discovery: prod2
      accessLogFile: /dev/stdout
      accessLogEncoding: JSON
      outboundTrafficPolicy:
        mode: REGISTRY_ONLY
      defaultConfig:
        holdApplicationUntilProxyStarts: true
        terminationDrainDuration: 60s
        proxyStatsMatcher:
          inclusionPrefixes:
            - cluster_manager
            - listener_manager
            - server
            - cluster.outbound
    pilot:
      resources:
        requests: { cpu: "1", memory: 4Gi }
        limits:   { memory: 8Gi }
      autoscaleEnabled: true
      autoscaleMin: 2
      autoscaleMax: 10
      env:
        PILOT_ENABLE_STATUS: "true"
        PILOT_DEBOUNCE_AFTER: "500ms"
        PILOT_DEBOUNCE_MAX: "10s"
        PILOT_FILTER_GATEWAY_CLUSTER_CONFIG: "true"
    global:
      proxy:
        resources:
          requests: { cpu: 50m, memory: 128Mi }
          limits:   { cpu: "2", memory: 1Gi }
      logAsJson: true
---
apiVersion: sailoperator.io/v1
kind: Istio
metadata:
  name: prod3
spec:
  version: v1.30.2
  namespace: istio-system-prod3
  updateStrategy:
    type: RevisionBased
    inactiveRevisionDeletionGracePeriodSeconds: 2592000
  values:
    meshConfig:
      discoverySelectors:
        - matchLabels:
            istio-discovery: prod3
      accessLogFile: /dev/stdout
      accessLogEncoding: JSON
      outboundTrafficPolicy:
        mode: REGISTRY_ONLY
      defaultConfig:
        holdApplicationUntilProxyStarts: true
        terminationDrainDuration: 60s
        proxyStatsMatcher:
          inclusionPrefixes:
            - cluster_manager
            - listener_manager
            - server
            - cluster.outbound
    pilot:
      resources:
        requests: { cpu: "1", memory: 4Gi }
        limits:   { memory: 8Gi }
      autoscaleEnabled: true
      autoscaleMin: 2
      autoscaleMax: 10
      env:
        PILOT_ENABLE_STATUS: "true"
        PILOT_DEBOUNCE_AFTER: "500ms"
        PILOT_DEBOUNCE_MAX: "10s"
        PILOT_FILTER_GATEWAY_CLUSTER_CONFIG: "true"
    global:
      proxy:
        resources:
          requests: { cpu: 50m, memory: 128Mi }
          limits:   { cpu: "2", memory: 1Gi }
      logAsJson: true
---
# =============================================================================
# Revision tags - one per environment, each targeting ITS OWN Istio CR
# =============================================================================
# IstioRevisionTag is cluster-scoped, so all three names share one namespace of
# names. Independence comes from targetRef, not from where the object lives.
#
# Do NOT create IstioRevision objects. The operator creates those from each
# Istio CR - the relationship is like ReplicaSet to Pod. In the OCP console the
# two CRDs sort adjacently; if a form is demanding spec.namespace you are on
# the IstioRevision page, which is the wrong one.
# =============================================================================
apiVersion: sailoperator.io/v1
kind: IstioRevisionTag
metadata:
  name: prod1
spec:
  targetRef:
    kind: Istio
    name: prod1
---
apiVersion: sailoperator.io/v1
kind: IstioRevisionTag
metadata:
  name: prod2
spec:
  targetRef:
    kind: Istio
    name: prod2
---
apiVersion: sailoperator.io/v1
kind: IstioRevisionTag
metadata:
  name: prod3
spec:
  targetRef:
    kind: Istio
    name: prod3
# =============================================================================
# After applying, each tag MUST resolve to a different revision:
#
#   for e in prod1 prod2 prod3; do
#     echo -n "$e -> "
#     oc get istiorevisiontag $e -o jsonpath='{.status.istiodRef.name}{"\n"}'
#   done
#
# Two tags resolving to the same revision means two targetRefs point at one
# Istio CR, and you do not have three control planes.
#
# DISCOVERY SELECTORS must be disjoint. If two control planes select the same
# namespace, both istiods watch it, both inject, and both push config to
# proxies that only ever connect to one of them. Symptoms are bizarre: config
# that looks correct but never takes effect, or takes effect intermittently.
# Using the environment name as the label VALUE - rather than "enabled" -
# makes overlap impossible to create by accident.
# =============================================================================
```

### `manifests/04-gateway-workloads.template.yaml`

```yaml
# =============================================================================
# 04 - Gateway workloads (template)
# =============================================================================
# Rendered per environment by scripts/render-gateways.sh. Placeholders:
#
#   __ENV__           prod1 | prod2 | prod3
#   __VIP_INTERNAL__  10.40.178.221 | .223 | .225
#   __VIP_EXTERNAL__  10.40.178.222 | .224 | (none - prod3 omits the block)
#
# The external half is delimited by the EXTERNAL-BEGIN / EXTERNAL-END markers
# and is stripped entirely for prod3. prod3 gets no external Deployment, no
# Service, no VIP, no ServiceAccount and therefore no SPIFFE identity named
# gw-external. The strongest exposure control is the absence of the component.
#
# TUNING NOTES (values are starting points - confirm against a load test):
#   - Envoy is CPU-bound. A tight CPU limit shows up as p99 latency, not as
#     throttling you would notice in a dashboard.
#   - The replica floor matters more than the HPA. An HPA reacts only after a
#     spike has already landed; the floor is what absorbs the first minute.
#   - Scale-up is aggressive (no stabilization, may double every 30s).
#     Scale-down is deliberately slow (10 calm minutes, 10% per minute) so the
#     fleet does not shrink between bursts of a batch window.
#   - terminationDrainDuration (60s, set in 03-istio-controlplanes.yaml) must
#     be shorter than terminationGracePeriodSeconds (90s here), or the kubelet
#     kills the proxy while it is still draining.
# =============================================================================
apiVersion: v1
kind: ServiceAccount
metadata:
  name: gw-internal
  namespace: istio-ingress___ENV__
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: istio-gw-internal
  namespace: istio-ingress___ENV__
  labels:
    istio: gw-internal
spec:
  replicas: 4
  strategy:
    type: RollingUpdate
    rollingUpdate:
      maxUnavailable: 0        # capacity never drops during an upgrade
      maxSurge: 25%
  selector:
    matchLabels:
      istio: gw-internal
  template:
    metadata:
      annotations:
        inject.istio.io/templates: gateway
        sidecar.istio.io/inject: "true"
      labels:
        istio: gw-internal
        sidecar.istio.io/inject: "true"
    spec:
      serviceAccountName: gw-internal
      terminationGracePeriodSeconds: 90
      containers:
        - name: istio-proxy
          image: auto                     # replaced by the injector
          resources:
            requests: { cpu: "2", memory: 1Gi }
            limits:   { cpu: "4", memory: 2Gi }
          readinessProbe:
            httpGet: { path: /healthz/ready, port: 15021 }
            initialDelaySeconds: 5
            periodSeconds: 5
            failureThreshold: 3
          lifecycle:
            preStop:
              exec:
                # Fail readiness first so the Service removes this pod before
                # the proxy starts draining.
                command: ["/bin/sh", "-c", "sleep 5"]
      topologySpreadConstraints:
        - maxSkew: 1
          topologyKey: kubernetes.io/hostname
          whenUnsatisfiable: ScheduleAnyway
          labelSelector:
            matchLabels:
              istio: gw-internal
        - maxSkew: 1
          topologyKey: topology.kubernetes.io/zone
          whenUnsatisfiable: ScheduleAnyway
          labelSelector:
            matchLabels:
              istio: gw-internal
---
apiVersion: v1
kind: Service
metadata:
  name: istio-gw-internal
  namespace: istio-ingress___ENV__
  annotations:
    # Both annotations are required. The pool has autoAssign: false, so without
    # address-pool no address is assigned at all; without loadBalancerIPs a
    # Service recreation can draw a different address and silently swap two
    # environments' ingress.
    #
    # Note the inconsistent casing - address-pool is hyphenated and singular,
    # loadBalancerIPs is camelCase and plural. A typo in either causes MetalLB
    # to ignore the request and fall back to auto-assignment.
    metallb.io/address-pool: mesh-ingress-pool
    metallb.io/loadBalancerIPs: __VIP_INTERNAL__
spec:
  type: LoadBalancer
  externalTrafficPolicy: Local
  selector:
    istio: gw-internal
  ports:
    - { name: status-port, port: 15021, targetPort: 15021 }
    - { name: http2,       port: 80,    targetPort: 8080 }
    - { name: https,       port: 443,   targetPort: 8443 }
---
apiVersion: policy/v1
kind: PodDisruptionBudget
metadata:
  name: istio-gw-internal
  namespace: istio-ingress___ENV__
spec:
  maxUnavailable: 1
  selector:
    matchLabels:
      istio: gw-internal
---
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: istio-gw-internal
  namespace: istio-ingress___ENV__
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: istio-gw-internal
  minReplicas: 4
  maxReplicas: 20
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: 50
  behavior:
    scaleUp:
      stabilizationWindowSeconds: 0
      policies:
        - type: Percent
          value: 100
          periodSeconds: 30
        - type: Pods
          value: 4
          periodSeconds: 30
      selectPolicy: Max
    scaleDown:
      stabilizationWindowSeconds: 600
      policies:
        - type: Percent
          value: 10
          periodSeconds: 60
# EXTERNAL-BEGIN
---
apiVersion: v1
kind: ServiceAccount
metadata:
  name: gw-external
  namespace: istio-ingress___ENV__
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: istio-gw-external
  namespace: istio-ingress___ENV__
  labels:
    istio: gw-external
spec:
  replicas: 4
  strategy:
    type: RollingUpdate
    rollingUpdate:
      maxUnavailable: 0
      maxSurge: 25%
  selector:
    matchLabels:
      istio: gw-external
  template:
    metadata:
      annotations:
        inject.istio.io/templates: gateway
        sidecar.istio.io/inject: "true"
      labels:
        istio: gw-external
        sidecar.istio.io/inject: "true"
    spec:
      serviceAccountName: gw-external
      terminationGracePeriodSeconds: 90
      containers:
        - name: istio-proxy
          image: auto
          resources:
            requests: { cpu: "2", memory: 1Gi }
            limits:   { cpu: "4", memory: 2Gi }
          readinessProbe:
            httpGet: { path: /healthz/ready, port: 15021 }
            initialDelaySeconds: 5
            periodSeconds: 5
            failureThreshold: 3
          lifecycle:
            preStop:
              exec:
                command: ["/bin/sh", "-c", "sleep 5"]
      topologySpreadConstraints:
        - maxSkew: 1
          topologyKey: kubernetes.io/hostname
          whenUnsatisfiable: ScheduleAnyway
          labelSelector:
            matchLabels:
              istio: gw-external
        - maxSkew: 1
          topologyKey: topology.kubernetes.io/zone
          whenUnsatisfiable: ScheduleAnyway
          labelSelector:
            matchLabels:
              istio: gw-external
---
apiVersion: v1
kind: Service
metadata:
  name: istio-gw-external
  namespace: istio-ingress___ENV__
  annotations:
    metallb.io/address-pool: mesh-ingress-pool
    metallb.io/loadBalancerIPs: __VIP_EXTERNAL__
spec:
  type: LoadBalancer
  externalTrafficPolicy: Local
  selector:
    istio: gw-external
  ports:
    - { name: status-port, port: 15021, targetPort: 15021 }
    - { name: http2,       port: 80,    targetPort: 8080 }
    - { name: https,       port: 443,   targetPort: 8443 }
---
apiVersion: policy/v1
kind: PodDisruptionBudget
metadata:
  name: istio-gw-external
  namespace: istio-ingress___ENV__
spec:
  maxUnavailable: 1
  selector:
    matchLabels:
      istio: gw-external
---
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: istio-gw-external
  namespace: istio-ingress___ENV__
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: istio-gw-external
  minReplicas: 4
  maxReplicas: 20
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: 50
  behavior:
    scaleUp:
      stabilizationWindowSeconds: 0
      policies:
        - type: Percent
          value: 100
          periodSeconds: 30
        - type: Pods
          value: 4
          periodSeconds: 30
      selectPolicy: Max
    scaleDown:
      stabilizationWindowSeconds: 600
      policies:
        - type: Percent
          value: 10
          periodSeconds: 60
# EXTERNAL-END
```

### `manifests/05-gateways.yaml`

```yaml
# =============================================================================
# 05 - The five Gateway CRs. Create once, then freeze.
# =============================================================================
# prod1 / prod2 : internal-tls (two TLS servers) + external-tls (one)
# prod3         : internal-tls only (one TLS server)
#
# PORT NAMES ARE LOAD-BEARING on internal-tls in prod1 and prod2.
# https-apps and https-pub are two TLS servers on ONE listener, which means two
# filter chains selected by SNI. Istio keys the route configuration partly on
# the server's port name. Name both "https" and the route configs collide on
# merge: one domain silently stops resolving while both objects keep reporting
# healthy. That is the classic SSL 404.
#
# Port names do NOT need to be unique across environments. Merging only happens
# between Gateway CRs sharing a selector AND port, and selectors are matched
# within a namespace. prod1's https-apps and prod2's https-apps program
# different Envoy fleets and never meet.
#
# WHY gw-internal CARRIES THE PUBLIC CERTIFICATE in prod1/prod2:
# an intranet user browsing to app-x-prod1.example.com resolves it to the
# INTERNAL VIP, because internal DNS points every name at the internal address.
# That request terminates on gw-internal. Omit the https-pub server and every
# exposed application is unreachable from inside the company while working
# perfectly from the internet.
# =============================================================================
apiVersion: networking.istio.io/v1
kind: Gateway
metadata:
  name: internal-tls
  namespace: istio-ingress-prod1
spec:
  selector:
    istio: gw-internal
  servers:
    - port: { number: 443, name: https-apps, protocol: HTTPS }
      tls:
        mode: SIMPLE
        credentialName: wildcard-apps-cert
        minProtocolVersion: TLSV1_2
      hosts:
        - "*.apps.prod1.example.com"
    - port: { number: 443, name: https-pub, protocol: HTTPS }
      tls:
        mode: SIMPLE
        credentialName: wildcard-pub-cert
        minProtocolVersion: TLSV1_2
      hosts:
        - "*.example.com"
    - port: { number: 80, name: http-int-redirect, protocol: HTTP }
      tls:
        httpsRedirect: true
      hosts:
        - "*.apps.prod1.example.com"
        - "*.example.com"
---
apiVersion: networking.istio.io/v1
kind: Gateway
metadata:
  name: external-tls
  namespace: istio-ingress-prod1
spec:
  selector:
    istio: gw-external
  servers:
    - port: { number: 443, name: https-ext, protocol: HTTPS }
      tls:
        mode: SIMPLE
        credentialName: wildcard-pub-cert
        minProtocolVersion: TLSV1_2
      hosts:
        - "*.example.com"
    - port: { number: 80, name: http-ext-redirect, protocol: HTTP }
      tls:
        httpsRedirect: true
      hosts:
        - "*.example.com"
---
apiVersion: networking.istio.io/v1
kind: Gateway
metadata:
  name: internal-tls
  namespace: istio-ingress-prod2
spec:
  selector:
    istio: gw-internal
  servers:
    - port: { number: 443, name: https-apps, protocol: HTTPS }
      tls:
        mode: SIMPLE
        credentialName: wildcard-apps-cert
        minProtocolVersion: TLSV1_2
      hosts:
        - "*.apps.prod2.example.com"
    - port: { number: 443, name: https-pub, protocol: HTTPS }
      tls:
        mode: SIMPLE
        credentialName: wildcard-pub-cert
        minProtocolVersion: TLSV1_2
      hosts:
        - "*.example.com"
    - port: { number: 80, name: http-int-redirect, protocol: HTTP }
      tls:
        httpsRedirect: true
      hosts:
        - "*.apps.prod2.example.com"
        - "*.example.com"
---
apiVersion: networking.istio.io/v1
kind: Gateway
metadata:
  name: external-tls
  namespace: istio-ingress-prod2
spec:
  selector:
    istio: gw-external
  servers:
    - port: { number: 443, name: https-ext, protocol: HTTPS }
      tls:
        mode: SIMPLE
        credentialName: wildcard-pub-cert
        minProtocolVersion: TLSV1_2
      hosts:
        - "*.example.com"
    - port: { number: 80, name: http-ext-redirect, protocol: HTTP }
      tls:
        httpsRedirect: true
      hosts:
        - "*.example.com"
---
# prod3: ONE TLS server, one domain, no public certificate in the namespace.
# Because there is a single filter chain on 443, the port-name hazard above
# does not apply here.
apiVersion: networking.istio.io/v1
kind: Gateway
metadata:
  name: internal-tls
  namespace: istio-ingress-prod3
spec:
  selector:
    istio: gw-internal
  servers:
    - port: { number: 443, name: https-apps, protocol: HTTPS }
      tls:
        mode: SIMPLE
        credentialName: wildcard-apps-cert
        minProtocolVersion: TLSV1_2
      hosts:
        - "*.apps.prod3.example.com"
    - port: { number: 80, name: http-int-redirect, protocol: HTTP }
      tls:
        httpsRedirect: true
      hosts:
        - "*.apps.prod3.example.com"
```

### `manifests/06-security.yaml`

```yaml
# =============================================================================
# 06 - mTLS and exposure enforcement
# =============================================================================
# Routing alone fails open: one wrong line in a VirtualService and an app is
# reachable from a gateway it should not be. AuthorizationPolicy keyed on the
# gateway's SPIFFE identity makes exposure require TWO independent mistakes.
#
# Because the gateway NAMESPACE is part of the identity, the same policy also
# blocks reach from another environment's gateways:
#
#   cluster.local/ns/istio-ingress-prod1/sa/gw-internal
#   cluster.local/ns/istio-ingress-prod1/sa/gw-external
#   cluster.local/ns/istio-ingress-prod2/sa/gw-internal
#   cluster.local/ns/istio-ingress-prod2/sa/gw-external
#   cluster.local/ns/istio-ingress-prod3/sa/gw-internal
#
# NOTE: each control plane has its OWN root CA. A prod1 workload and a prod2
# workload cannot establish mTLS with each other at all - the trust bundles do
# not overlap. Cross-environment traffic must therefore go through an ingress
# gateway, where it is visible and policy-controlled, and cannot be opened up
# by an AuthorizationPolicy edit alone.
# =============================================================================

# --- STRICT mTLS, once per mesh root namespace -------------------------------
# PeerAuthentication in the ROOT namespace applies mesh-wide for THAT mesh only.
# Three control planes therefore need three of these. A common failure is
# writing one in a namespace called "istio-system" that no control plane uses
# as its root: it is accepted, reports healthy, and enforces nothing anywhere.
apiVersion: security.istio.io/v1
kind: PeerAuthentication
metadata:
  name: default
  namespace: istio-system-prod1
spec:
  mtls:
    mode: STRICT
---
apiVersion: security.istio.io/v1
kind: PeerAuthentication
metadata:
  name: default
  namespace: istio-system-prod2
spec:
  mtls:
    mode: STRICT
---
apiVersion: security.istio.io/v1
kind: PeerAuthentication
metadata:
  name: default
  namespace: istio-system-prod3
spec:
  mtls:
    mode: STRICT
---
# --- Example: internal-only application in prod1 -----------------------------
# An ALLOW policy with no selector applies to every workload in the namespace
# and IMPLICITLY DENIES everything not listed. That excludes three things at
# once: prod1's own gw-external, both prod2 gateways, and prod3's gateway.
# Each gets 403 at the application pod even if a route somehow exists.
#
# This requires mTLS. Without it source.principal is empty and the policy
# denies everything, which looks like a total outage rather than a config bug.
apiVersion: security.istio.io/v1
kind: AuthorizationPolicy
metadata:
  name: internal-only
  namespace: app-a
spec:
  action: ALLOW
  rules:
    - from:
        - source:
            principals:
              - "cluster.local/ns/istio-ingress-prod1/sa/gw-internal"
    - from:
        - source:
            namespaces: ["app-a", "shared-services-prod1"]
---
# --- Example: externally exposed application in prod1 ------------------------
# Same shape, both of THIS environment's principals.
#
# Never list another environment's principals. A prod2 principal in a prod1
# application's policy is the single edit that makes the environments
# non-independent, and there is no legitimate reason for it.
apiVersion: security.istio.io/v1
kind: AuthorizationPolicy
metadata:
  name: internal-and-external
  namespace: app-x
spec:
  action: ALLOW
  rules:
    - from:
        - source:
            principals:
              - "cluster.local/ns/istio-ingress-prod1/sa/gw-internal"
              - "cluster.local/ns/istio-ingress-prod1/sa/gw-external"
    - from:
        - source:
            namespaces: ["app-x", "shared-services-prod1"]
---
# --- Example: prod3 application ----------------------------------------------
# One principal, and there is no second one to add - now or ever.
apiVersion: security.istio.io/v1
kind: AuthorizationPolicy
metadata:
  name: internal-only
  namespace: batch-svc
spec:
  action: ALLOW
  rules:
    - from:
        - source:
            principals:
              - "cluster.local/ns/istio-ingress-prod3/sa/gw-internal"
    - from:
        - source:
            namespaces: ["batch-svc", "shared-services-prod3"]
```

### `manifests/07-telemetry-access-logs.yaml`

```yaml
# =============================================================================
# 07 - Access logging: errors only
# =============================================================================
# At 10,000 TPS, logging every request is the single largest log volume in the
# cluster and buys little: Instana already has the traces. A Telemetry resource
# with a CEL filter on the response code keeps the logs that matter.
#
# FILTER OPTIONS
#   response.code >= 400   client and server errors  (recommended default)
#   response.code >= 500   server errors only        (quieter, hides 4xx)
#
# SCOPE
#   In the control-plane (root) namespace -> every gateway AND sidecar on that
#   revision. One per environment, so three in total.
#   With a selector in the gateway namespace -> gateways only, sidecars keep
#   whatever the mesh default is.
#
# TRADE-OFF
#   Successful requests no longer appear in logs, so traffic volume and latency
#   must come from metrics. In this design that is already true - Instana owns
#   application metrics and the gateway PodMonitor owns Envoy's.
#
#   Keep in mind the 404 triage workflow in the runbook depends on access logs:
#   response_flags NR (no route) appears on a 404, which this filter KEEPS.
#   A >= 500 filter would hide those, so prefer >= 400.
# =============================================================================
apiVersion: telemetry.istio.io/v1
kind: Telemetry
metadata:
  name: errors-only
  namespace: istio-system-prod1
spec:
  accessLogging:
    - providers:
        - name: envoy
      filter:
        expression: "response.code >= 400"
---
apiVersion: telemetry.istio.io/v1
kind: Telemetry
metadata:
  name: errors-only
  namespace: istio-system-prod2
spec:
  accessLogging:
    - providers:
        - name: envoy
      filter:
        expression: "response.code >= 400"
---
apiVersion: telemetry.istio.io/v1
kind: Telemetry
metadata:
  name: errors-only
  namespace: istio-system-prod3
spec:
  accessLogging:
    - providers:
        - name: envoy
      filter:
        expression: "response.code >= 400"
---
# -----------------------------------------------------------------------------
# ALTERNATIVE: gateways only, sidecars unchanged.
# Apply this INSTEAD of the mesh-wide resource for that environment, not
# alongside it - the more specific resource wins, but having both makes the
# effective config hard to reason about.
# -----------------------------------------------------------------------------
# apiVersion: telemetry.istio.io/v1
# kind: Telemetry
# metadata:
#   name: errors-only-gateways
#   namespace: istio-ingress-prod1
# spec:
#   selector:
#     matchLabels:
#       istio: gw-internal
#   accessLogging:
#     - providers:
#         - name: envoy
#       filter:
#         expression: "response.code >= 400"
---
# -----------------------------------------------------------------------------
# Temporarily restore full logging for one workload during an investigation.
# Narrower scope wins, so this overrides the mesh-wide filter above without
# editing it. Remember to delete it afterwards.
# -----------------------------------------------------------------------------
# apiVersion: telemetry.istio.io/v1
# kind: Telemetry
# metadata:
#   name: debug-full-logs
#   namespace: app-a
# spec:
#   selector:
#     matchLabels:
#       app: app-a
#   accessLogging:
#     - providers:
#         - name: envoy
```

### `manifests/08-app-onboarding-examples.yaml`

```yaml
# =============================================================================
# 08 - Application onboarding: the only artifacts a team creates
# =============================================================================
# THE TIMEOUT MODEL, with the OpenShift router removed from the path
#
# There is no HAProxy hop any more, so haproxy.router.openshift.io/timeout no
# longer exists as a control. Two timeouts now apply and the shorter wins:
#
#   1. F5 virtual server idle / receive timeout   - the outer ceiling
#   2. Envoy per-route `timeout` in VirtualService - the real control
#
# Istio has NO mesh-wide default request timeout, and an Istio Gateway has no
# timeout field. If a VirtualService route omits `timeout`, Envoy applies no
# request timeout at all. So the 120s default cannot live on a shared object -
# it has to be present on every route.
#
# Two ways to guarantee that across ~1000 services:
#   a) the onboarding template always emits `timeout: 120s`  (shown below)
#   b) a Kyverno MUTATE rule injects it when missing          (10-kyverno.yaml)
#
# Use both. (a) makes it visible to the author; (b) makes it true even for
# hand-written objects.
#
# Set the F5 virtual server ceiling ABOVE the longest Envoy timeout you intend
# to allow - otherwise F5 cuts the connection first and the Envoy timeout, plus
# any retry policy behind it, never runs.
# =============================================================================

# --- Internal-only application (the majority of the estate) ------------------
apiVersion: networking.istio.io/v1
kind: VirtualService
metadata:
  name: app-a
  namespace: app-a
spec:
  hosts:
    - app-a.apps.prod1.example.com        # mesh domain, THIS environment
  gateways:
    - istio-ingress-prod1/internal-tls    # THIS environment's gateway namespace
  http:
    - route:
        - destination:
            host: app-a.app-a.svc.cluster.local
            port: { number: 8080 }
      timeout: 120s                       # the default, stated explicitly
      retries:
        attempts: 3
        perTryTimeout: 10s
        retryOn: gateway-error,connect-failure,refused-stream
---
# --- Shorter timeout for one service -----------------------------------------
# Nothing special: just a smaller value. A service that should fail fast rather
# than hold a gateway worker for two minutes.
apiVersion: networking.istio.io/v1
kind: VirtualService
metadata:
  name: app-fast
  namespace: app-fast
spec:
  hosts:
    - app-fast.apps.prod1.example.com
  gateways:
    - istio-ingress-prod1/internal-tls
  http:
    - route:
        - destination:
            host: app-fast.app-fast.svc.cluster.local
            port: { number: 8080 }
      timeout: 30s
---
# --- Longer timeout for ONE endpoint -----------------------------------------
# Matches are evaluated in order, so the specific prefix must come FIRST and
# the catch-all last. Reverse them and every request gets 300s.
#
# With the router gone this needs no second Route and no exact-host object -
# the whole exception lives in one VirtualService. Check only that the F5
# virtual server for this hostname allows at least 300s.
apiVersion: networking.istio.io/v1
kind: VirtualService
metadata:
  name: app-slow
  namespace: app-slow
spec:
  hosts:
    - app-slow.apps.prod1.example.com
  gateways:
    - istio-ingress-prod1/internal-tls
  http:
    - match:
        - uri:
            prefix: /reports/generate
      route:
        - destination:
            host: app-slow.app-slow.svc.cluster.local
            port: { number: 8080 }
      timeout: 300s
      retries:
        attempts: 0            # never retry a 5-minute call
    - route:                   # catch-all keeps the rest of the service at 120s
        - destination:
            host: app-slow.app-slow.svc.cluster.local
            port: { number: 8080 }
      timeout: 120s
---
# --- Externally exposed application (prod1 / prod2 only) ---------------------
# Two hostnames, both bound to internal-tls; only the public one reaches
# external-tls. external-tls serves only *.example.com, so the mesh hostname
# simply does not bind there. That asymmetry is the design working.
#
# The -prod1 suffix on the public name is MANDATORY: prod1 and prod2 both
# authorize *.example.com, so without it they would compete for one hostname.
apiVersion: networking.istio.io/v1
kind: VirtualService
metadata:
  name: app-x
  namespace: app-x
spec:
  hosts:
    - app-x.apps.prod1.example.com        # internal name, retained
    - app-x-prod1.example.com             # public name, env suffix required
  gateways:
    - istio-ingress-prod1/internal-tls    # MANDATORY - serves both hostnames
    - istio-ingress-prod1/external-tls    # serves only the public one
  http:
    - match:                              # internet: smaller surface
        - gateways: ["istio-ingress-prod1/external-tls"]
          uri:
            prefix: /api/public
      route:
        - destination:
            host: app-x.app-x.svc.cluster.local
            port: { number: 8080 }
      timeout: 60s
    - match:                              # intranet: full surface
        - gateways: ["istio-ingress-prod1/internal-tls"]
      route:
        - destination:
            host: app-x.app-x.svc.cluster.local
            port: { number: 8080 }
      timeout: 120s
---
# --- Sidecar scoping: mandatory at this scale --------------------------------
# Without it every proxy in the namespace receives config for every service the
# control plane knows about. At 1000 apps per environment that is a large and
# entirely avoidable memory and xDS cost.
#
# The control-plane entry must name YOUR environment's namespace. Naming
# another environment's is not a security hole - that istiod never serves this
# proxy - but it silently fails to do what the author intended.
apiVersion: networking.istio.io/v1
kind: Sidecar
metadata:
  name: default
  namespace: app-a
spec:
  egress:
    - hosts:
        - "./*"
        - "istio-system-prod1/*"
        - "shared-services-prod1/*"
  outboundTrafficPolicy:
    mode: REGISTRY_ONLY
---
# --- DestinationRule: only where it earns its place --------------------------
# h2UpgradePolicy matters for gRPC and HTTP/2 backends: without it, in-cluster
# calls balance connections rather than requests, and a long-lived gRPC channel
# pins to one pod.
apiVersion: networking.istio.io/v1
kind: DestinationRule
metadata:
  name: app-a
  namespace: app-a
spec:
  host: app-a.app-a.svc.cluster.local
  trafficPolicy:
    connectionPool:
      http:
        h2UpgradePolicy: UPGRADE
        maxRequestsPerConnection: 0
      tcp:
        maxConnections: 1024
    outlierDetection:
      consecutive5xxErrors: 5
      interval: 30s
      baseEjectionTime: 30s
      maxEjectionPercent: 50
```

### `manifests/09-monitoring.yaml`

```yaml
# =============================================================================
# 09 - Control-plane and gateway monitoring
# =============================================================================
# Instana covers application metrics and traces. It does not expose istiod's
# xDS and config-conflict counters - the exact signals that reveal a silently
# broken route table. Scrape those and nothing else.
#
# With three control planes EVERY metric must carry an environment label, or a
# rejected config push in prod3 looks identical to one in prod1 and you cannot
# tell which environment to investigate. That is what mesh_env is for.
#
# Prerequisite: user-workload monitoring enabled.
#   oc -n openshift-monitoring patch cm cluster-monitoring-config --type merge \
#     -p '{"data":{"config.yaml":"enableUserWorkload: true\n"}}'
# =============================================================================
apiVersion: monitoring.coreos.com/v1
kind: ServiceMonitor
metadata:
  name: istiod
  namespace: istio-system-prod1
spec:
  selector:
    matchLabels:
      app: istiod
  endpoints:
    - port: http-monitoring
      interval: 30s
      path: /metrics
      relabelings:
        - targetLabel: mesh_env
          replacement: prod1
---
apiVersion: monitoring.coreos.com/v1
kind: ServiceMonitor
metadata:
  name: istiod
  namespace: istio-system-prod2
spec:
  selector:
    matchLabels:
      app: istiod
  endpoints:
    - port: http-monitoring
      interval: 30s
      path: /metrics
      relabelings:
        - targetLabel: mesh_env
          replacement: prod2
---
apiVersion: monitoring.coreos.com/v1
kind: ServiceMonitor
metadata:
  name: istiod
  namespace: istio-system-prod3
spec:
  selector:
    matchLabels:
      app: istiod
  endpoints:
    - port: http-monitoring
      interval: 30s
      path: /metrics
      relabelings:
        - targetLabel: mesh_env
          replacement: prod3
---
apiVersion: monitoring.coreos.com/v1
kind: PodMonitor
metadata:
  name: istio-gateways
  namespace: istio-ingress-prod1
spec:
  selector:
    matchLabels:
      sidecar.istio.io/inject: "true"
  podMetricsEndpoints:
    - port: http-envoy-prom
      path: /stats/prometheus
      interval: 30s
      relabelings:
        - targetLabel: mesh_env
          replacement: prod1
---
apiVersion: monitoring.coreos.com/v1
kind: PodMonitor
metadata:
  name: istio-gateways
  namespace: istio-ingress-prod2
spec:
  selector:
    matchLabels:
      sidecar.istio.io/inject: "true"
  podMetricsEndpoints:
    - port: http-envoy-prom
      path: /stats/prometheus
      interval: 30s
      relabelings:
        - targetLabel: mesh_env
          replacement: prod2
---
apiVersion: monitoring.coreos.com/v1
kind: PodMonitor
metadata:
  name: istio-gateways
  namespace: istio-ingress-prod3
spec:
  selector:
    matchLabels:
      sidecar.istio.io/inject: "true"
  podMetricsEndpoints:
    - port: http-envoy-prom
      path: /stats/prometheus
      interval: 30s
      relabelings:
        - targetLabel: mesh_env
          replacement: prod3
---
apiVersion: monitoring.coreos.com/v1
kind: PrometheusRule
metadata:
  name: istio-control-plane
  namespace: openshift-user-workload-monitoring
spec:
  groups:
    - name: istiod.rules
      rules:
        # The highest-value alert in the file. A rejected push means every
        # gateway in that environment is serving a STALE route table, which
        # presents to teams as intermittent 404s on apps that worked yesterday.
        - alert: IstioConfigRejected
          expr: sum by (mesh_env) (increase(pilot_total_xds_rejects[10m])) > 0
          for: 5m
          labels: { severity: critical }
          annotations:
            summary: "{{ $labels.mesh_env }}: istiod rejected an xDS push - proxies on STALE config"
            description: "Run: istioctl analyze -A --revision {{ $labels.mesh_env }}"

        - alert: IstioDuplicateVirtualServiceDomain
          expr: sum by (mesh_env) (pilot_vservice_dup_domain) > 0
          for: 5m
          labels: { severity: critical }
          annotations:
            summary: "{{ $labels.mesh_env }}: duplicate VirtualService host - one app's routes are dropped"

        - alert: IstioControlPlaneDown
          expr: count by (mesh_env) (up{job=~".*istiod.*"} == 1) < 1
          for: 5m
          labels: { severity: critical }
          annotations:
            summary: "{{ $labels.mesh_env }}: no istiod reachable - config frozen for this environment"

        - alert: IstioProxyConvergenceSlow
          expr: histogram_quantile(0.99, sum by (mesh_env, le) (rate(pilot_proxy_convergence_time_bucket[5m]))) > 10
          for: 10m
          labels: { severity: warning }
          annotations:
            summary: "{{ $labels.mesh_env }}: p99 proxy convergence over 10s"

        - alert: IstioGatewayCertExpiringSoon
          expr: min by (mesh_env) (envoy_server_days_until_first_cert_expiring) < 21
          labels: { severity: warning }
          annotations:
            summary: "{{ $labels.mesh_env }}: gateway certificate expires in under 21 days"

        # Catches the quiet failure: a control plane whose ServiceMonitor was
        # never applied looks healthy precisely because it alerts on nothing.
        - alert: IstioEnvironmentMissingMetrics
          expr: count(count by (mesh_env) (pilot_total_xds_rejects)) < 3
          for: 15m
          labels: { severity: warning }
          annotations:
            summary: "Fewer than three meshes reporting - one environment's monitoring has stopped"

    - name: gateway.rules
      rules:
        # Gateway saturation. At a 50% HPA target, sustained time above ~80%
        # means the replica floor is too low for the start of a peak.
        - alert: GatewayHighCPU
          expr: |
            sum by (mesh_env, pod) (
              rate(container_cpu_usage_seconds_total{namespace=~"istio-ingress-.*"}[5m])
            ) > 3.2
          for: 10m
          labels: { severity: warning }
          annotations:
            summary: "{{ $labels.mesh_env }}: gateway {{ $labels.pod }} near its CPU limit"

        - alert: GatewayAtMaxReplicas
          expr: |
            kube_horizontalpodautoscaler_status_current_replicas{namespace=~"istio-ingress-.*"}
            >= kube_horizontalpodautoscaler_spec_max_replicas{namespace=~"istio-ingress-.*"}
          for: 10m
          labels: { severity: critical }
          annotations:
            summary: "{{ $labels.namespace }}: gateway HPA pinned at max - no headroom left"

        # Detecting an anomaly is worth more than any mitigation configurable
        # in Envoy. See the DDoS note in the design summary.
        - alert: GatewayConnectionSurge
          expr: |
            sum by (mesh_env) (rate(envoy_http_downstream_cx_total[5m]))
            > 3 * sum by (mesh_env) (rate(envoy_http_downstream_cx_total[1h] offset 1h))
          for: 5m
          labels: { severity: warning }
          annotations:
            summary: "{{ $labels.mesh_env }}: connection rate 3x the trailing hour"
```

### `manifests/10-kyverno-guardrails.yaml`

```yaml
# =============================================================================
# 10 - Kyverno guardrails
# =============================================================================
# Apply BEFORE the first application team gets access. These are what stop the
# design decaying over the following six months, at ten new namespaces a week.
#
# Two policies:
#   istio-virtualservice-defaults    MUTATE  - injects the 120s timeout
#   istio-virtualservice-guardrails  VALIDATE - environment and exposure rules
#
# Start both with validationFailureAction: Audit, review the reports for a
# week, then switch to Enforce. Going straight to Enforce on a populated
# cluster blocks legitimate updates to objects that predate the policy.
# =============================================================================
apiVersion: kyverno.io/v1
kind: ClusterPolicy
metadata:
  name: istio-virtualservice-defaults
  annotations:
    policies.kyverno.io/description: >-
      Istio has no mesh-wide default request timeout, and with the OpenShift
      router removed there is no HAProxy annotation to carry one either. This
      rule guarantees every gateway-bound route has a ceiling even when the
      author forgot one.
spec:
  background: false
  rules:
    - name: default-route-timeout
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      preconditions:
        all:
          - key: "{{ request.operation || 'BACKGROUND' }}"
            operator: AnyIn
            value: ["CREATE", "UPDATE"]
      mutate:
        foreach:
          - list: "request.object.spec.http"
            preconditions:
              all:
                - key: "{{ element.timeout || '' }}"
                  operator: Equals
                  value: ""
            patchStrategicMerge:
              spec:
                http:
                  - (route): "*"
                    timeout: 120s
---
apiVersion: kyverno.io/v1
kind: ClusterPolicy
metadata:
  name: istio-virtualservice-guardrails
spec:
  validationFailureAction: Audit     # switch to Enforce after a review period
  background: false
  rules:
    # --- Wildcards -----------------------------------------------------------
    # Matters more with three environments than with one: a VirtualService
    # claiming *.example.com would capture every exposed application across
    # BOTH prod1 and prod2 - and, because conflicts resolve by creation
    # timestamp, would do so silently.
    - name: no-wildcard-hosts
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      validate:
        message: "VirtualService hosts must be explicit FQDNs. Wildcards are not permitted."
        deny:
          conditions:
            any:
              - key: "{{ request.object.spec.hosts[?contains(@, '*')] | length(@) }}"
                operator: GreaterThan
                value: 0

    # --- Environment binding -------------------------------------------------
    # Naming another environment's gateway namespace is syntactically valid and
    # programs nothing, because that istiod does not watch this namespace. The
    # author gets no error from Istio at all, so the error has to come here.
    - name: gateway-ref-must-match-namespace-environment
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      validate:
        message: >-
          VirtualService gateways must live in istio-ingress-<env> matching this
          namespace's istio-discovery label. Cross-environment references are
          not permitted.
        deny:
          conditions:
            any:
              - key: "{{ request.object.spec.gateways[?@ != 'mesh' && !starts_with(@, 'istio-ingress-{{ request.namespace.metadata.labels.\"istio-discovery\" }}/')] | length(@) }}"
                operator: GreaterThan
                value: 0

    - name: mesh-host-must-match-namespace-environment
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      validate:
        message: "A mesh hostname must be <app>.apps.<env>.example.com for this namespace's environment."
        deny:
          conditions:
            any:
              - key: "{{ request.object.spec.hosts[?contains(@, '.apps.') && !ends_with(@, '.apps.{{ request.namespace.metadata.labels.\"istio-discovery\" }}.example.com')] | length(@) }}"
                operator: GreaterThan
                value: 0

    # --- Exposure ------------------------------------------------------------
    - name: mesh-domain-is-internal-only
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      preconditions:
        any:
          - key: "{{ request.object.spec.gateways[?contains(@, '/external-tls')] | length(@) }}"
            operator: GreaterThan
            value: 0
      validate:
        message: "Hosts under apps.<env>.example.com must not bind to external-tls."
        deny:
          conditions:
            any:
              - key: "{{ request.object.spec.hosts[?contains(@, '.apps.')] | length(@) }}"
                operator: GreaterThan
                value: 0

    - name: prod3-has-no-external-gateway
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      preconditions:
        all:
          - key: "{{ request.namespace.metadata.labels.\"istio-discovery\" }}"
            operator: Equals
            value: prod3
      validate:
        message: >-
          prod3 has no external gateway and no public hostnames. Deploy to prod1
          or prod2 if this application must be internet-facing.
        deny:
          conditions:
            any:
              - key: "{{ request.object.spec.gateways[?contains(@, 'external')] | length(@) }}"
                operator: GreaterThan
                value: 0
              - key: "{{ request.object.spec.hosts[?!contains(@, '.apps.prod3.example.com')] | length(@) }}"
                operator: GreaterThan
                value: 0

    - name: public-name-requires-env-suffix-and-approval
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      preconditions:
        any:
          - key: "{{ request.object.spec.hosts[?ends_with(@, '.example.com') && !contains(@, '.apps.')] | length(@) }}"
            operator: GreaterThan
            value: 0
      validate:
        message: >-
          A public hostname must be <app>-<env>.example.com and requires the
          namespace label exposure=external, set by the platform team.
        deny:
          conditions:
            any:
              - key: "{{ request.namespace.metadata.labels.exposure || 'internal' }}"
                operator: NotEquals
                value: external
              - key: "{{ request.object.spec.hosts[?ends_with(@, '.example.com') && !contains(@, '.apps.') && !ends_with(@, '-{{ request.namespace.metadata.labels.\"istio-discovery\" }}.example.com')] | length(@) }}"
                operator: GreaterThan
                value: 0

    # --- Prevents the "works outside, 404 inside" failure ---------------------
    - name: internal-binding-is-mandatory
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      validate:
        message: "Every VirtualService must bind to its environment's internal-tls gateway."
        deny:
          conditions:
            all:
              - key: "{{ request.object.spec.gateways[?contains(@, '/internal-tls')] | length(@) }}"
                operator: Equals
                value: 0
              - key: "{{ request.object.spec.gateways || `[]` | length(@) }}"
                operator: GreaterThan
                value: 0

    # --- Platform-owned objects ----------------------------------------------
    - name: no-gateway-edits-by-app-teams
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/Gateway"]
      exclude:
        any:
          - subjects:
              - kind: Group
                name: platform-admins
      validate:
        message: "Gateway resources are platform-managed. Create a VirtualService instead."
        deny: {}

    # Every rule above keys on the istio-discovery label. If teams can set it
    # themselves they can move their namespace between environments and defeat
    # all of them at once.
    - name: namespace-labels-are-platform-owned
      match:
        any:
          - resources:
              kinds: ["Namespace"]
      exclude:
        any:
          - subjects:
              - kind: Group
                name: platform-admins
      validate:
        message: "istio-discovery, istio.io/rev and exposure labels are platform-managed."
        deny:
          conditions:
            any:
              - key: "{{ request.object.metadata.labels.\"istio-discovery\" || '' }}"
                operator: NotEquals
                value: "{{ request.oldObject.metadata.labels.\"istio-discovery\" || '' }}"
              - key: "{{ request.object.metadata.labels.exposure || '' }}"
                operator: NotEquals
                value: "{{ request.oldObject.metadata.labels.exposure || '' }}"
```

---

## To check before use

- [ ] **F5 is doing TLS passthrough**, not termination. A `clientssl` profile on the virtual server undoes the whole design: SNI is lost, Envoy falls back to a default filter chain, and HTTP/2 stops being end to end. Verify with `openssl s_client -connect <f5-vip>:443 -servername <host> -alpn h2` — you must get your own wildcard certificate back and `ALPN protocol: h2`.
- [ ] **F5 health monitors target port 15021** (`/healthz/ready`), not a bare TCP check on 443. A TCP check passes while Envoy is unready.
- [ ] **F5 idle timeout exceeds the longest Envoy timeout** you intend to allow.
- [ ] **Istio version string** is in the CRD enum, and the same value is used in `IstioCNI` and every `Istio` CR.
- [ ] Namespaces, selector labels, service names, ports and hostnames — all placeholders.
- [ ] The gateway service accounts can read the wildcard certificate Secrets **in their own namespace**.
- [ ] `wildcard-pub-cert` exists in `prod1` and `prod2` and **not** in `prod3`.
- [ ] Resource and replica numbers against a load test at peak volume.
- [ ] Kyverno policies start in `Audit`, reviewed for a week, then switched to `Enforce`.
- [ ] MetalLB mode: L2 means all five VIPs can land on one node, making that NIC the ceiling for every environment at once. Confirm whether BGP is available.

---

## Open items

- Further performance tuning of the gateway pods and isolation between workloads are still to be worked through.
- Whether batch jobs run on a fixed schedule decides if scheduled scaling is worth adopting, and in which environment.
- A maximum connection age on the gateway would rebalance long-lived connections after a scale-up. It needs an EnvoyFilter, so it is left out of the samples.
- `max_concurrent_streams` on the gateway listener — also an EnvoyFilter, and worth adding before go-live given the end-to-end HTTP/2 design.
- Whether `prod3`'s floor of 4 replicas per gateway is justified, given it carries no public traffic.
- Certificate rotation: four certificates now expire independently. Decide between manual rotation with the 21-day alert, or cert-manager with a Vault issuer per environment.
