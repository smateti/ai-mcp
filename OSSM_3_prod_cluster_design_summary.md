# OSSM 3 production cluster design summary

Dec 13, 2026 · @shyam · **revision 3**

## What changed in this revision

Revision 2 put three environments in one cluster, separated by three Istio control planes and three revision tags. The requirement then changed: **each environment must be movable to another datacenter without affecting the other two.**

That moved the boundary down a layer. Three control planes isolate Istio config and Istio upgrades; everything underneath — etcd, API server, nodes, CNI, storage, MetalLB pool — is shared, and an environment in a shared cluster has no existence independent of that cluster. So each environment now gets its own cluster.

With one environment per cluster, most of revision 2's machinery had nothing left to do.

| | Revision 2 | Revision 3 |
|---|---|---|
| Topology | 1 cluster, 3 control planes | 3 clusters, 1 control plane each |
| `Istio` CRs per cluster | 3 | 1, named `default` |
| Revision tags | `prod1`, `prod2`, `prod3` | one `stable`, same name everywhere |
| `discoverySelectors` | required, disjoint | removed |
| Namespace labels | `istio-discovery` + `istio.io/rev` | `istio.io/rev` only |
| Namespaces | `istio-system-prod1`, `istio-ingress-prod1` | `istio-system`, `istio-ingress` |
| Gateways | 5 in one cluster | 2 per cluster (1 in prod3) |
| Kyverno rules | 9 | 5 |
| Blast radius of a cluster fault | all three | one |

**Nothing changed for application teams.** The hostname scheme, the exposure model, the VirtualService shape and the timeout model are identical. The migration is a platform-layer change.

---

## Summary

Three production clusters, one per application kind, each wholly within one datacenter at a time.

| Cluster | Mesh domain | Internal VIP | External VIP | Public names |
|---|---|---|---|---|
| `prod1` | `*.apps.prod1.example.com` | `10.40.178.221` | `10.40.178.222` | `app-x-prod1.example.com` |
| `prod2` | `*.apps.prod2.example.com` | `10.40.179.221` | `10.40.179.222` | `app-y-prod2.example.com` |
| `prod3` | `*.apps.prod3.example.com` | `10.40.180.221` | — none | — none |

| Topic | Decision |
|---|---|
| Isolation boundary | The cluster. Separate failure domains, separate datacenters, separate root CAs. |
| Control plane | One `Istio` CR per cluster, `RevisionBased`, namespace `istio-system`. |
| Revision tag | One, named `stable`. It separates upgrade tracks, not environments. |
| Ingress | MetalLB VIP straight to Envoy. F5 in front doing **TLS passthrough**, no OpenShift Route. |
| Default timeout | 120s as an Envoy per-route value, emitted by the template and injected by a Kyverno mutate rule when absent. |
| Exposure | Hostname suffix declares it; `AuthorizationPolicy` on gateway SPIFFE identity enforces it. |
| `prod3` | No external gateway component exists — not scaled to zero, absent. |
| Access logs | One `Telemetry` resource per cluster, `response.code >= 400`. |
| DC portability | No datacenter in any hostname. See `DC_MIGRATION_RUNBOOK.md`. |

Nothing here has been run against a cluster. All YAML parses and all scripts pass `bash -n`, but hostnames, VIPs, NIC names, version strings and group names are placeholders.

---

## Why one control plane per cluster

A revision tag is an alias for a revision; revisions are produced by an `Istio` CR. One `Istio` CR at one version produces exactly one revision — so three tags against one CR would be three names for the same istiod, and upgrading one would upgrade all three.

That is why revision 2 needed three `Istio` CRs: three environments were sharing a cluster and needed independent upgrade and config blast radius. Once each environment has its own cluster, the cluster provides that and more.

Keep the distinction clear:

| Layer | What it separates |
|---|---|
| Cluster | Failure domains — nodes, etcd, storage, datacenter |
| Namespace + gateway + certificate | Environments |
| Revision tag | **Upgrade tracks, within one mesh** |

Tags were never an environment mechanism. Using them as one was an artifact of the shared-cluster design.

### What that removed

- **`discoverySelectors`** — with one mesh per cluster you want istiod watching every application namespace anyway. Proxy config size is now bounded solely by the per-namespace `Sidecar` resource, which stays mandatory.
- **The `istio-discovery` label**, and with it the failure mode where a namespace was watched by one control plane and injected by another. Config looked correct and never took effect. One label cannot disagree with itself.
- **Four Kyverno rules** that existed only to stop cross-environment references. A VirtualService carrying another cluster's hostname now programs zero routes, because the Gateway `hosts:` filter rejects it. Absence of the mechanism replaces policing of it.
- **The environment suffix on namespaces.** Plain `istio-system` and `istio-ingress` make every cluster's manifests byte-identical except for the values in its env file.

### The one thing that had to change in lockstep

SPIFFE principals carry the namespace:

```
was:  cluster.local/ns/istio-ingress-prod1/sa/gw-internal
now:  cluster.local/ns/istio-ingress/sa/gw-internal
```

An ALLOW policy whose principals match nothing **denies everything**. A stale principal after a namespace rename is a total outage that reads as a networking fault, not a config error. The `AuthorizationPolicy` and the namespace must move together.

---

## The cluster as the unit of configuration

Every cluster gets the same manifests. Only the env file differs, and it holds nine values:

```bash
ENV_NAME=prod1
MESH_DOMAIN=apps.prod1.example.com
PUBLIC_DOMAIN=example.com
HAS_EXTERNAL=true
VIP_INTERNAL=10.40.178.221
VIP_EXTERNAL=10.40.178.222
METALLB_POOL=10.40.178.220-10.40.178.230
NODE_NIC=enp1s0
ISTIO_VERSION=v1.30.2
```

`scripts/render.sh` substitutes those into `templates/` and writes `rendered/<env>/`. When `HAS_EXTERNAL=false` it also strips the marked blocks, so the prod3 cluster ends with no external Deployment, Service, VIP, certificate or ServiceAccount — and therefore no `gw-external` SPIFFE identity for anything to reference.

If you find yourself wanting a tenth value, ask whether it belongs in the env file or whether the clusters are drifting.

---

## Exposure model

Unchanged from revision 2, because it operates *within* a cluster. `prod1` still needs to stop an internal-only application being reachable from its own external gateway.

The hostname declares exposure:

| Domain | Meaning | Reachable from |
|---|---|---|
| `*.apps.<env>.example.com` | mesh-internal applications | intranet only |
| `app-x-<env>.example.com` | approved for public exposure | intranet **and** internet |

The `-<env>` suffix on public names is mandatory: `prod1` and `prod2` both authorize `*.example.com` on their gateways, so without it they would compete for one hostname and external DNS could point at only one.

### DNS decides which gateway a request reaches

Istio has no say in it:

| Where the user is | `app-a.apps.prod1...` | `app-x-prod1.example.com` |
|---|---|---|
| Intranet | `.221` → prod1 gw-internal | `.221` → **prod1 gw-internal** |
| Internet | no record → NXDOMAIN | `.222` → prod1 gw-external |

Note the second column. An intranet user reaching an *exposed* app still lands on the **internal** gateway, because internal DNS points every name at the internal VIP. That is why `gw-internal` carries the public certificate as a second TLS server. Omit it and every exposed application works perfectly from the internet and 404s from inside the company — a direction nobody tests.

### Two layers, not one

Routing alone fails open. An `AuthorizationPolicy` keyed on the gateway's SPIFFE identity makes exposure require two independent mistakes. It needs STRICT mTLS in `istio-system`, or `source.principal` is empty and the policy denies everything.

Cross-cluster reach needs no policy at all: each cluster has its own root CA, so a `prod1` workload and a `prod2` workload cannot establish mTLS. Traffic between environments must traverse an ingress gateway, where it is visible, and cannot be opened up by editing a policy.

### Port names are load-bearing

`gw-internal` in prod1 and prod2 has two TLS servers on one listener, selected by SNI. Istio keys the route configuration partly on the server's port name, so `https-apps` and `https-pub` must stay distinct. Name both `https` and the route configs collide on merge: one domain silently stops resolving while both objects keep reporting healthy. That is the classic SSL 404.

prod3 has a single TLS server, so the hazard does not apply there.

---

## Timeouts

With the OpenShift router out of the path, `haproxy.router.openshift.io/timeout` no longer exists as a control. Two timeouts apply and the shorter wins:

1. **F5 virtual server idle / receive timeout** — the outer ceiling
2. **Envoy per-route `timeout`** — the real control

Istio has no mesh-wide default request timeout, and a `Gateway` has no timeout field. A route omitting `timeout` gets none at all. So 120s cannot live on a shared object — it must be on every route, across roughly a thousand services:

| Mechanism | What it gives you |
|---|---|
| Onboarding template always emits `timeout: 120s` | The author sees it and can change it deliberately |
| Kyverno **mutate** rule injects it when missing | True even for hand-written or legacy objects |

Neither alone suffices. The template is bypassable; the mutation is invisible.

A longer timeout for one endpoint is now a `match` ordered above the catch-all in the same VirtualService — no second Route object, which is strictly less work than the router-based design required. Set the F5 ceiling above the longest Envoy timeout you allow, or F5 cuts first and neither the Envoy timeout nor any retry behind it runs. Never retry a long call: `retries.attempts: 0` on a 300s route, or three attempts turn five minutes into fifteen.

---

## Gateway tuning

Traffic swings between roughly 10 and 10,000 TPS, so gateways are sized for the start of a peak and scale from there. Confirm with `scripts/loadtest-gateway.sh`.

| Area | Setting | Why |
|---|---|---|
| CPU and memory | Request 2 CPU / 1Gi, limit 4 CPU / 2Gi | Envoy is CPU-bound; a tight limit shows up as p99 latency, not visible throttling |
| Replica floor | Min 4, max 20 | An HPA reacts only after a spike lands; the floor absorbs the first minute |
| HPA target | 50% CPU | Headroom for bursts |
| Scale-up | No stabilization, may double every 30s | Reacts immediately |
| Scale-down | 10 calm minutes, then 10%/min | Does not shrink between bursts of a batch window |
| Draining | `terminationDrainDuration: 60s`, grace 90s | Drain must be shorter than the grace period or the kubelet kills the proxy mid-drain |
| Spread | Node and zone topology spread | One node failure cannot take out most gateways |
| Rollouts | `maxUnavailable: 0` | Capacity never drops during an upgrade |
| Config size | `PILOT_FILTER_GATEWAY_CLUSTER_CONFIG: "true"` | Gateways receive config only for the apps routed through them |

### Capacity

