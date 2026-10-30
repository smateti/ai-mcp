package com.example.ocp;

import io.fabric8.kubernetes.api.model.LocalObjectReference;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.ServiceAccount;
import io.fabric8.kubernetes.api.model.authorization.v1.SubjectAccessReview;
import io.fabric8.kubernetes.api.model.authorization.v1.SubjectAccessReviewBuilder;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Port of the pipeline's "Verify" stage: labels present, pull secret linked, RoleBinding targets cluster-admin,
 * token populated, and the deployer SA may create Deployments in its namespace.
 */
@Mojo(name = "verify", requiresProject = false, threadSafe = true)
public class VerifyNamespaceMojo extends AbstractOcpMojo {

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        String problem = NamespaceNames.validate(namespace);
        if (problem != null) {
            throw new MojoFailureException(problem);
        }
        List<String> failures = new ArrayList<>();
        try (KubernetesClient client = newClient()) {
            step("namespace labels");
            Namespace ns = client.namespaces().withName(namespace).get();
            if (ns == null) {
                throw new MojoFailureException("Namespace '" + namespace + "' does not exist");
            }
            Map<String, String> labels = ns.getMetadata().getLabels() == null ? Map.of() : ns.getMetadata().getLabels();
            getLog().info("    " + labels);
            boolean dataPlane = labels.containsKey(ProvisionNamespaceMojo.LABEL_INJECTION)
                    || labels.containsKey(ProvisionNamespaceMojo.LABEL_REV)
                    || labels.containsKey(ProvisionNamespaceMojo.LABEL_AMBIENT);
            if (!dataPlane) {
                failures.add("no Istio data-plane label (istio-injection / istio.io/rev / istio.io/dataplane-mode)");
            }
            if (!"enabled".equals(labels.get(ProvisionNamespaceMojo.LABEL_DISCOVERY))) {
                failures.add("istio-discovery=enabled label missing");
            }

            step("service account & pull secret link");
            ServiceAccount sa = client.serviceAccounts().inNamespace(namespace).withName(serviceAccount).get();
            if (sa == null) {
                failures.add("ServiceAccount '" + serviceAccount + "' missing");
            } else {
                List<LocalObjectReference> refs = sa.getImagePullSecrets() == null ? List.of() : sa.getImagePullSecrets();
                getLog().info("    imagePullSecrets=" + refs);
                if (refs.stream().noneMatch(r -> pullSecretName.equals(r.getName()))) {
                    failures.add("pull secret '" + pullSecretName + "' not linked to SA '" + serviceAccount + "'");
                }
            }

            step("rolebinding");
            String rbName = serviceAccount + "-cluster-admin";
            RoleBinding rb = client.rbac().roleBindings().inNamespace(namespace).withName(rbName).get();
            if (rb == null) {
                failures.add("RoleBinding '" + rbName + "' missing");
            } else {
                getLog().info("    roleRef=" + rb.getRoleRef().getKind() + "/" + rb.getRoleRef().getName());
                if (!"cluster-admin".equals(rb.getRoleRef().getName())) {
                    failures.add("RoleBinding '" + rbName + "' targets '" + rb.getRoleRef().getName() + "', not cluster-admin");
                }
            }

            step("token populated");
            String token = readDeployerToken(client);
            if (token == null) {
                failures.add("token secret '" + tokenSecretName() + "' missing or empty");
            } else {
                getLog().info("    " + token.length() + " chars");
            }

            step("deployer SA can act in its namespace");
            checkDeployerCanCreateDeployments(client, failures);
        }
        if (!failures.isEmpty()) {
            failures.forEach(f -> getLog().error("FAIL: " + f));
            throw new MojoFailureException(failures.size() + " verification check(s) failed for namespace '" + namespace + "'");
        }
        getLog().info("All checks passed");
    }

    /**
     * "oc auth can-i create deployments --as=system:serviceaccount:ns:sa". SubjectAccessReview needs the
     * caller to be allowed to create subjectaccessreviews; when it is not, the check is reported as a warning
     * rather than a failure, because the RoleBinding check above already proves the binding exists.
     */
    private void checkDeployerCanCreateDeployments(KubernetesClient client, List<String> failures) {
        SubjectAccessReview review = new SubjectAccessReviewBuilder()
                .withNewSpec()
                    .withUser("system:serviceaccount:" + namespace + ":" + serviceAccount)
                    .withGroups("system:serviceaccounts", "system:serviceaccounts:" + namespace, "system:authenticated")
                    .withNewResourceAttributes()
                        .withVerb("create").withGroup("apps").withResource("deployments").withNamespace(namespace)
                    .endResourceAttributes()
                .endSpec()
                .build();
        try {
            SubjectAccessReview result = client.authorization().v1().subjectAccessReview().create(review);
            boolean allowed = result.getStatus() != null && Boolean.TRUE.equals(result.getStatus().getAllowed());
            getLog().info("    create deployments as " + serviceAccount + " -> " + allowed);
            if (!allowed) {
                failures.add("SA '" + serviceAccount + "' cannot create Deployments in '" + namespace + "'");
            }
        } catch (KubernetesClientException e) {
            if (e.getCode() == 403) {
                getLog().warn("    cannot evaluate (caller may not create subjectaccessreviews); skipping this check");
            } else {
                throw e;
            }
        }
    }
}
