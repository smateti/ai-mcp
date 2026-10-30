package com.example.ocp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fabric8.kubernetes.api.model.LocalObjectReference;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.ServiceAccount;
import io.fabric8.kubernetes.api.model.ServiceAccountBuilder;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReview;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReviewBuilder;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of create-namespace.sh plus the pipeline's "Validate inputs" and "Login" (permission preflight) stages.
 * Every step is idempotent; re-running against an existing namespace only converges it.
 *
 * <pre>
 * mvn com.example:ocp-namespace-maven-plugin:provision \
 *     -Docp.namespace=my-app -Docp.registryServer=artifactory.example.com -Docp.registryUser=svc-pull \
 *     -Docp.apiUrl=https://api.cluster.example.com:6443   # token from env OCP_TOKEN, password from env REGISTRY_PASSWORD
 * </pre>
 */
@Mojo(name = "provision", requiresProject = false, threadSafe = true)
public class ProvisionNamespaceMojo extends AbstractOcpMojo {

    static final String LABEL_INJECTION = "istio-injection";
    static final String LABEL_REV = "istio.io/rev";
    static final String LABEL_AMBIENT = "istio.io/dataplane-mode";
    static final String LABEL_DISCOVERY = "istio-discovery";
    static final String ANNOTATION_DISPLAY_NAME = "openshift.io/display-name";

    /** Project display name (openshift.io/display-name annotation). Defaults to the namespace. */
    @Parameter(property = "ocp.displayName")
    private String displayName;

    /** sidecar (istio-injection=enabled), revision (istio.io/rev=&lt;istioRev&gt;) or ambient (istio.io/dataplane-mode=ambient). */
    @Parameter(property = "ocp.istioMode", defaultValue = "sidecar")
    private String istioMode;

    /** Istio revision; required when istioMode=revision. */
    @Parameter(property = "ocp.istioRev")
    private String istioRev;

    /** Registry host, e.g. artifactory.example.com. */
    @Parameter(property = "ocp.registryServer")
    private String registryServer;

    /** Registry pull user. */
    @Parameter(property = "ocp.registryUser")
    private String registryUser;

    /** Registry password / API key. Falls back to env REGISTRY_PASSWORD. */
    @Parameter(property = "ocp.registryPassword")
    private String registryPassword;

    /** Registry e-mail written into .dockerconfigjson. */
    @Parameter(property = "ocp.registryEmail", defaultValue = "noreply@example.com")
    private String registryEmail;

    /** Validate inputs and check permissions only; make no changes. */
    @Parameter(property = "ocp.dryRun", defaultValue = "false")
    private boolean dryRun;

    /** Seconds to wait for the token controller to populate the SA token secret. */
    @Parameter(property = "ocp.tokenWaitSeconds", defaultValue = "20")
    private int tokenWaitSeconds;

