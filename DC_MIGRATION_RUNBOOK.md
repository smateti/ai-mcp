# Datacenter migration runbook

Moving one production environment to another datacenter without touching the other two.

---

## The governing idea

**You do not move a cluster. You move a name.**

A cluster is not portable — its nodes, etcd, storage and VIPs all belong to one datacenter. What is portable is the environment's *identity*: its hostname, its certificate subject, its configuration. So the migration is:

1. Build a fresh cluster in the target datacenter
2. Replay the environment onto it from Git
3. Replicate state
4. Repoint the hostname
5. Decommission the source

Steps 1–3 happen with no impact on anything. Step 4 is the only moment that touches users, and it is a DNS or GSLB change measured in seconds.

**This only works because no datacenter appears in any application hostname.** `app-a.apps.prod1.example.com` names the environment. If it were `app-a.apps.prod1.dc1.example.com`, every migration would be a thousand-application rename, and this runbook would be a year-long project instead of a weekend.

Guard that property. It is the single most valuable thing in the whole design.

---

## What is and is not affected

| | prod1 moving | prod2 | prod3 |
|---|---|---|---|
| Cluster | rebuilt in DC2 | untouched | untouched |
| istiod | new instance | untouched | untouched |
| Root CA | new, per cluster | untouched | untouched |
| VIPs | new DC2 addresses | untouched | untouched |
| Hostnames | **unchanged** | unchanged | unchanged |
| Certificates | reissued, same subject | untouched | untouched |

Because each cluster has its own root CA, there is no shared trust to migrate and no cross-cluster mTLS to break. That was true before the move and stays true after.

---

## Phase 0 — Before you schedule anything

Three things gate the migration, and only one of them is Istio.

### 0.1 State replication is the actual project

Istio moves a hostname. It does nothing for a queue manager or a database.

| Component | Question to answer first |
|---|---|
| Db2 | HADR to DC2, or backup/restore with an outage window? What is the replication lag at peak? |
| IBM MQ | Multi-instance queue managers across DCs, or drain-and-cutover? What happens to in-flight messages? |
| PVs | Storage replication available between DCs, or does data move at the application layer? |
| Object storage (IBM COS) | Is the bucket reachable from DC2, or does it need replication configured? |

Scope this before anything else. It determines whether the migration is a cutover (minutes) or a dual-run (weeks), and the answer changes every subsequent phase.

### 0.2 Artifactory reachability

The target cluster must pull images. Confirm, in DC2, before you build:

- Network path from DC2 nodes to Artifactory
- Pull secrets present and valid in the new cluster
- Replication configured if DC2 cannot reach the DC1 instance

This blocks more cluster builds than anything else, and it blocks them late — after the nodes are up and the first workload fails to start.

### 0.3 GSLB

Without it, cutover means waiting out DNS TTL and you cannot fail back quickly.

- F5 GTM wide-IP for `*.apps.prod1.example.com`
- Pool members: DC1 internal VIP and DC2 internal VIP
- Health monitor: **HTTP `GET /healthz/ready` on port 15021**, not a TCP check on 443 — a TCP check passes while Envoy is unready
- Same again for the public name if the environment has an external gateway

If GSLB is not available, set the wildcard TTL to **60s** now, not during the migration window. `validate-mesh.sh --with-dns` warns when it is higher.

### 0.4 Confirm cross-environment traffic

Each cluster has its own root CA, so direct mTLS between environments is impossible — any cross-talk already traverses an ingress gateway over a hostname. During the move that hostname's VIP changes.

```bash
# In the moving cluster: what does it call outside itself?
oc get serviceentry -A
oc get sidecar -A -o json | python3 -c '
import json,sys
for i in json.load(sys.stdin)["items"]:
    for e in i["spec"].get("egress",[]):
        for h in e.get("hosts",[]):
            if not h.startswith("./") and "istio-system" not in h:
                print(i["metadata"]["namespace"], h)
'
```

If anything crosses, it needs GSLB resolution too, and it decides the migration order.

---

## Phase 1 — Build the target cluster

In DC2, with nothing pointed at it yet.

```bash
# New env file: same domain, new VIPs, new pool
cp env/prod1.env env/prod1-dc2.env
# edit VIP_INTERNAL, VIP_EXTERNAL, METALLB_POOL, NODE_NIC for DC2
#   MESH_DOMAIN stays apps.prod1.example.com   <- do not change this

./scripts/render.sh env/prod1-dc2.env

oc --context prod1-dc2 apply -f rendered/prod1-dc2/01-metallb.yaml
oc --context prod1-dc2 apply -f rendered/prod1-dc2/02-istio-cni.yaml
oc --context prod1-dc2 apply -f rendered/prod1-dc2/03-istio.yaml
```

**Certificates.** Issue a *new keypair* for the *same name* in the target cluster. Never copy a private key between datacenters.

```bash
# cert-manager with a Vault issuer per cluster is the clean path.
# The Certificate spec is identical; only the cluster differs.
oc --context prod1-dc2 apply -f certificates/wildcard-apps.yaml
```

Same subject, same SANs, different key. Clients validate the name, not the key, so nothing downstream notices.

```bash
oc --context prod1-dc2 apply -f rendered/prod1-dc2/05-gateway-workloads.yaml
oc --context prod1-dc2 apply -f rendered/prod1-dc2/06-gateways.yaml
oc --context prod1-dc2 apply -f rendered/prod1-dc2/07-security.yaml
oc --context prod1-dc2 apply -f rendered/prod1-dc2/08-telemetry.yaml
oc --context prod1-dc2 apply -f rendered/prod1-dc2/09-monitoring.yaml
oc --context prod1-dc2 apply -f rendered/prod1-dc2/10-kyverno.yaml

./scripts/validate-mesh.sh env/prod1-dc2.env
```