Revision 2 put five gateways in one cluster: 20 pods at 2 CPU requested, 40 CPU reserved. Revision 3 is 2+2+1 across three clusters — the same 20 pods and the same 40 CPU for gateways, **plus three sets of control-plane and infrastructure nodes** instead of one.

That is the real cost of the DC-portability requirement, and it is worth having the number ready before someone else asks for it. Two levers: lower the floor in prod3, which is internal-only and probably does not see the peaks, or drop the request to 1 CPU while keeping the 4 CPU limit — which halves the reservation but makes the pods evictable under node pressure, a poor trade for an ingress tier.

### DDoS

Envoy has overload protection, which keeps the gateway standing and shields backends. That is not DDoS mitigation: a volumetric attack saturates the circuit before Envoy sees a packet.

Two things specific to this design:

- **F5 SNAT makes per-IP rate limiting at the gateway useless.** Envoy sees the F5 self-IP as the client. Rate limiting must key on JWT subject, API key or hostname — or you need PROXY protocol on the F5 virtual server.
- **TLS passthrough means F5 cannot do L7 inspection.** ASM cannot see inside the stream. That is the cost of preserving SNI and ALPN, and it belongs in a conversation with the security team rather than being discovered during an incident.

Worth adding before go-live: an explicit `max_concurrent_streams` on the gateway listener. HTTP/2 rapid reset (CVE-2023-44487) exploits stream multiplexing, and this design is deliberately end-to-end h2. It needs an EnvoyFilter, so it is not in the templates.

---

## Access logging

One `Telemetry` resource per cluster filtering `response.code >= 400`. At 10,000 TPS this is the largest single log source, and Instana already holds the traces.

**Prefer `>= 400` over `>= 500`.** The 404 triage workflow depends on access logs: `response_flags: NR` (no route) appears on a 404, which a `>= 500` filter hides. That is the most useful line when a VirtualService is misconfigured.

---

## Monitoring

`mesh_env` is now a per-cluster constant rather than a per-control-plane label. Keep it: if the three clusters federate into one alerting view, it is what tells you which cluster fired.

`IstioConfigRejected` remains the highest-value alert. A rejected xDS push means every gateway in that cluster is serving a **stale** route table, which presents to teams as intermittent 404s on apps that worked yesterday.

---

## Bundle contents

```
ossm3-prod-clusters/
├── OSSM_3_prod_cluster_design_summary.md   this document
├── DC_MIGRATION_RUNBOOK.md                 moving one cluster to another DC
├── three-cluster-dataflow.svg              ingress data flow
├── env/
│   ├── prod1.env  prod2.env  prod3.env     the only per-cluster values
├── scripts/
│   ├── 00-bootstrap-namespaces.sh          namespaces + the one label
│   ├── render.sh                           templates + env file -> rendered/
│   ├── validate-mesh.sh                    per-cluster checks, exit 1 on failure
│   ├── loadtest-gateway.sh                 drive load, sample the HPA
│   ├── gen-pki.sh                          two-tier CA + wildcard leaf
│   ├── import-cert.sh                      cert into a Java keystore/truststore
│   └── import-cacerts-fleet.sh             CA into every JDK under /usr/lib/jvm
├── templates/
│   ├── 01-metallb.yaml        05-gateway-workloads.yaml   09-monitoring.yaml
│   ├── 02-istio-cni.yaml      06-gateways.yaml            10-kyverno.yaml
│   ├── 03-istio.yaml          07-security.yaml            11-app-examples.yaml
│   └──                        08-telemetry.yaml
└── rendered/
    ├── prod1/   31 objects, 2 gateways, 5 TLS servers
    ├── prod2/   31 objects, 2 gateways, 5 TLS servers
    └── prod3/   24 objects, 1 gateway,  2 TLS servers
```

### Per cluster, in order

```bash
./scripts/render.sh env/prod1.env
./scripts/00-bootstrap-namespaces.sh app-a app-x

oc apply -f rendered/prod1/01-metallb.yaml
oc apply -f rendered/prod1/02-istio-cni.yaml      # wait for Healthy
oc apply -f rendered/prod1/03-istio.yaml
oc get istiorevisiontag stable -o jsonpath='{.status.istiodRef.name}{"\n"}'

# certificates: wildcard-apps-cert in every cluster,
#               wildcard-pub-cert in prod1 and prod2 ONLY
oc create -n istio-ingress secret tls wildcard-apps-cert \
  --cert=fullchain.crt --key=leaf.key

oc apply -f rendered/prod1/05-gateway-workloads.yaml
oc apply -f rendered/prod1/06-gateways.yaml
oc apply -f rendered/prod1/07-security.yaml
oc apply -f rendered/prod1/08-telemetry.yaml
oc apply -f rendered/prod1/09-monitoring.yaml
oc apply -f rendered/prod1/10-kyverno.yaml        # start in Audit

./scripts/validate-mesh.sh env/prod1.env
```

`11-app-examples.yaml` is reference material for the onboarding template, not something to apply as-is.

---

## To check before use

- [ ] **F5 is doing TLS passthrough**, not termination. A `clientssl` profile undoes the design: SNI is lost, Envoy falls back to a default filter chain, HTTP/2 stops being end to end. Verify with `openssl s_client -connect <f5-vip>:443 -servername <host> -alpn h2` — you must get your own certificate back and `ALPN protocol: h2`.
- [ ] **F5 health monitors target `/healthz/ready` on 15021**, not a TCP check on 443. A TCP check passes while Envoy is unready.
- [ ] **F5 idle timeout exceeds the longest Envoy timeout** you allow.
- [ ] **Wildcard DNS TTL is 60s** in all three clusters, set now rather than during a migration window.
- [ ] **Istio version is in the CRD enum**, same value in `IstioCNI` and `Istio`.
- [ ] `wildcard-pub-cert` exists in prod1 and prod2 and **not** in prod3.
- [ ] Each cluster has **one** `Istio` CR and **one** revision tag (`validate-mesh.sh` checks both).
- [ ] AuthorizationPolicy principals say `istio-ingress`, not `istio-ingress-<env>` — a stale principal denies everything.
- [ ] Kyverno starts in `Audit`, reviewed for a week, then `Enforce`.
- [ ] MetalLB mode: L2 means one node answers ARP per VIP and its NIC is the ceiling. Confirm whether BGP is available.

---

## Open items

- `max_concurrent_streams` on the gateway listener — EnvoyFilter, worth adding before go-live.
- Maximum connection age, to rebalance long-lived connections after a scale-up — also an EnvoyFilter.
- Whether prod3's floor of 4 replicas is justified given it carries no public traffic.
- Certificate rotation: four certificates across three clusters now expire independently. Decide between manual rotation with the 21-day alert, or cert-manager with a Vault issuer per cluster — the latter is also what the DC migration runbook assumes.
- GSLB wide-IP configuration for all three mesh domains, which is Phase 0 of any datacenter move.
- Whether any traffic crosses between the three environments. If it does, it already traverses an ingress gateway, and it decides which environment can move first.

---

## Embedded file contents

The full text of every file follows, so this document stands alone if the zip is separated from it. The `templates/` versions are shown; `rendered/` is what those become after `render.sh` substitutes an env file.

### `env/prod1.env`

```bash
# Cluster: prod1  —  datacenter DC1
# Only these values differ between clusters. Everything else is identical.
ENV_NAME=prod1
MESH_DOMAIN=apps.prod1.example.com
PUBLIC_DOMAIN=example.com
HAS_EXTERNAL=true
VIP_INTERNAL=10.40.178.221
VIP_EXTERNAL=10.40.178.222
METALLB_POOL=10.40.178.220-10.40.178.230
NODE_NIC=enp1s0
ISTIO_VERSION=v1.30.2
```

### `env/prod2.env`

```bash
# Cluster: prod2  —  datacenter DC1
ENV_NAME=prod2
MESH_DOMAIN=apps.prod2.example.com
PUBLIC_DOMAIN=example.com
HAS_EXTERNAL=true
VIP_INTERNAL=10.40.179.221
VIP_EXTERNAL=10.40.179.222
METALLB_POOL=10.40.179.220-10.40.179.230
NODE_NIC=enp1s0
ISTIO_VERSION=v1.30.2
```

### `env/prod3.env`

```bash
# Cluster: prod3  —  datacenter DC1
# Internal-only. No external gateway, no external VIP, no public certificate.
ENV_NAME=prod3
MESH_DOMAIN=apps.prod3.example.com
PUBLIC_DOMAIN=example.com
HAS_EXTERNAL=false
VIP_INTERNAL=10.40.180.221
VIP_EXTERNAL=
METALLB_POOL=10.40.180.220-10.40.180.230
NODE_NIC=enp1s0
ISTIO_VERSION=v1.30.2
```

### `scripts/00-bootstrap-namespaces.sh`

