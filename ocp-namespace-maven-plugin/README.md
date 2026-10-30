# ocp-namespace-maven-plugin

Java port of [`k8s/openshift-namespace-provisioning.md`](../k8s/openshift-namespace-provisioning.md). The three
goals cover every step of `create-namespace.sh`, `add-jenkins-credential.sh` and the Jenkinsfile stages, but
talk to the API server through the fabric8 Kubernetes client, so the runner needs only a JDK and Maven: no `oc`,
`curl`, `jq` or `bash`.

| Goal | Replaces | What it does |
| --- | --- | --- |
| `provision` | Validate inputs, Login (permission checks), `create-namespace.sh`, step 7 | Namespace + display name, Istio labels, pull secret, `deployer` SA, pull-secret links (`deployer` and `default`), namespaced `cluster-admin` RoleBinding, long-lived token secret (waits for the token), optional Jenkins credential |
| `verify` | Verify stage | Labels, pull-secret link, RoleBinding target, populated token, deployer SA can create Deployments |
| `jenkins-credential` | `add-jenkins-credential.sh` | Reads `<sa>-token`, creates or updates the Jenkins **Secret text** credential `<namespace>-token` (CSRF crumb, folder stores) |

All steps are idempotent; re-running converges an existing namespace.

## Build

```bash
cd ocp-namespace-maven-plugin
mvn install            # installs com.example:ocp-namespace-maven-plugin:1.0-SNAPSHOT into ~/.m2 (deploy it to Artifactory for Jenkins)
```

## Run

```bash
P=com.example:ocp-namespace-maven-plugin:1.0-SNAPSHOT

# Developer already logged in (kubeconfig context is used)
REGISTRY_PASSWORD='<artifactory-api-key>' \
mvn $P:provision -Docp.namespace=my-app -Docp.registryServer=artifactory.example.com -Docp.registryUser=svc-pull

# CI: explicit API URL + token (+ CA), Istio revision, Jenkins credential in a folder store
OCP_TOKEN='<provisioner-sa-token>' REGISTRY_PASSWORD='...' JENKINS_USER=ci-bot JENKINS_API_TOKEN='...' \
mvn $P:provision \
    -Docp.apiUrl=https://api.cluster.example.com:6443 -Docp.caCertFile=ca.crt \
    -Docp.namespace=my-app -Docp.displayName="My App" \
    -Docp.istioMode=revision -Docp.istioRev=prod-stable \
    -Docp.registryServer=artifactory.example.com -Docp.registryUser=svc-pull \
    -Docp.jenkins.url=https://jenkins.example.com -Docp.jenkins.folder=platform/ocp

mvn $P:verify -Docp.namespace=my-app
mvn $P:jenkins-credential -Docp.namespace=my-app -Docp.jenkins.url=https://jenkins.example.com
mvn $P:provision -Docp.namespace=my-app -Docp.dryRun=true        # validation + permission check only
mvn $P:help -Ddetail=true                                        # every parameter
```

Secrets are deliberately readable from environment variables so they never appear on the command line:
`OCP_TOKEN`, `REGISTRY_PASSWORD`, `JENKINS_URL`, `JENKINS_USER`, `JENKINS_API_TOKEN`, `JENKINS_CRED_ID`,
`JENKINS_FOLDER`, `JENKINS_CA_CERT`. A `-Docp.*` property wins over the environment.

## Parameters

| Property | Default | Notes |
| --- | --- | --- |
| `ocp.namespace` | required | DNS-1123 label; `default`, `openshift`, `kube-*`, `openshift-*` are refused |
| `ocp.apiUrl` | kubeconfig | With it, `ocp.token`/`OCP_TOKEN` and optional `ocp.caCertFile` are used; `ocp.skipTlsVerify=true` for lab clusters |
| `ocp.displayName` | namespace | `openshift.io/display-name` annotation |
| `ocp.istioMode` | `sidecar` | `sidecar` -> `istio-injection=enabled`, `revision` -> `istio.io/rev=<ocp.istioRev>`, `ambient` -> `istio.io/dataplane-mode=ambient`. The other two labels are removed; `istio-discovery=enabled` is always set |
| `ocp.registryServer`, `ocp.registryUser`, `ocp.registryPassword`, `ocp.registryEmail` | email `noreply@example.com` | Pull secret contents (`kubernetes.io/dockerconfigjson`) |
| `ocp.serviceAccount` | `deployer` | Token secret is `<sa>-token`, RoleBinding is `<sa>-cluster-admin` |
| `ocp.pullSecret` | `registry-pull-secret` | |
| `ocp.tokenWaitSeconds` | `20` | Wait for the token controller |
| `ocp.dryRun` | `false` | Validate + permission preflight only |
| `ocp.skipPermissionCheck` | `false` | Skip the `SelfSubjectAccessReview` preflight |
| `ocp.jenkins.url`, `.user`, `.apiToken`, `.credentialId`, `.folder`, `.caCertFile` | credentialId `<namespace>-token` | Step 7 runs only when url, user and apiToken are all present |

## Permissions

Identical to the `namespace-provisioner` ClusterRole in the guide, plus `create selfsubjectaccessreviews`
(granted to every authenticated user by default). The `verify` goal additionally tries a `SubjectAccessReview`
for the deployer SA; if the caller may not create those it logs a warning instead of failing.

## Jenkins stage

```groovy
stage('Provision namespace') {
  steps {
    withCredentials([
      string(credentialsId: 'ocp-provisioner-token', variable: 'OCP_TOKEN'),
      file(credentialsId: 'ocp-api-ca', variable: 'OCP_CA'),
      usernamePassword(credentialsId: 'artifactory-pull', usernameVariable: 'REGISTRY_USER', passwordVariable: 'REGISTRY_PASSWORD'),
      usernamePassword(credentialsId: 'jenkins-api', usernameVariable: 'JENKINS_USER', passwordVariable: 'JENKINS_API_TOKEN')
    ]) {
      sh '''
        mvn -B com.example:ocp-namespace-maven-plugin:1.0-SNAPSHOT:provision \
          -Docp.apiUrl="${OCP_API_URL}" -Docp.caCertFile="${OCP_CA}" \
          -Docp.namespace="${NAMESPACE}" -Docp.displayName="${DISPLAY_NAME:-${NAMESPACE}}" \
          -Docp.istioMode="${ISTIO_MODE}" -Docp.istioRev="${ISTIO_REV}" \
          -Docp.serviceAccount="${SA_NAME}" -Docp.pullSecret="${PULL_SECRET}" \
          -Docp.registryServer="${REGISTRY_SERVER}" -Docp.registryUser="${REGISTRY_USER}" \
          -Docp.jenkins.folder="${JENKINS_FOLDER}" -Docp.dryRun="${DRY_RUN}"
        mvn -B com.example:ocp-namespace-maven-plugin:1.0-SNAPSHOT:verify \
          -Docp.apiUrl="${OCP_API_URL}" -Docp.caCertFile="${OCP_CA}" -Docp.namespace="${NAMESPACE}"
      '''
    }
  }
}
```

`JENKINS_URL` is set by Jenkins itself, so with `jenkins-api` bound the credential step runs automatically.
Since the plugin does not need `oc`, the agent image only needs a JDK 17+ and Maven (`maven:3.9-eclipse-temurin-17`).