**Checkpoint:** every check passes except DNS, which still points at DC1. That is correct at this stage.

---

## Phase 2 — Replay the workload

From GitOps, not by copying objects out of the running cluster. If the environment cannot be rebuilt from Git, that is the finding — fix it before migrating, because you will need it again.

```bash
# Argo CD / Flux: point the target cluster at the same application set
# Namespaces get ONE label, same as any onboarding:
./scripts/00-bootstrap-namespaces.sh --context prod1-dc2 app-a app-x batch-svc
```

Then verify the route table matches the source cluster:

```bash
for ctx in prod1-dc1 prod1-dc2; do
  POD=$(oc --context $ctx -n istio-ingress get pod -l istio=gw-internal \
          -o jsonpath='{.items[0].metadata.name}')
  echo "== $ctx"
  istioctl --context $ctx -n istio-ingress proxy-config routes "$POD" -o json \
    | python3 -c '
import json,sys
d=json.load(sys.stdin); s=set()
for rc in d:
    for vh in rc.get("virtualHosts",[]) or []:
        for dom in vh.get("domains",[]) or []:
            if "." in dom and "*" not in dom: s.add(dom.split(":")[0])
print(len(s), "hosts")
for h in sorted(s)[:5]: print("  ", h)
'
done
```

Host counts must match. A difference means an application did not replay.

**Test DC2 before any DNS change**, bypassing resolution entirely:

```bash
curl -sk -o /dev/null -w '%{http_code} %{http_version}\n' \
  --resolve app-a.apps.prod1.example.com:443:<DC2_INTERNAL_VIP> \
  https://app-a.apps.prod1.example.com/health
```

Expect `200 2`. This is the full path — TLS, SNI, routing, authz, backend — proven in DC2 while all real traffic is still served by DC1.

---

## Phase 3 — State

Follow whatever Phase 0.1 determined. The generic shape:

1. Establish replication DC1 → DC2, let it catch up, measure the lag
2. Decide the consistency point: can the application tolerate a brief read-only window, or does it need a full stop?
3. Rehearse the failover in a lower environment with production-shaped data
4. Agree the rollback point — the moment after which rolling back means losing writes

This phase is longer than all the others combined. Do not compress it to fit a migration window.

---

## Phase 4 — Cutover

**With GSLB** — the good case:

```
1. Add the DC2 VIP to the wide-IP pool, disabled
2. Enable it, ratio 0% — confirm health monitors pass
3. Shift 10% → watch error rate and p99 for 15 minutes
4. Shift 50% → watch
5. Shift 100%
6. Leave DC1 in the pool, disabled, for the agreed rollback window
```

Watch during each step, in the DC2 cluster:

```bash
oc --context prod1-dc2 -n istio-ingress logs deploy/istio-gw-internal --tail=200 \
  | python3 -c '
import json,sys,collections
c=collections.Counter()
for line in sys.stdin:
    try: d=json.loads(line)
    except Exception: continue
    c[(d.get("response_code"),d.get("response_flags"))]+=1
for k,v in c.most_common(10): print(v,k)
'
```

`NR` means no route — an application did not replay. `UH`/`UF` means no healthy backend — state or a Service is missing. A clean cutover shows neither.

**Without GSLB:**

```
1. Confirm TTL is 60s and has been for longer than the old TTL
2. Repoint *.apps.prod1.example.com to the DC2 internal VIP
3. Repoint each public app record to the DC2 external VIP
4. Wait one TTL, verify from several resolvers
```

No partial shift, no instant rollback. This is why GSLB is Phase 0 work.

---

## Phase 5 — After

```bash
./scripts/validate-mesh.sh env/prod1-dc2.env --with-dns
```

Now the DNS check should pass against the DC2 VIP.

Also confirm the other two environments are genuinely untouched — the whole point of the exercise:

```bash
for e in prod2 prod3; do
  echo "== $e"
  ./scripts/validate-mesh.sh env/$e.env | tail -2
done
```

Then, only after the rollback window closes:

- Remove DC1 from the GSLB pool
- Revoke the DC1 certificate (the DC2 one is a different key for the same name)
- Decommission the DC1 cluster
- Delete `env/prod1-dc2.env` and rename it to `env/prod1.env` — the environment is just prod1 again, now in DC2

That last step matters. Carrying a `-dc2` suffix in file names is how a datacenter creeps back into the naming, and from there into a hostname.

---

## Rollback

| Phase | Rollback |
|---|---|
| 1–2 | Delete the DC2 cluster. Nothing was pointed at it. |
| 4, with GSLB | Shift the pool back to DC1. Seconds. |
| 4, without GSLB | Repoint DNS, wait one TTL. |
| After writes land in DC2 | **No clean rollback** — this is the point of no return agreed in Phase 3. Reverse replication or accept the loss. |

The irreversible moment is a database one, not a mesh one.

---

## What this runbook deliberately does not do

- **Stretch a cluster across datacenters.** etcd does not tolerate the latency, and a partition gives you two half-clusters.
- **Move nodes between datacenters.** Pods reschedule, PVs do not follow, and the cluster is in a mixed state throughout.
- **Migrate one environment out of a shared cluster.** That is a partial cluster migration — far harder than moving a whole one, and it touches the environments that are supposed to be unaffected. Avoiding it is the reason each environment has its own cluster.