    /** Skip the SelfSubjectAccessReview preflight (for clusters that do not allow it). */
    @Parameter(property = "ocp.skipPermissionCheck", defaultValue = "false")
    private boolean skipPermissionCheck;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        validateInputs();
        try (KubernetesClient client = newClient()) {
            if (!skipPermissionCheck) {
                checkPermissions(client);
            }
            if (dryRun) {
                getLog().info("Dry run: inputs valid and permissions present; no changes made.");
                return;
            }
            createNamespace(client);
            applyIstioLabels(client);
            createPullSecret(client);
            createServiceAccount(client);
            linkPullSecret(client, serviceAccount);
            linkPullSecret(client, "default");
            createRoleBinding(client);
            createTokenSecret(client);
            if (jenkinsConfigured()) {
                registerJenkinsCredential(client);
            } else {
                getLog().info("Jenkins not configured (ocp.jenkins.url/user/apiToken or JENKINS_URL/JENKINS_USER/JENKINS_API_TOKEN); skipping credential step");
            }
            summary(client);
        }
    }

    // ------------------------------------------------------------------ validation + preflight

    private void validateInputs() throws MojoFailureException {
        String problem = NamespaceNames.validate(namespace);
        if (problem != null) {
            throw new MojoFailureException(problem);
        }
        istioMode = istioMode == null ? "sidecar" : istioMode.trim().toLowerCase();
        if (!List.of("sidecar", "revision", "ambient").contains(istioMode)) {
            throw new MojoFailureException("ocp.istioMode must be sidecar, revision or ambient (got '" + istioMode + "')");
        }
        if ("revision".equals(istioMode) && isBlank(istioRev)) {
            throw new MojoFailureException("ocp.istioRev is required when ocp.istioMode=revision");
        }
        registryPassword = firstNonBlank(registryPassword, System.getenv("REGISTRY_PASSWORD"));
        if (!dryRun) {
            if (isBlank(registryServer)) {
                throw new MojoFailureException("ocp.registryServer is required");
            }
            if (isBlank(registryUser)) {
                throw new MojoFailureException("ocp.registryUser is required");
            }
            if (isBlank(registryPassword)) {
                throw new MojoFailureException("ocp.registryPassword (or env REGISTRY_PASSWORD) is required");
            }
        }
        if (isBlank(displayName)) {
            displayName = namespace;
        }
    }

    /** The "oc auth can-i" loop of the Login stage. */
    private void checkPermissions(KubernetesClient client) throws MojoFailureException {
        step("Checking permissions");
        List<String> missing = new ArrayList<>();
        check(client, missing, "create", "", "namespaces", null, null);
        check(client, missing, "patch", "", "namespaces", namespace, null);
        check(client, missing, "create", "", "secrets", null, namespace);
        check(client, missing, "create", "", "serviceaccounts", null, namespace);
        check(client, missing, "patch", "", "serviceaccounts", null, namespace);
        check(client, missing, "create", "rbac.authorization.k8s.io", "rolebindings", null, namespace);
        check(client, missing, "bind", "rbac.authorization.k8s.io", "clusterroles", "cluster-admin", null);
        if (!missing.isEmpty()) {
            throw new MojoFailureException("Missing permissions: " + String.join(", ", missing)
                    + " (see ClusterRole namespace-provisioner in k8s/openshift-namespace-provisioning.md)");
        }
        getLog().info("    all required permissions present");
    }

    private void check(KubernetesClient client, List<String> missing, String verb, String group, String resource,
                       String name, String ns) {
        SelfSubjectAccessReview review = new SelfSubjectAccessReviewBuilder()
                .withNewSpec()
                    .withNewResourceAttributes()
                        .withVerb(verb).withGroup(group).withResource(resource).withName(name).withNamespace(ns)
                    .endResourceAttributes()
                .endSpec()
                .build();
        SelfSubjectAccessReview result = client.authorization().v1().selfSubjectAccessReview().create(review);
        boolean allowed = result.getStatus() != null && Boolean.TRUE.equals(result.getStatus().getAllowed());
        String label = verb + " " + resource + (name != null ? "/" + name : "") + (ns != null ? " in " + ns : "");
        getLog().debug("    can-i " + label + " -> " + allowed);
        if (!allowed) {
            missing.add(label);
        }
    }

    // ------------------------------------------------------------------ steps 1-6

    /** 1. Namespace with display-name annotation (skipped if it exists). */
    private void createNamespace(KubernetesClient client) {
        if (client.namespaces().withName(namespace).get() != null) {
            step("Namespace '" + namespace + "' already exists");
            return;
        }
        step("Creating namespace '" + namespace + "'");
        Namespace ns = new NamespaceBuilder()
                .withNewMetadata()
                    .withName(namespace)
                    .addToAnnotations(ANNOTATION_DISPLAY_NAME, displayName)
                .endMetadata()
                .build();
        client.namespaces().resource(ns).create();
    }

    /** 2. Istio labels: exactly one data-plane label plus istio-discovery=enabled. */
    private void applyIstioLabels(KubernetesClient client) {
        step("Applying Istio labels (" + istioMode + ")");
        Map<String, String> set = new LinkedHashMap<>();
        List<String> remove = new ArrayList<>();
        switch (istioMode) {
            case "ambient" -> {
                set.put(LABEL_AMBIENT, "ambient");
                remove.add(LABEL_INJECTION);
                remove.add(LABEL_REV);
            }
            case "revision" -> {
                set.put(LABEL_REV, istioRev);
                remove.add(LABEL_INJECTION);
                remove.add(LABEL_AMBIENT);
            }
            default -> {
                set.put(LABEL_INJECTION, "enabled");
                remove.add(LABEL_REV);
                remove.add(LABEL_AMBIENT);
            }
        }
        set.put(LABEL_DISCOVERY, "enabled");
        client.namespaces().withName(namespace).edit(ns -> {
            NamespaceBuilder b = new NamespaceBuilder(ns).editMetadata().addToLabels(set).endMetadata();
            for (String key : remove) {
                b.editMetadata().removeFromLabels(key).endMetadata();
            }
            return b.build();
        });
        getLog().info("    labels: " + client.namespaces().withName(namespace).get().getMetadata().getLabels());
    }

    /** 3. docker-registry pull secret (create or update). */
    private void createPullSecret(KubernetesClient client) throws MojoExecutionException {
        step("Creating image pull secret '" + pullSecretName + "'");
        Secret secret = new SecretBuilder()
                .withNewMetadata().withName(pullSecretName).withNamespace(namespace).endMetadata()
                .withType("kubernetes.io/dockerconfigjson")
                .addToData(".dockerconfigjson", dockerConfigJson())
                .build();
        client.secrets().inNamespace(namespace).resource(secret).createOr(NonDeletingOperation::update);
    }

    private String dockerConfigJson() throws MojoExecutionException {
        try {
            ObjectMapper mapper = new ObjectMapper();
            ObjectNode entry = mapper.createObjectNode();
            entry.put("username", registryUser);
            entry.put("password", registryPassword);
            entry.put("email", registryEmail);
            entry.put("auth", Base64.getEncoder().encodeToString(
                    (registryUser + ":" + registryPassword).getBytes(StandardCharsets.UTF_8)));
            ObjectNode root = mapper.createObjectNode();
            root.putObject("auths").set(registryServer, entry);
            return Base64.getEncoder().encodeToString(mapper.writeValueAsBytes(root));
        } catch (Exception e) {
            throw new MojoExecutionException("Cannot build .dockerconfigjson: " + e.getMessage(), e);
        }
    }

    /** 4. Deployer ServiceAccount (create if absent; never replaced, so existing links survive). */
    private void createServiceAccount(KubernetesClient client) {
        step("Creating ServiceAccount '" + serviceAccount + "'");
        if (client.serviceAccounts().inNamespace(namespace).withName(serviceAccount).get() != null) {
            getLog().info("    already exists");
            return;
        }
        ServiceAccount sa = new ServiceAccountBuilder()
                .withNewMetadata().withName(serviceAccount).withNamespace(namespace).endMetadata()
                .build();
        client.serviceAccounts().inNamespace(namespace).resource(sa).create();
    }

    /** "oc secrets link &lt;sa&gt; &lt;secret&gt; --for=pull": add to imagePullSecrets if missing. */
    private void linkPullSecret(KubernetesClient client, String saName) throws MojoExecutionException {
        step("Linking pull secret to service account '" + saName + "'");
        if (!waitForServiceAccount(client, saName)) {
            throw new MojoExecutionException("ServiceAccount '" + saName + "' did not appear in namespace '" + namespace + "'");
        }
        client.serviceAccounts().inNamespace(namespace).withName(saName).edit(sa -> {
            List<LocalObjectReference> refs = sa.getImagePullSecrets() == null
                    ? new ArrayList<>() : new ArrayList<>(sa.getImagePullSecrets());
            if (refs.stream().noneMatch(r -> pullSecretName.equals(r.getName()))) {
                refs.add(new LocalObjectReference(pullSecretName));
            }
            return new ServiceAccountBuilder(sa).withImagePullSecrets(refs).build();
        });
    }

    /** The 'default' SA is created asynchronously by the controller right after the namespace. */
    private boolean waitForServiceAccount(KubernetesClient client, String saName) {
        for (int i = 0; i < 30; i++) {
            if (client.serviceAccounts().inNamespace(namespace).withName(saName).get() != null) {
                return true;
            }
            sleep(1000);
        }
        return false;
    }

    /** 5. Namespaced RoleBinding deployer -> ClusterRole/cluster-admin. */
    private void createRoleBinding(KubernetesClient client) {
        String name = serviceAccount + "-cluster-admin";
        step("Creating RoleBinding '" + name + "' (namespace-scoped)");
        RoleBinding rb = new RoleBindingBuilder()
                .withNewMetadata().withName(name).withNamespace(namespace).endMetadata()
                .addNewSubject().withKind("ServiceAccount").withName(serviceAccount).withNamespace(namespace).endSubject()
                .withNewRoleRef().withKind("ClusterRole").withName("cluster-admin").withApiGroup("rbac.authorization.k8s.io").endRoleRef()
                .build();
        client.rbac().roleBindings().inNamespace(namespace).resource(rb).createOr(NonDeletingOperation::update);
    }

    /** 6. Long-lived SA token secret; wait for the token controller to fill it. */
    private void createTokenSecret(KubernetesClient client) throws MojoFailureException {
        String name = tokenSecretName();
        step("Creating token secret '" + name + "'");
        if (client.secrets().inNamespace(namespace).withName(name).get() == null) {
            Secret secret = new SecretBuilder()
                    .withNewMetadata()
                        .withName(name).withNamespace(namespace)
                        .addToAnnotations("kubernetes.io/service-account.name", serviceAccount)
                    .endMetadata()
                    .withType("kubernetes.io/service-account-token")
                    .build();
            client.secrets().inNamespace(namespace).resource(secret).create();
        }
        for (int i = 0; i < Math.max(1, tokenWaitSeconds); i++) {
            if (readDeployerToken(client) != null) {
                getLog().info("    token populated");
                return;
            }
            sleep(1000);
        }
        throw new MojoFailureException("Token secret '" + name + "' was not populated within " + tokenWaitSeconds
                + "s (is the token controller running? is the SA annotation correct?)");
    }

    // ------------------------------------------------------------------ summary

    private void summary(KubernetesClient client) {
        Namespace ns = client.namespaces().withName(namespace).get();
        getLog().info("");
        step("Done. Summary for namespace '" + namespace + "':");
        getLog().info("    labels:       " + ns.getMetadata().getLabels());
        getLog().info("    annotations:  " + ns.getMetadata().getAnnotations());
        client.serviceAccounts().inNamespace(namespace).list().getItems()
                .forEach(sa -> getLog().info("    sa/" + sa.getMetadata().getName() + "  imagePullSecrets=" + sa.getImagePullSecrets()));
        client.secrets().inNamespace(namespace).list().getItems().stream()
                .filter(s -> s.getMetadata().getName().equals(pullSecretName) || s.getMetadata().getName().equals(tokenSecretName()))
                .forEach(s -> getLog().info("    secret/" + s.getMetadata().getName() + "  type=" + s.getType()));
        client.rbac().roleBindings().inNamespace(namespace).list().getItems().stream()
                .filter(rb -> rb.getMetadata().getName().startsWith(serviceAccount))
                .forEach(rb -> getLog().info("    rolebinding/" + rb.getMetadata().getName() + "  -> " + rb.getRoleRef().getKind() + "/" + rb.getRoleRef().getName()));
        getLog().info("");
        getLog().info("Retrieve the deployer token with:");
        getLog().info("  oc get secret " + tokenSecretName() + " -n " + namespace + " -o jsonpath='{.data.token}' | base64 -d");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