```bash
#!/usr/bin/env bash
# =============================================================================
# Create and label the namespaces one cluster needs.
#
# Run this against ONE cluster, from that cluster's kubecontext. Each
# environment is its own cluster now, so there is no per-environment loop and
# no environment suffix on any namespace name:
#
#   istio-cni       the CNI DaemonSet
#   istio-system    the control plane (and the mesh root namespace)
#   istio-ingress   the gateway pods
#
# Application namespaces need ONE label:
#
#   istio.io/rev=stable
#
# That is the whole change from the shared-cluster design, which needed
# istio-discovery as well and could fail when the two disagreed - a namespace
# watched by one control plane and injected by another, with config that looked
# correct and never took effect. One mesh per cluster removes the possibility.
#
# Usage:
#   ./00-bootstrap-namespaces.sh                     platform namespaces only
#   ./00-bootstrap-namespaces.sh app-a app-x batch   plus these app namespaces
#   ./00-bootstrap-namespaces.sh --context prod2 app-a
# =============================================================================
set -euo pipefail

REV_TAG="stable"
OC_ARGS=()

while [ "$#" -gt 0 ] && [[ "$1" == --* ]]; do
  case "$1" in
    --context) OC_ARGS+=(--context "$2"); shift 2 ;;
    --rev)     REV_TAG="$2"; shift 2 ;;
    -h|--help) sed -n '2,/^# ====/p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
done

oc_() { oc "${OC_ARGS[@]}" "$@"; }
say() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }

ensure_ns() {
  if oc_ get ns "$1" >/dev/null 2>&1; then
    echo "    namespace/$1 already exists"
  else
    oc_ create ns "$1"
  fi
}

CURRENT_CTX="$(oc_ config current-context 2>/dev/null || echo unknown)"
say "Cluster context: $CURRENT_CTX"
echo "    If that is not the cluster you meant, stop now."

say "Platform namespaces"
ensure_ns istio-cni
ensure_ns istio-system
ensure_ns istio-ingress

# The gateway namespace is injected from the revision tag. The control-plane
# namespace is NOT injected - istiod runs there, it does not get a sidecar.
oc_ label ns istio-ingress "istio.io/rev=$REV_TAG" --overwrite
echo "    istio-ingress labelled istio.io/rev=$REV_TAG"

if [ "$#" -gt 0 ]; then
  say "Application namespaces"
  for ns in "$@"; do
    ensure_ns "$ns"
    oc_ label ns "$ns" "istio.io/rev=$REV_TAG" --overwrite
    oc_ label ns "$ns" "exposure=internal"     --overwrite
    echo "    $ns  rev=$REV_TAG  exposure=internal"
  done
  cat <<'NOTE'

    exposure=internal is the default for every new namespace. Only the platform
    team promotes one to exposure=external, and only in a cluster that has an
    external gateway. In the prod3 cluster there is nothing for it to unlock.
NOTE
fi

say "Verification"
printf '%-18s %-10s %-10s\n' NAMESPACE REV EXPOSURE
oc_ get ns -o json | python3 -c '
import json, sys
for item in json.load(sys.stdin)["items"]:
    labels = item["metadata"].get("labels", {})
    rev = labels.get("istio.io/rev")
    if rev is None:
        continue
    print("%-18s %-10s %-10s" % (
        item["metadata"]["name"], rev, labels.get("exposure", "-")))
'

cat <<'NEXT'

Next:
  ./scripts/render.sh env/<env>.env
  oc apply -f rendered/<env>/01-metallb.yaml
  oc apply -f rendered/<env>/02-istio-cni.yaml
  oc apply -f rendered/<env>/03-istio.yaml

A namespace with no istio.io/rev label is simply not in the mesh. That is a
valid state for infrastructure namespaces; it is a bug for an application one.
NEXT
```

### `scripts/render.sh`

```bash
#!/usr/bin/env bash
# =============================================================================
# Render the manifest set for one cluster from its env file.
#
#   ./render.sh env/prod1.env            -> rendered/prod1/
#   ./render.sh env/prod3.env            -> rendered/prod3/  (no external)
#   ./render.sh                          -> renders every env file found
#
# Every cluster gets the SAME manifests. Only the values in the env file
# differ, and there are nine of them. If you find yourself wanting a tenth,
# ask whether it belongs in the env file or whether the clusters are drifting.
#
# When HAS_EXTERNAL=false the blocks between these marker pairs are stripped
# entirely, markers included:
#
#   EXTERNAL-BEGIN / EXTERNAL-END   the external gateway, SA, Service, HPA, PDB,
#                                   the external Gateway CR, the exposed-app
#                                   VirtualService example
#   PUBSERVER-BEGIN / PUBSERVER-END the https-pub TLS server on gw-internal
#   PUBHOST-BEGIN  / PUBHOST-END    the public host on the HTTP redirect server
#
# The result for prod3 is a cluster with no external component at all: no
# Deployment, no Service, no VIP, no public certificate, and no SPIFFE identity
# named gw-external. Absence is a stronger control than configuration.
# =============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
TEMPLATE_DIR="$ROOT/templates"
OUT_ROOT="$ROOT/rendered"

render_one() {
  local env_file="$1"
  [ -f "$env_file" ] || { echo "env file not found: $env_file" >&2; return 1; }

  # shellcheck disable=SC1090
  set -a; . "$env_file"; set +a

  : "${ENV_NAME:?ENV_NAME missing from $env_file}"
  : "${MESH_DOMAIN:?MESH_DOMAIN missing}"
  : "${PUBLIC_DOMAIN:?PUBLIC_DOMAIN missing}"
  : "${VIP_INTERNAL:?VIP_INTERNAL missing}"
  : "${METALLB_POOL:?METALLB_POOL missing}"
  : "${ISTIO_VERSION:?ISTIO_VERSION missing}"
  : "${NODE_NIC:?NODE_NIC missing}"
  HAS_EXTERNAL="${HAS_EXTERNAL:-false}"

  if [ "$HAS_EXTERNAL" = "true" ] && [ -z "${VIP_EXTERNAL:-}" ]; then
    echo "ERROR: $ENV_NAME has HAS_EXTERNAL=true but no VIP_EXTERNAL" >&2
    return 1
  fi

  local out="$OUT_ROOT/$ENV_NAME"
  rm -rf "$out"; mkdir -p "$out"

  local f base tmp
  for f in "$TEMPLATE_DIR"/*.yaml; do
    base="$(basename "$f")"
    tmp="$out/.$base.tmp"

    if [ "$HAS_EXTERNAL" = "true" ]; then
      grep -v -E '^# (EXTERNAL|PUBSERVER|PUBHOST)-(BEGIN|END)$' "$f" > "$tmp"
    else
      awk '
        /^# (EXTERNAL|PUBSERVER|PUBHOST)-BEGIN$/ { skip=1 }
        !skip                                    { print }
        /^# (EXTERNAL|PUBSERVER|PUBHOST)-END$/   { skip=0 }
      ' "$f" > "$tmp"
    fi

    sed -e "s|__ENV_NAME__|$ENV_NAME|g" \
        -e "s|__MESH_DOMAIN__|$MESH_DOMAIN|g" \
        -e "s|__PUBLIC_DOMAIN__|$PUBLIC_DOMAIN|g" \
        -e "s|__VIP_INTERNAL__|$VIP_INTERNAL|g" \
        -e "s|__VIP_EXTERNAL__|${VIP_EXTERNAL:-}|g" \
        -e "s|__METALLB_POOL__|$METALLB_POOL|g" \
        -e "s|__NODE_NIC__|$NODE_NIC|g" \
        -e "s|__ISTIO_VERSION__|$ISTIO_VERSION|g" \
        "$tmp" > "$out/$base"
    rm -f "$tmp"

    # Never ship a manifest with an unsubstituted field.
    if grep -q '__[A-Z_]*__' "$out/$base"; then
      echo "ERROR: unresolved placeholder in $out/$base" >&2
      grep -n '__[A-Z_]*__' "$out/$base" >&2
      return 1
    fi
  done

  local gw_count
  gw_count=$(grep -c 'kind: Gateway' "$out/06-gateways.yaml" || true)
  printf '  %-7s %-28s internal=%-15s external=%-15s gateways=%s\n' \
    "$ENV_NAME" "$MESH_DOMAIN" "$VIP_INTERNAL" "${VIP_EXTERNAL:-none}" "$gw_count"
}

echo "Rendering into $OUT_ROOT"
if [ "$#" -gt 0 ]; then
  for e in "$@"; do render_one "$e"; done
else
  for e in "$ROOT"/env/*.env; do ( render_one "$e" ); done
fi

cat <<'NEXT'

Apply one cluster, in order (from that cluster's kubecontext):

  ./scripts/00-bootstrap-namespaces.sh
  oc apply -f rendered/<env>/01-metallb.yaml
  oc apply -f rendered/<env>/02-istio-cni.yaml      # wait for Healthy
  oc apply -f rendered/<env>/03-istio.yaml          # Istio CR + tag
  # create wildcard-apps-cert (and wildcard-pub-cert where applicable)
  oc apply -f rendered/<env>/05-gateway-workloads.yaml
  oc apply -f rendered/<env>/06-gateways.yaml
  oc apply -f rendered/<env>/07-security.yaml
  oc apply -f rendered/<env>/08-telemetry.yaml
  oc apply -f rendered/<env>/09-monitoring.yaml
  oc apply -f rendered/<env>/10-kyverno.yaml        # start in Audit
  ./scripts/validate-mesh.sh env/<env>.env

11-app-examples.yaml is reference material, not something to apply as-is.
NEXT
```

### `scripts/validate-mesh.sh`

```bash
#!/usr/bin/env bash
# =============================================================================
# Validate one cluster. Read-only.
#
#   ./validate-mesh.sh env/prod1.env
#   ./validate-mesh.sh env/prod1.env --with-dns
#
# Exit 0 = everything passed, 1 = at least one FAIL.
#
# The cross-environment isolation checks from the shared-cluster version are
# gone: the environments are separate clusters now, so there is no shared route
# table to leak through. What replaces them is a check that THIS cluster serves
# only its own domain (section 6) and the DNS check that its wildcard resolves
# to its own VIP (section 8).
# =============================================================================
set -uo pipefail

ENV_FILE="${1:-}"
[ -n "$ENV_FILE" ] || { echo "usage: $0 env/<env>.env [--with-dns]" >&2; exit 2; }
[ -f "$ENV_FILE" ] || { echo "env file not found: $ENV_FILE" >&2; exit 2; }
# shellcheck disable=SC1090
set -a; . "$ENV_FILE"; set +a
HAS_EXTERNAL="${HAS_EXTERNAL:-false}"

WITH_DNS=false
[ "${2:-}" = "--with-dns" ] && WITH_DNS=true

PASS=0; FAIL=0; WARN=0
ok()   { printf '  \033[32mPASS\033[0m  %s\n' "$*"; PASS=$((PASS+1)); }
bad()  { printf '  \033[31mFAIL\033[0m  %s\n' "$*"; FAIL=$((FAIL+1)); }
warn() { printf '  \033[33mWARN\033[0m  %s\n' "$*"; WARN=$((WARN+1)); }
sec()  { printf '\n\033[1m== %s\033[0m\n' "$*"; }

printf '\033[1mCluster: %s   domain: %s   context: %s\033[0m\n' \
  "$ENV_NAME" "$MESH_DOMAIN" "$(oc config current-context 2>/dev/null || echo unknown)"

# -----------------------------------------------------------------------------
sec "1. Control plane"
# -----------------------------------------------------------------------------
cni=$(oc get istiocni --no-headers 2>/dev/null | wc -l | tr -d ' ')
[ "$cni" = "1" ] && ok "one IstioCNI" || bad "found $cni IstioCNI objects, expected 1"
[ "$(oc get istiocni default -o jsonpath='{.status.state}' 2>/dev/null)" = "Healthy" ] \
  && ok "IstioCNI Healthy" || bad "IstioCNI not Healthy"

n=$(oc get istio --no-headers 2>/dev/null | wc -l | tr -d ' ')
if [ "$n" = "1" ]; then
  ok "one Istio CR (one mesh per cluster)"
else
  bad "found $n Istio CRs - this design expects exactly 1 per cluster"
fi
[ "$(oc get istio default -o jsonpath='{.status.state}' 2>/dev/null)" = "Healthy" ] \
  && ok "Istio/default Healthy" || bad "Istio/default not Healthy"

strategy=$(oc get istio default -o jsonpath='{.spec.updateStrategy.type}' 2>/dev/null)
[ "$strategy" = "RevisionBased" ] && ok "updateStrategy RevisionBased" \
  || warn "updateStrategy is '$strategy' - InPlace gives no parallel revision to roll back to"

# -----------------------------------------------------------------------------
sec "2. Revision tag"
# -----------------------------------------------------------------------------
rev=$(oc get istiorevisiontag stable -o jsonpath='{.status.istiodRef.name}' 2>/dev/null)
if [ -n "$rev" ]; then
  ok "tag 'stable' -> $rev"
  oc get istiorevision "$rev" >/dev/null 2>&1 \
    && ok "that revision exists" \
    || bad "tag points at '$rev' which does not exist - namespaces have no control plane"
else
  bad "tag 'stable' does not resolve"
fi

tags=$(oc get istiorevisiontag --no-headers 2>/dev/null | wc -l | tr -d ' ')
[ "$tags" -gt 1 ] && warn "$tags tags present - expected 1 outside a canary upgrade"

# -----------------------------------------------------------------------------
sec "3. Namespace labels"
# -----------------------------------------------------------------------------
# One label now. The old two-label mismatch failure cannot occur.
stale=$(oc get ns -o json 2>/dev/null | python3 -c '
import json,sys
out=[i["metadata"]["name"] for i in json.load(sys.stdin)["items"]
     if "istio-discovery" in i["metadata"].get("labels",{})]
print(" ".join(out))
')
[ -z "$stale" ] && ok "no leftover istio-discovery labels" \
                || warn "istio-discovery still set on: $stale (harmless, but now meaningless)"

injected=$(oc get ns -l "istio.io/rev=stable" --no-headers 2>/dev/null | wc -l | tr -d ' ')
ok "$injected namespace(s) labelled istio.io/rev=stable"

# -----------------------------------------------------------------------------
sec "4. Gateways and VIPs"
# -----------------------------------------------------------------------------
ip=$(oc -n istio-ingress get svc istio-gw-internal \
       -o jsonpath='{.status.loadBalancer.ingress[0].ip}' 2>/dev/null)
[ "$ip" = "$VIP_INTERNAL" ] && ok "internal VIP $ip" \
  || bad "internal VIP is '${ip:-pending}', expected $VIP_INTERNAL"

oc -n istio-ingress get secret wildcard-apps-cert >/dev/null 2>&1 \
  && ok "wildcard-apps-cert present" \
  || bad "wildcard-apps-cert MISSING - the gateway resets TLS with 0 bytes read"

if [ "$HAS_EXTERNAL" = "true" ]; then
  ip=$(oc -n istio-ingress get svc istio-gw-external \
         -o jsonpath='{.status.loadBalancer.ingress[0].ip}' 2>/dev/null)
  [ "$ip" = "$VIP_EXTERNAL" ] && ok "external VIP $ip" \
    || bad "external VIP is '${ip:-pending}', expected $VIP_EXTERNAL"
  oc -n istio-ingress get secret wildcard-pub-cert >/dev/null 2>&1 \
    && ok "wildcard-pub-cert present (needed on BOTH gateways)" \
    || bad "wildcard-pub-cert MISSING - exposed apps will 404 from the intranet"
else
  # In an internal-only cluster, absence IS the control. Anything external here
  # is a finding, not a configuration choice.
  if oc -n istio-ingress get deploy,svc,sa 2>/dev/null | grep -qi external; then
    bad "external components present in an internal-only cluster"
  else
    ok "no external gateway components"
  fi
  if oc -n istio-ingress get secret wildcard-pub-cert >/dev/null 2>&1; then
    bad "public certificate present - that key has no business in this cluster"
  else
    ok "no public key material"
  fi
fi

# -----------------------------------------------------------------------------
sec "5. mTLS"
# -----------------------------------------------------------------------------
# Without STRICT, source.principal is empty and every AuthorizationPolicy that
# matches on principals denies everything.
mode=$(oc -n istio-system get peerauthentication default -o jsonpath='{.spec.mtls.mode}' 2>/dev/null)
[ "$mode" = "STRICT" ] && ok "mTLS STRICT in the mesh root namespace" \
  || bad "mTLS is '${mode:-missing}' in istio-system - exposure enforcement will not work"

# -----------------------------------------------------------------------------
sec "6. This cluster serves only its own domain"
# -----------------------------------------------------------------------------
POD=$(oc -n istio-ingress get pod -l istio=gw-internal \
        -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
if [ -n "$POD" ]; then
  hosts=$(istioctl -n istio-ingress proxy-config routes "$POD" -o json 2>/dev/null \
            | python3 -c '
import json,sys
try: data=json.load(sys.stdin)
except Exception: sys.exit(0)
seen=set()
for rc in data:
    for vh in rc.get("virtualHosts",[]) or []:
        for d in vh.get("domains",[]) or []:
            if "." in d and "*" not in d: seen.add(d.split(":")[0])
print("\n".join(sorted(seen)))
')
  foreign=$(echo "$hosts" | grep -E '\.apps\.' | grep -v "$MESH_DOMAIN" || true)
  [ -z "$foreign" ] && ok "no other cluster's mesh hostnames are routed here" \
                    || bad "foreign mesh hostnames routed here: $(echo "$foreign" | tr '\n' ' ')"

  chains=$(istioctl -n istio-ingress proxy-config listeners "$POD" --port 8443 -o json 2>/dev/null \
             | python3 -c 'import json,sys
try: d=json.load(sys.stdin)
except Exception: print(0); sys.exit()
print(sum(len(l.get("filterChains",[])) for l in d))')
  want=$([ "$HAS_EXTERNAL" = "true" ] && echo 2 || echo 1)
  [ "$chains" = "$want" ] && ok "$chains TLS filter chain(s) on 8443, as expected" \
    || warn "expected $want TLS filter chain(s) on 8443, found ${chains:-0} (port-name collision?)"
else
  warn "no gw-internal pod yet - skipping route checks"
fi

# -----------------------------------------------------------------------------
sec "7. Config validity and capacity"
# -----------------------------------------------------------------------------
if istioctl analyze -A >/tmp/analyze-$ENV_NAME.txt 2>&1; then
  ok "istioctl analyze clean"
else
  warn "istioctl analyze reported findings (/tmp/analyze-$ENV_NAME.txt)"
fi

for g in internal external; do
  [ "$g" = external ] && [ "$HAS_EXTERNAL" != "true" ] && continue
  cur=$(oc -n istio-ingress get hpa "istio-gw-$g" -o jsonpath='{.status.currentReplicas}' 2>/dev/null)
  max=$(oc -n istio-ingress get hpa "istio-gw-$g" -o jsonpath='{.spec.maxReplicas}' 2>/dev/null)
  [ -z "$cur" ] && continue
  if [ "$cur" -ge "$max" ] 2>/dev/null; then
    warn "gw-$g at max replicas ($cur/$max) - no headroom"
  else
    ok "gw-$g replicas $cur/$max"
  fi
done

# -----------------------------------------------------------------------------
if $WITH_DNS; then
sec "8. DNS and live TLS"
# -----------------------------------------------------------------------------
  if command -v dig >/dev/null; then
    got=$(dig +short "probe.$MESH_DOMAIN" | tail -1)
    [ "$got" = "$VIP_INTERNAL" ] && ok "wildcard resolves to $VIP_INTERNAL" \
      || bad "wildcard resolves to '${got:-NXDOMAIN}', expected $VIP_INTERNAL"
    # Low TTL is what makes a datacenter cutover quick. Check it before you
    # need it, not during the migration window.
    ttl=$(dig "probe.$MESH_DOMAIN" | awk '/IN[ \t]+A/ {print $2; exit}')
    if [ -n "$ttl" ] && [ "$ttl" -le 300 ] 2>/dev/null; then
      ok "wildcard TTL ${ttl}s"
    else
      warn "wildcard TTL is ${ttl:-unknown}s - keep it at 60s for a fast DC cutover"
    fi
  else
    warn "dig not installed - skipping DNS checks"
  fi

  out=$(echo | timeout 10 openssl s_client -connect "$VIP_INTERNAL:443" \
          -servername "probe.$MESH_DOMAIN" -alpn h2 2>/dev/null)
  echo "$out" | grep -q 'ALPN protocol: h2' \
    && ok "negotiates HTTP/2 end to end" \
    || bad "no h2 - is something terminating TLS in front of Envoy?"
fi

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

# One mesh per cluster, so the gateway namespace is fixed.
GW_NS="${GW_NS:-istio-ingress}"
GW_LABEL="${GW_LABEL:-istio=gw-internal}"

echo "Host         : $HOST"
echo "VIP          : $VIP"
echo "Gateway ns   : $GW_NS  ($GW_LABEL)"
echo "Context      : $(oc config current-context 2>/dev/null || echo unknown)"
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

### `scripts/import-cert.sh`

```bash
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
```

### `scripts/import-cacerts-fleet.sh`

```bash
#!/usr/bin/env bash
# =============================================================================
# import-cacerts-fleet.sh
#
# Find every JDK under /usr/lib/jvm, keep the ones matching the wanted major
# versions, locate each one's cacerts truststore, and import a CA certificate
# into all of them.
#
# Built for a fleet where several JDKs are installed side by side and some are
# symlinks to each other. The things it gets right:
#
#   - Java 9+ keeps cacerts at lib/security/cacerts.
#     Java 8 keeps it at jre/lib/security/cacerts. Both are handled.
#   - Symlinked JDKs (java-1.21.0-... -> java-21-...) share ONE cacerts file.
#     Importing twice into the same file is how you get a duplicate-alias
#     error halfway through a fleet run. Deduplicated by real path.
#   - Idempotent. If the alias already holds this exact certificate the JDK is
#     skipped, so the script is safe to re-run and safe to put in Ansible.
#   - If the alias exists holding a DIFFERENT certificate, it stops and tells
#     you, rather than silently leaving half the fleet on the old CA.
#   - Backs up each cacerts before writing.
#
# Usage:
#   ./import-cacerts-fleet.sh -f root-ca.crt -a corp-root
#   ./import-cacerts-fleet.sh -f root-ca.crt -a corp-root --dry-run
#   ./import-cacerts-fleet.sh -f root-ca.crt -a corp-root --versions 8,11,17,21
#   ./import-cacerts-fleet.sh -f root-ca.crt -a corp-root --yes        # no prompt
#   ./import-cacerts-fleet.sh --list                                   # just inventory
#
# Exit codes:  0 all good (or nothing to do)   1 at least one failure
#              2 bad arguments / preconditions
#
# Run as root, or as the owner of the JDK directories.
# =============================================================================
set -uo pipefail

JVM_DIR="/usr/lib/jvm"
CERT_FILE=""
ALIAS=""
WANT_VERSIONS="17,21"
STOREPASS="changeit"          # the JDK default; override with -p
DRY_RUN=false
ASSUME_YES=false
LIST_ONLY=false
BACKUP_DIR=""
FORCE_REPLACE=false

STAMP="$(date +%Y%m%d-%H%M%S)"

c_red=$'\033[31m'; c_grn=$'\033[32m'; c_yel=$'\033[33m'; c_bld=$'\033[1m'; c_off=$'\033[0m'
die()  { printf '%sERROR%s  %s\n' "$c_red" "$c_off" "$*" >&2; exit 2; }
warn() { printf '%sWARN%s   %s\n' "$c_yel" "$c_off" "$*" >&2; }
info() { printf '%s•%s %s\n' "$c_grn" "$c_off" "$*"; }
head_() { printf '\n%s== %s%s\n' "$c_bld" "$*" "$c_off"; }

usage() { sed -n '2,/^# ====/p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }

# ---------------------------------------------------------------------------
while [ $# -gt 0 ]; do
  case "$1" in
    -f|--file)     CERT_FILE="$2"; shift 2 ;;
    -a|--alias)    ALIAS="$2"; shift 2 ;;
    -v|--versions) WANT_VERSIONS="$2"; shift 2 ;;
    -p|--password) STOREPASS="$2"; shift 2 ;;
    -d|--jvm-dir)  JVM_DIR="$2"; shift 2 ;;
    -b|--backup-dir) BACKUP_DIR="$2"; shift 2 ;;
    --dry-run)     DRY_RUN=true; shift ;;
    --yes|-y)      ASSUME_YES=true; shift ;;
    --list)        LIST_ONLY=true; shift ;;
    --force)       FORCE_REPLACE=true; shift ;;
    -h|--help)     usage 0 ;;
    *) die "unknown option '$1' (try --help)" ;;
  esac
done

command -v keytool >/dev/null 2>&1 || true   # may come from a discovered JDK
command -v openssl >/dev/null 2>&1 || die "openssl not found"
[ -d "$JVM_DIR" ] || die "JVM directory not found: $JVM_DIR"

IFS=',' read -r -a VERSION_LIST <<<"$WANT_VERSIONS"

want_version() {
  local v="$1"
  for w in "${VERSION_LIST[@]}"; do [ "$v" = "${w// /}" ] && return 0; done
  return 1
}

# ---------------------------------------------------------------------------
# Work out a JDK's MAJOR version.
#   21.0.13.1 -> 21        17.0.9 -> 17        1.8.0_392 -> 8
# Prefer the release file; fall back to running bin/java, which is slower but
# works for tarball installs that ship no release file.
# ---------------------------------------------------------------------------
major_version() {
  local home="$1" raw=""
  if [ -r "$home/release" ]; then
    raw=$(grep -m1 '^JAVA_VERSION=' "$home/release" 2>/dev/null | cut -d'"' -f2)
  fi
  if [ -z "$raw" ] && [ -x "$home/bin/java" ]; then
    raw=$("$home/bin/java" -version 2>&1 | head -1 | sed -n 's/.*"\([0-9._]*\).*/\1/p')
  fi
  [ -z "$raw" ] && return 1
  case "$raw" in
    1.*) echo "$raw" | cut -d. -f2 ;;   # 1.8.0_392 -> 8
    *)   echo "$raw" | cut -d. -f1 ;;   # 21.0.13.1 -> 21
  esac
}

# Java 9+ : lib/security/cacerts     Java 8 : jre/lib/security/cacerts
find_cacerts() {
  local home="$1"
  for p in "$home/lib/security/cacerts" "$home/jre/lib/security/cacerts"; do
    [ -f "$p" ] && { echo "$p"; return 0; }
  done
  return 1
}

# ---------------------------------------------------------------------------
# Inventory
# ---------------------------------------------------------------------------
head_ "Scanning $JVM_DIR"

declare -a ROWS=()           # version|home|cacerts|realpath|note
declare -A SEEN_REAL=()      # realpath -> the home that claimed it

# Real directories first, symlinks second. When two entries share one cacerts
# file we want the real JDK directory to be the one that claims it, not the
# version-alias symlink that happens to sort earlier.
SCAN_ORDER=()
for h in "$JVM_DIR"/*; do [ -d "$h" ] && [ ! -L "$h" ] && SCAN_ORDER+=("$h"); done
for h in "$JVM_DIR"/*; do [ -d "$h" ] && [   -L "$h" ] && SCAN_ORDER+=("$h"); done

for home in "${SCAN_ORDER[@]}"; do
  [ -d "$home" ] || continue

  ver=$(major_version "$home") || {
    printf '  %-34s %s\n' "$(basename "$home")" "skipped: no version detected"
    continue
  }

  cac=$(find_cacerts "$home") || {
    printf '  %-34s %-5s %s\n' "$(basename "$home")" "$ver" "skipped: no cacerts found"
    continue
  }

  real=$(readlink -f "$cac")
  note=""
  if [ -n "${SEEN_REAL[$real]:-}" ]; then
    note="duplicate of ${SEEN_REAL[$real]} (same file)"
  else
    SEEN_REAL[$real]="$(basename "$home")"
  fi

  selected="no"
  if want_version "$ver" && [ -z "$note" ]; then selected="yes"; fi

  printf '  %-34s %-5s %-9s %s\n' \
    "$(basename "$home")" "$ver" \
    "$( [ "$selected" = yes ] && echo "SELECT" || echo "skip" )" \
    "${note:-$cac}"

  [ "$selected" = "yes" ] && ROWS+=("$ver|$home|$cac|$real")
done

if [ "${#ROWS[@]}" -eq 0 ]; then
  warn "no JDKs matching version(s) [$WANT_VERSIONS] with a writable cacerts were found"
  $LIST_ONLY && exit 0
  exit 0
fi

info "${#ROWS[@]} truststore(s) selected (symlinked duplicates collapsed)"
$LIST_ONLY && exit 0

# ---------------------------------------------------------------------------
# Certificate checks - do these once, not per JDK
# ---------------------------------------------------------------------------
[ -n "$CERT_FILE" ] || die "-f/--file is required"
[ -f "$CERT_FILE" ] || die "certificate not found: $CERT_FILE"
[ -n "$ALIAS" ]     || die "-a/--alias is required"

TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
NORM="$TMP/cert.pem"

if grep -q 'BEGIN CERTIFICATE' "$CERT_FILE" 2>/dev/null; then
  openssl x509 -in "$CERT_FILE" -out "$NORM" 2>/dev/null || die \
"file looks like PEM but openssl cannot parse it: $CERT_FILE
     A common cause is concatenation with no trailing newline, producing
     -----END CERTIFICATE----------BEGIN CERTIFICATE----- on one line."
else
  openssl x509 -inform DER -in "$CERT_FILE" -out "$NORM" 2>/dev/null \
    || die "could not parse $CERT_FILE as PEM or DER"
fi

head_ "Certificate"
openssl x509 -in "$NORM" -noout -subject -issuer -dates | sed 's/^/  /'
FPR=$(openssl x509 -in "$NORM" -noout -fingerprint -sha256 | cut -d= -f2)
echo "  SHA-256 $FPR"

openssl x509 -in "$NORM" -noout -checkend 0 >/dev/null 2>&1 \
  || die "this certificate has already EXPIRED"
openssl x509 -in "$NORM" -noout -checkend 2592000 >/dev/null 2>&1 \
  || warn "expires within 30 days"

if ! openssl x509 -in "$NORM" -noout -ext basicConstraints 2>/dev/null | grep -q 'CA:TRUE'; then
  warn "this is a LEAF certificate, not a CA. Trusting a leaf stops working at"
  warn "its next renewal. Import the issuing CA certificate instead."
fi

# ---------------------------------------------------------------------------
# Plan, then confirm
# ---------------------------------------------------------------------------
head_ "Plan"
printf '  alias      : %s\n  versions   : %s\n  truststores: %s\n' \
  "$ALIAS" "$WANT_VERSIONS" "${#ROWS[@]}"
for row in "${ROWS[@]}"; do
  IFS='|' read -r ver home cac real <<<"$row"
  w=$( [ -w "$cac" ] && echo "" || echo "  ${c_yel}[not writable by $(id -un)]${c_off}" )
  printf '    jdk%-4s %s%s\n' "$ver" "$cac" "$w"
done

if $DRY_RUN; then
  info "dry run - nothing was changed"
  exit 0
fi

if ! $ASSUME_YES; then
  if [ -t 0 ]; then
    read -r -p $'\nProceed? [y/N] ' reply
    case "$reply" in y|Y|yes|YES) ;; *) info "aborted"; exit 0 ;; esac
  else
    die "not a terminal and --yes was not given - refusing to modify truststores unattended"
  fi
fi

# ---------------------------------------------------------------------------
# Import
# ---------------------------------------------------------------------------
head_ "Importing"
OK=0; SKIP=0; FAIL=0

for row in "${ROWS[@]}"; do
  IFS='|' read -r ver home cac real <<<"$row"
  KT="$home/bin/keytool"
  [ -x "$KT" ] || KT="$(command -v keytool 2>/dev/null)"
  label="jdk$ver ($(basename "$home"))"

  if [ -z "$KT" ] || [ ! -x "$KT" ]; then
    printf '  %sFAIL%s %-30s no keytool\n' "$c_red" "$c_off" "$label"
    FAIL=$((FAIL+1)); continue
  fi

  # --- already present with the same certificate? -> idempotent skip --------
  existing=$("$KT" -list -keystore "$cac" -storepass "$STOREPASS" -alias "$ALIAS" \
               -v 2>/dev/null | grep -m1 'SHA256:' | sed 's/.*SHA256: //')
  if [ -n "$existing" ]; then
    if [ "$existing" = "$FPR" ]; then
      printf '  %sSKIP%s %-30s alias already holds this certificate\n' "$c_grn" "$c_off" "$label"
      SKIP=$((SKIP+1)); continue
    fi
    if ! $FORCE_REPLACE; then
      printf '  %sFAIL%s %-30s alias exists with a DIFFERENT certificate\n' "$c_red" "$c_off" "$label"
      printf '       existing %s\n       new      %s\n       re-run with --force to replace it\n' \
        "$existing" "$FPR"
      FAIL=$((FAIL+1)); continue
    fi
    "$KT" -delete -alias "$ALIAS" -keystore "$cac" -storepass "$STOREPASS" >/dev/null 2>&1
  fi

  if [ ! -w "$cac" ]; then
    printf '  %sFAIL%s %-30s not writable by %s\n' "$c_red" "$c_off" "$label" "$(id -un)"
    FAIL=$((FAIL+1)); continue
  fi

  # --- backup --------------------------------------------------------------
  if [ -n "$BACKUP_DIR" ]; then
    mkdir -p "$BACKUP_DIR"
    bak="$BACKUP_DIR/$(basename "$home").cacerts.$STAMP"
  else
    bak="$cac.$STAMP.bak"
  fi
  cp -p "$cac" "$bak" 2>/dev/null || {
    printf '  %sFAIL%s %-30s could not write a backup\n' "$c_red" "$c_off" "$label"
    FAIL=$((FAIL+1)); continue
  }

  # --- import --------------------------------------------------------------
  if out=$("$KT" -importcert -noprompt -trustcacerts \
             -alias "$ALIAS" -file "$NORM" \
             -keystore "$cac" -storepass "$STOREPASS" 2>&1); then
    printf '  %sOK%s   %-30s imported (backup: %s)\n' "$c_grn" "$c_off" "$label" "$(basename "$bak")"
    OK=$((OK+1))
  else
    printf '  %sFAIL%s %-30s %s\n' "$c_red" "$c_off" "$label" \
      "$(echo "$out" | grep -iv 'picked up' | head -1)"
    cp -p "$bak" "$cac" 2>/dev/null && printf '       restored from backup\n'
    FAIL=$((FAIL+1))
  fi
done

# ---------------------------------------------------------------------------
# Verify independently of the import step
# ---------------------------------------------------------------------------
head_ "Verification"
for row in "${ROWS[@]}"; do
  IFS='|' read -r ver home cac real <<<"$row"
  KT="$home/bin/keytool"; [ -x "$KT" ] || KT="$(command -v keytool 2>/dev/null)"
  [ -x "$KT" ] || continue
  got=$("$KT" -list -keystore "$cac" -storepass "$STOREPASS" -alias "$ALIAS" -v 2>/dev/null \
          | grep -m1 'SHA256:' | sed 's/.*SHA256: //')
  if [ "$got" = "$FPR" ]; then
    printf '  %sPASS%s jdk%-4s %s\n' "$c_grn" "$c_off" "$ver" "$cac"
  else
    printf '  %sFAIL%s jdk%-4s %s (fingerprint mismatch or missing)\n' "$c_red" "$c_off" "$ver" "$cac"
  fi
done

head_ "Summary"
printf '  imported %d   skipped %d   failed %d\n' "$OK" "$SKIP" "$FAIL"

cat <<EOF

Notes
-----
Backups are alongside each cacerts as *.$STAMP.bak (or in --backup-dir).
Roll one back with:
    cp -p /usr/lib/jvm/<jdk>/lib/security/cacerts.$STAMP.bak \\
          /usr/lib/jvm/<jdk>/lib/security/cacerts

A running JVM reads cacerts at startup, so applications must be restarted
before they trust the new CA.

If an application sets -Djavax.net.ssl.trustStore it is NOT using cacerts at
all, and this script has not affected it. Check with:
    ps -ef | grep -o 'trustStore=[^ ]*' | sort -u
EOF

[ "$FAIL" -eq 0 ] || exit 1
exit 0
```

### `templates/01-metallb.yaml`

```yaml
# =============================================================================
# 01 - MetalLB address pool and L2 advertisement
# =============================================================================
# Each cluster has its own pool from its own datacenter's subnet. When a
# cluster moves datacenter the pool changes with it - which is precisely why
# no VIP appears in any application hostname.
#
# autoAssign: false means only Services naming this pool by annotation get an
# address, so a stray LoadBalancer Service cannot consume an ingress VIP.
#
# Do NOT set metallb.io/allow-shared-ip on the gateway Services. Sharing an
# address requires non-overlapping ports, and both gateways want 80/443.
# =============================================================================
apiVersion: metallb.io/v1beta1
kind: IPAddressPool
metadata:
  name: mesh-ingress-pool
  namespace: metallb-system
spec:
  addresses:
    - __METALLB_POOL__
  autoAssign: false
  avoidBuggyIPs: true
---
# L2 mode: one node answers ARP for each VIP. No network-team configuration,
# but that node's NIC is the throughput ceiling. For 10k TPS prefer BGP so
# several nodes announce the VIP and the router does ECMP.
apiVersion: metallb.io/v1beta1
kind: L2Advertisement
metadata:
  name: mesh-ingress-l2
  namespace: metallb-system
spec:
  ipAddressPools:
    - mesh-ingress-pool
  interfaces:
    - __NODE_NIC__
```

### `templates/02-istio-cni.yaml`

```yaml
# =============================================================================
# 02 - IstioCNI : one per cluster
# =============================================================================
# Required on OpenShift because SCC does not grant NET_ADMIN / NET_RAW to
# workload init containers, so traffic redirection cannot use istio-init.
#
# One per cluster. With one mesh per cluster that is also one per mesh, so the
# "never create a second one" caveat from the shared-cluster design no longer
# has a way to go wrong.
#
# VERSION is a closed enum. Read the allowed values before setting it:
#   oc get crd istios.sailoperator.io -o jsonpath=\
#   '{.spec.versions[0].schema.openAPIV3Schema.properties.spec.properties.version.enum}'
# Upgrade CNI first, control plane second.
# =============================================================================
apiVersion: sailoperator.io/v1
kind: IstioCNI
metadata:
  name: default
spec:
  version: __ISTIO_VERSION__
  namespace: istio-cni
```

### `templates/03-istio.yaml`

```yaml
# =============================================================================
# 03 - The control plane, and its revision tag
# =============================================================================
# ONE Istio CR per cluster. The cluster is the environment, so there is nothing
# for a second control plane to separate.
#
# This replaces the earlier three-control-planes-in-one-cluster design. That
# design existed to stop three environments interfering while sharing a
# cluster. With one environment per cluster that problem does not arise, and
# with it go discoverySelectors, the istio-discovery label, and every guardrail
# keyed on it.
#
# No discoverySelectors here deliberately. With one mesh per cluster you want
# istiod watching every application namespace anyway. Proxy memory is
# controlled by the per-namespace Sidecar resource (see 11-app-examples), which
# stays mandatory at this scale.
# =============================================================================
apiVersion: sailoperator.io/v1
kind: Istio
metadata:
  name: default
spec:
  version: __ISTIO_VERSION__
  namespace: istio-system
  updateStrategy:
    # RevisionBased keeps the old revision running alongside the new one, which
    # is what makes the tag below useful and rollback cheap. InPlace has one
    # istiod that upgrades itself - nothing to point a tag at, nothing to roll
    # back to.
    type: RevisionBased
    inactiveRevisionDeletionGracePeriodSeconds: 2592000   # 30d
  values:
    meshConfig:
      accessLogFile: /dev/stdout
      accessLogEncoding: JSON
      # Fail closed on egress: only known Service / ServiceEntry hosts reachable.
      outboundTrafficPolicy:
        mode: REGISTRY_ONLY
      defaultConfig:
        holdApplicationUntilProxyStarts: true
        # Must be SHORTER than the pod terminationGracePeriodSeconds (90s in
        # 05-gateway-workloads), or the kubelet kills the proxy mid-drain.
        terminationDrainDuration: 60s
        # Instana owns application metrics, so the proxy does not need full
        # histogram output. Cuts Envoy memory across thousands of pods.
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
        # Each gateway receives config only for the services routed through it.
        # At 1000 apps this is the difference between a ~400MB gateway proxy
        # and a ~40MB one.
        PILOT_FILTER_GATEWAY_CLUSTER_CONFIG: "true"
    global:
      proxy:
        resources:
          requests: { cpu: 50m, memory: 128Mi }
          limits:   { cpu: "2", memory: 1Gi }
      logAsJson: true
---
# =============================================================================
# The revision tag
# =============================================================================
# A stable alias for whichever revision is current. Namespaces label
# istio.io/rev=stable and never change again; upgrades move this one object.
#
# Named "stable" in every cluster, not after the environment. The cluster
# already IS the environment - repeating it in the tag name would buy nothing
# and force three manifest variants where one does.
#
# A tag separates UPGRADE TRACKS, not environments. The only time a second tag
# exists here is during a canary upgrade:
#
#   1. bump spec.version above  -> operator creates a new revision
#   2. create tag "canary" targeting this Istio CR's new revision
#   3. relabel a few namespaces istio.io/rev=canary, restart, watch
#   4. move "stable" to the new revision, restart the rest in waves
#   5. delete "canary"
#
# Moving a tag restarts nothing. Workloads keep their current proxy until the
# deployment restarts, so the rollout pace is yours. The upgrade is finished
# when the last workload has restarted, not when the tag moved.
# =============================================================================
apiVersion: sailoperator.io/v1
kind: IstioRevisionTag
metadata:
  name: stable
spec:
  targetRef:
    kind: Istio
    name: default
# After applying, confirm the tag resolves:
#   oc get istiorevisiontag stable -o jsonpath='{.status.istiodRef.name}{"\n"}'
# A tag pointing at a deleted revision leaves namespaces with no control plane.
```

### `templates/05-gateway-workloads.yaml`

```yaml
# =============================================================================
# 05 - Gateway workloads
# =============================================================================
# The Sail Operator does not create gateway pods. You own the Deployments and
# Services, which is what you want: the exposure model depends on each gateway
# having its own ServiceAccount, and therefore its own SPIFFE identity.
#
#   cluster.local/ns/istio-ingress/sa/gw-internal
#   cluster.local/ns/istio-ingress/sa/gw-external
#
# Those two strings are what 07-security enforces on. Share one ServiceAccount
# between the gateways and nothing downstream can tell the two paths apart.
#
# The block between EXTERNAL-BEGIN and EXTERNAL-END is stripped when
# HAS_EXTERNAL=false (the prod3 cluster). Not scaled to zero, not a Gateway CR
# with no hosts - the component does not exist. An exposure mistake there has
# nothing to land on.
#
# TUNING - starting points, confirm with scripts/loadtest-gateway.sh:
#   - Envoy is CPU-bound. A tight limit shows up as p99 latency, not as
#     throttling you would notice on a dashboard.
#   - The replica FLOOR matters more than the HPA. An HPA only reacts after a
#     spike has landed; the floor absorbs the first minute.
#   - Scale-up is aggressive, scale-down deliberately slow, so the fleet does
#     not shrink between bursts of a batch window.
# =============================================================================
apiVersion: v1
kind: ServiceAccount
metadata:
  name: gw-internal
  namespace: istio-ingress
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: istio-gw-internal
  namespace: istio-ingress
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
          image: auto                   # replaced by the injector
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
                # the proxy begins draining.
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
  namespace: istio-ingress
  annotations:
    # Both are required. The pool has autoAssign: false, so without
    # address-pool no address is assigned at all; without loadBalancerIPs a
    # Service recreation can draw a different address from the pool.
    #
    # Note the inconsistent casing: address-pool is hyphenated and singular,
    # loadBalancerIPs is camelCase and plural. A typo in either makes MetalLB
    # ignore the request and fall back to auto-assignment.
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
  namespace: istio-ingress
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
  namespace: istio-ingress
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
  namespace: istio-ingress
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: istio-gw-external
  namespace: istio-ingress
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
  namespace: istio-ingress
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
  namespace: istio-ingress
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
  namespace: istio-ingress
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

### `templates/06-gateways.yaml`

```yaml
# =============================================================================
# 06 - Gateway CRs. Create once, then freeze.
# =============================================================================
# internal-tls : two TLS servers on one listener, selected by SNI
#                  https-apps -> *.__MESH_DOMAIN__   (this cluster's domain)
#                  https-pub  -> *.__PUBLIC_DOMAIN__ (exposed apps, from intranet)
# external-tls : one TLS server, *.__PUBLIC_DOMAIN__
#
# Both the external Gateway CR and the https-pub server are stripped when
# HAS_EXTERNAL=false. The prod3 cluster ends with ONE TLS server on 443.
#
# -----------------------------------------------------------------------------
# PORT NAMES ARE LOAD-BEARING
# -----------------------------------------------------------------------------
# https-apps and https-pub are two TLS servers on ONE listener. Istio keys the
# route configuration partly on the server's port name. Name both "https" and
# the route configs collide on merge: one domain silently stops resolving while
# both objects keep reporting healthy. That is the classic SSL 404.
#
# -----------------------------------------------------------------------------
# WHY gw-internal CARRIES THE PUBLIC CERTIFICATE
# -----------------------------------------------------------------------------
# An intranet user browsing to app-x-__ENV_NAME__.__PUBLIC_DOMAIN__ resolves it
# to the INTERNAL VIP, because internal DNS points every name at the internal
# address. That request terminates on gw-internal. Omit the https-pub server
# and every exposed application works perfectly from the internet and 404s from
# inside the company - a direction nobody tests.
#
# -----------------------------------------------------------------------------
# WHY A WRONG-CLUSTER HOSTNAME CANNOT LEAK
# -----------------------------------------------------------------------------
# A DNS wildcard matches exactly one label, so *.__MESH_DOMAIN__ cannot match
# another cluster's mesh hostname. The hosts: field is an authorization filter
# on which VirtualServices may bind, so a VirtualService carrying another
# cluster's hostname programs ZERO routes here. No admission rule needed - this
# is why the cross-environment Kyverno rules were dropped.
# =============================================================================
apiVersion: networking.istio.io/v1
kind: Gateway
metadata:
  name: internal-tls
  namespace: istio-ingress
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
        - "*.__MESH_DOMAIN__"
# PUBSERVER-BEGIN
    - port: { number: 443, name: https-pub, protocol: HTTPS }
      tls:
        mode: SIMPLE
        credentialName: wildcard-pub-cert
        minProtocolVersion: TLSV1_2
      hosts:
        - "*.__PUBLIC_DOMAIN__"
# PUBSERVER-END
    - port: { number: 80, name: http-int-redirect, protocol: HTTP }
      tls:
        httpsRedirect: true
      hosts:
        - "*.__MESH_DOMAIN__"
# PUBHOST-BEGIN
        - "*.__PUBLIC_DOMAIN__"
# PUBHOST-END
# EXTERNAL-BEGIN
---
apiVersion: networking.istio.io/v1
kind: Gateway
metadata:
  name: external-tls
  namespace: istio-ingress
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
        - "*.__PUBLIC_DOMAIN__"
    - port: { number: 80, name: http-ext-redirect, protocol: HTTP }
      tls:
        httpsRedirect: true
      hosts:
        - "*.__PUBLIC_DOMAIN__"
# EXTERNAL-END
```

### `templates/07-security.yaml`

```yaml
# =============================================================================
# 07 - mTLS and exposure enforcement
# =============================================================================
# Routing alone fails open: one wrong line in a VirtualService and an app is
# reachable from a gateway it should not be. An AuthorizationPolicy keyed on
# the gateway's SPIFFE identity makes exposure require TWO independent mistakes.
#
#   cluster.local/ns/istio-ingress/sa/gw-internal
#   cluster.local/ns/istio-ingress/sa/gw-external     (not present in prod3)
#
# NOTE ON THE NAMESPACE: these strings changed when the control planes
# collapsed to one per cluster. They used to read istio-ingress-prod1. An ALLOW
# policy whose principals match NOTHING denies EVERYTHING, so the policy and
# the namespace must change together - a stale principal looks like a total
# outage, not a config error.
#
# Cross-cluster reach needs no policy at all: each cluster has its own root CA,
# so a prod1 workload and a prod2 workload cannot establish mTLS with each
# other. Traffic between environments must traverse an ingress gateway, where
# it is visible, and cannot be opened up by editing a policy.
# =============================================================================
apiVersion: security.istio.io/v1
kind: PeerAuthentication
metadata:
  name: default
  namespace: istio-system          # the mesh root namespace
spec:
  mtls:
    mode: STRICT
---
# --- Example: internal-only application --------------------------------------
# An ALLOW policy with no selector covers every workload in the namespace and
# IMPLICITLY DENIES everything not listed - including this cluster's own
# gw-external, which gets 403 at the pod even if a route somehow exists.
#
# This requires mTLS. Without it source.principal is empty, nothing matches,
# and the policy denies everything.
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
              - "cluster.local/ns/istio-ingress/sa/gw-internal"
    - from:
        - source:
            namespaces: ["app-a", "shared-services"]
# EXTERNAL-BEGIN
---
# --- Example: externally exposed application ---------------------------------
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
              - "cluster.local/ns/istio-ingress/sa/gw-internal"
              - "cluster.local/ns/istio-ingress/sa/gw-external"
    - from:
        - source:
            namespaces: ["app-x", "shared-services"]
# EXTERNAL-END
```

### `templates/08-telemetry.yaml`

```yaml
# =============================================================================
# 08 - Access logging: errors only
# =============================================================================
# At 10,000 TPS, logging every request is the largest single log source in the
# cluster and buys little - Instana already has the traces.
#
# One resource in the mesh root namespace covers every gateway and sidecar.
# Previously this needed one per control plane; now it is one per cluster.
#
# PREFER >= 400 OVER >= 500. The 404 triage workflow depends on access logs:
# response_flags NR (no route) appears on a 404, which a >= 500 filter hides.
# That is the single most useful line when a VirtualService is misconfigured.
#
# Trade-off: successful calls no longer appear, so volume and latency come from
# metrics. Already true here - Instana owns application metrics, the gateway
# PodMonitor owns Envoy's.
# =============================================================================
apiVersion: telemetry.istio.io/v1
kind: Telemetry
metadata:
  name: errors-only
  namespace: istio-system
spec:
  accessLogging:
    - providers:
        - name: envoy
      filter:
        expression: "response.code >= 400"
---
# -----------------------------------------------------------------------------
# Restore full logging for ONE workload during an investigation. Narrower scope
# wins, so this overrides the mesh-wide filter without editing it. Delete it
# afterwards.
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

### `templates/09-monitoring.yaml`

```yaml
# =============================================================================
# 09 - Control-plane and gateway monitoring
# =============================================================================
# Instana covers application metrics and traces. It does not expose istiod's
# xDS and config-conflict counters - the signals that reveal a silently broken
# route table. Scrape those and nothing else.
#
# mesh_env is now a per-cluster constant rather than a per-control-plane label.
# Keep it: if you federate the three clusters into one Prometheus or alerting
# view, it is what tells you which cluster fired.
#
# Prerequisite - user-workload monitoring enabled:
#   oc -n openshift-monitoring patch cm cluster-monitoring-config --type merge \
#     -p '{"data":{"config.yaml":"enableUserWorkload: true\n"}}'
# =============================================================================
apiVersion: monitoring.coreos.com/v1
kind: ServiceMonitor
metadata:
  name: istiod
  namespace: istio-system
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
          replacement: __ENV_NAME__
---
apiVersion: monitoring.coreos.com/v1
kind: PodMonitor
metadata:
  name: istio-gateways
  namespace: istio-ingress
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
          replacement: __ENV_NAME__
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
        # The highest-value alert here. A rejected push means every gateway in
        # this cluster is serving a STALE route table, which presents to teams
        # as intermittent 404s on apps that worked yesterday.
        - alert: IstioConfigRejected
          expr: increase(pilot_total_xds_rejects[10m]) > 0
          for: 5m
          labels: { severity: critical, mesh_env: __ENV_NAME__ }
          annotations:
            summary: "__ENV_NAME__: istiod rejected an xDS push - proxies on STALE config"
            description: "Run: istioctl analyze -A"

        - alert: IstioDuplicateVirtualServiceDomain
          expr: pilot_vservice_dup_domain > 0
          for: 5m
          labels: { severity: critical, mesh_env: __ENV_NAME__ }
          annotations:
            summary: "__ENV_NAME__: duplicate VirtualService host - one app's routes are dropped"

        - alert: IstioControlPlaneDown
          expr: count(up{job=~".*istiod.*"} == 1) < 1
          for: 5m
          labels: { severity: critical, mesh_env: __ENV_NAME__ }
          annotations:
            summary: "__ENV_NAME__: no istiod reachable - config frozen for this cluster"

        - alert: IstioProxyConvergenceSlow
          expr: histogram_quantile(0.99, sum by (le) (rate(pilot_proxy_convergence_time_bucket[5m]))) > 10
          for: 10m
          labels: { severity: warning, mesh_env: __ENV_NAME__ }
          annotations:
            summary: "__ENV_NAME__: p99 proxy convergence over 10s"

        - alert: IstioGatewayCertExpiringSoon
          expr: min(envoy_server_days_until_first_cert_expiring) < 21
          labels: { severity: warning, mesh_env: __ENV_NAME__ }
          annotations:
            summary: "__ENV_NAME__: gateway certificate expires in under 21 days"

    - name: gateway.rules
      rules:
        # At a 50% HPA target, sustained time near the 4-core limit means the
        # replica floor is too low for the start of a peak.
        - alert: GatewayHighCPU
          expr: |
            sum by (pod) (
              rate(container_cpu_usage_seconds_total{namespace="istio-ingress"}[5m])
            ) > 3.2
          for: 10m
          labels: { severity: warning, mesh_env: __ENV_NAME__ }
          annotations:
            summary: "__ENV_NAME__: gateway {{ $labels.pod }} near its CPU limit"

        - alert: GatewayAtMaxReplicas
          expr: |
            kube_horizontalpodautoscaler_status_current_replicas{namespace="istio-ingress"}
            >= kube_horizontalpodautoscaler_spec_max_replicas{namespace="istio-ingress"}
          for: 10m
          labels: { severity: critical, mesh_env: __ENV_NAME__ }
          annotations:
            summary: "__ENV_NAME__: gateway HPA pinned at max - no headroom left"

        # Detecting the anomaly is worth more than any mitigation configurable
        # in Envoy. F5 SNAT means per-IP rate limiting at the gateway is
        # useless; see the DDoS note in the design summary.
        - alert: GatewayConnectionSurge
          expr: |
            sum(rate(envoy_http_downstream_cx_total[5m]))
            > 3 * sum(rate(envoy_http_downstream_cx_total[1h] offset 1h))
          for: 5m
          labels: { severity: warning, mesh_env: __ENV_NAME__ }
          annotations:
            summary: "__ENV_NAME__: connection rate 3x the trailing hour"
```

### `templates/10-kyverno.yaml`

```yaml
# =============================================================================
# 10 - Kyverno guardrails (reduced set)
# =============================================================================
# Five rules, down from nine. The four that went were all keyed on the
# istio-discovery label, which no longer exists:
#
#   gateway-ref-must-match-namespace-environment  - a wrong-cluster gateway
#       reference programs nothing anyway; there is only one gateway namespace
#   mesh-host-must-match-namespace-environment    - the Gateway hosts: filter
#       already rejects another cluster's hostname
#   prod3-has-no-external-gateway                 - in its own cluster there IS
#       no external gateway; absence replaces policy
#   namespace-labels-are-platform-owned (rev part) - one label now, and it is
#       set at namespace creation
#
# What remains is everything that is about EXPOSURE, which is still a
# within-cluster concern.
#
# Start with validationFailureAction: Audit, review for a week, then Enforce.
# Going straight to Enforce on a populated cluster blocks legitimate updates to
# objects that predate the policy.
# =============================================================================
apiVersion: kyverno.io/v1
kind: ClusterPolicy
metadata:
  name: istio-virtualservice-defaults
  annotations:
    policies.kyverno.io/description: >-
      Istio has no mesh-wide default request timeout, and with the OpenShift
      router out of the path there is no HAProxy annotation to carry one
      either. This guarantees every gateway-bound route has a ceiling even when
      the author forgot one.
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
    # A VirtualService claiming *.__PUBLIC_DOMAIN__ would capture every exposed
    # application in this cluster - and, because conflicts resolve by creation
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

    - name: mesh-domain-is-internal-only
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      preconditions:
        any:
          - key: "{{ request.object.spec.gateways[?contains(@, 'external-tls')] | length(@) }}"
            operator: GreaterThan
            value: 0
      validate:
        message: "Hosts under __MESH_DOMAIN__ must not bind to external-tls."
        deny:
          conditions:
            any:
              - key: "{{ request.object.spec.hosts[?ends_with(@, '__MESH_DOMAIN__')] | length(@) }}"
                operator: GreaterThan
                value: 0

    - name: public-name-requires-env-suffix-and-approval
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      preconditions:
        any:
          - key: "{{ request.object.spec.hosts[?ends_with(@, '.__PUBLIC_DOMAIN__') && !ends_with(@, '__MESH_DOMAIN__')] | length(@) }}"
            operator: GreaterThan
            value: 0
      validate:
        message: >-
          A public hostname must be <app>-__ENV_NAME__.__PUBLIC_DOMAIN__ and
          requires the namespace label exposure=external, set by the platform team.
        deny:
          conditions:
            any:
              - key: "{{ request.namespace.metadata.labels.exposure || 'internal' }}"
                operator: NotEquals
                value: external
              - key: "{{ request.object.spec.hosts[?ends_with(@, '.__PUBLIC_DOMAIN__') && !ends_with(@, '__MESH_DOMAIN__') && !ends_with(@, '-__ENV_NAME__.__PUBLIC_DOMAIN__')] | length(@) }}"
                operator: GreaterThan
                value: 0

    # Prevents the "works outside, 404 inside" failure: internal DNS points
    # every name at the internal VIP, so an app bound only to external-tls is
    # unreachable from the intranet.
    - name: internal-binding-is-mandatory
      match:
        any:
          - resources:
              kinds: ["networking.istio.io/v1/VirtualService"]
      validate:
        message: "Every VirtualService must bind to istio-ingress/internal-tls."
        deny:
          conditions:
            all:
              - key: "{{ request.object.spec.gateways[?contains(@, 'internal-tls')] | length(@) }}"
                operator: Equals
                value: 0
              - key: "{{ request.object.spec.gateways || `[]` | length(@) }}"
                operator: GreaterThan
                value: 0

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

    # The exposure label is what the public-name rule keys on. If teams can set
    # it themselves, that rule is decorative.
    - name: exposure-label-is-platform-owned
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
        message: "The exposure label is platform-managed."
        deny:
          conditions:
            any:
              - key: "{{ request.object.metadata.labels.exposure || '' }}"
                operator: NotEquals
                value: "{{ request.oldObject.metadata.labels.exposure || '' }}"
```

### `templates/11-app-examples.yaml`

```yaml
# =============================================================================
# 11 - Application onboarding: the only artifacts a team creates
# =============================================================================
# Namespace preparation is now ONE label:
#
#   oc create ns app-a
#   oc label ns app-a istio.io/rev=stable
#   oc label ns app-a exposure=internal      # platform-set; prod1/prod2 only
#
# The istio-discovery label is gone, and with it the failure mode where a
# namespace was watched by one control plane and injected by another.
#
# -----------------------------------------------------------------------------
# THE TIMEOUT MODEL, with the OpenShift router out of the path
# -----------------------------------------------------------------------------
# No HAProxy hop, so haproxy.router.openshift.io/timeout no longer exists as a
# control. Two timeouts apply and the shorter wins:
#
#   1. F5 virtual server idle / receive timeout    - the outer ceiling
#   2. Envoy per-route `timeout` in VirtualService  - the real control
#
# Istio has NO mesh-wide default request timeout, and a Gateway has no timeout
# field. A route omitting `timeout` gets none at all. So 120s cannot live on a
# shared object - it must be on every route. Two mechanisms, used together:
#   a) this template always emits it   (visible to the author)
#   b) the Kyverno mutate rule injects it when missing (true even for
#      hand-written objects)
#
# Set the F5 ceiling ABOVE the longest Envoy timeout you allow, or F5 cuts
# first and neither the Envoy timeout nor any retry behind it runs.
# =============================================================================

# --- Internal-only application (the majority of the estate) ------------------
apiVersion: networking.istio.io/v1
kind: VirtualService
metadata:
  name: app-a
  namespace: app-a
spec:
  hosts:
    - app-a.__MESH_DOMAIN__
  gateways:
    - istio-ingress/internal-tls
  http:
    - route:
        - destination:
            host: app-a.app-a.svc.cluster.local
            port: { number: 8080 }
      timeout: 120s                     # the default, stated explicitly
      retries:
        attempts: 3
        perTryTimeout: 10s
        retryOn: gateway-error,connect-failure,refused-stream
---
# --- Longer timeout for ONE endpoint -----------------------------------------
# Matches are evaluated IN ORDER: the specific prefix first, catch-all last.
# Reverse them and every request on this host gets 300s.
#
# With the router gone this needs no second Route object - the whole exception
# lives in one VirtualService. Check only that the F5 virtual server for this
# hostname allows at least 300s.
apiVersion: networking.istio.io/v1
kind: VirtualService
metadata:
  name: app-slow
  namespace: app-slow
spec:
  hosts:
    - app-slow.__MESH_DOMAIN__
  gateways:
    - istio-ingress/internal-tls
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
        attempts: 0                     # never retry a five-minute call
    - route:                            # catch-all keeps the rest at 120s
        - destination:
            host: app-slow.app-slow.svc.cluster.local
            port: { number: 8080 }
      timeout: 120s
# EXTERNAL-BEGIN
---
# --- Externally exposed application (prod1 / prod2 clusters only) ------------
# Two hostnames, both bound to internal-tls; only the public one reaches
# external-tls. external-tls serves only *.__PUBLIC_DOMAIN__, so the mesh
# hostname simply does not bind there. That asymmetry is the design working.
#
# The -__ENV_NAME__ suffix is MANDATORY: prod1 and prod2 both authorize
# *.__PUBLIC_DOMAIN__ on their gateways, so without it they would compete for
# one hostname and external DNS could point at only one.
apiVersion: networking.istio.io/v1
kind: VirtualService
metadata:
  name: app-x
  namespace: app-x
spec:
  hosts:
    - app-x.__MESH_DOMAIN__                      # internal name, retained
    - app-x-__ENV_NAME__.__PUBLIC_DOMAIN__       # public name
  gateways:
    - istio-ingress/internal-tls                 # MANDATORY - serves both
    - istio-ingress/external-tls                 # serves only the public one
  http:
    - match:                                     # internet: smaller surface
        - gateways: ["istio-ingress/external-tls"]
          uri:
            prefix: /api/public
      route:
        - destination:
            host: app-x.app-x.svc.cluster.local
            port: { number: 8080 }
      timeout: 60s
    - match:                                     # intranet: full surface
        - gateways: ["istio-ingress/internal-tls"]
      route:
        - destination:
            host: app-x.app-x.svc.cluster.local
            port: { number: 8080 }
      timeout: 120s
# EXTERNAL-END
---
# --- Sidecar scoping: mandatory at this scale --------------------------------
# This is now the ONLY mechanism bounding proxy config size. discoverySelectors
# is gone, so without a Sidecar every proxy receives config for every service
# in the cluster. At 1000 apps that is a large, avoidable memory cost.
apiVersion: networking.istio.io/v1
kind: Sidecar
metadata:
  name: default
  namespace: app-a
spec:
  egress:
    - hosts:
        - "./*"                 # own namespace
        - "istio-system/*"      # control plane
        - "shared-services/*"   # declare each dependency explicitly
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
