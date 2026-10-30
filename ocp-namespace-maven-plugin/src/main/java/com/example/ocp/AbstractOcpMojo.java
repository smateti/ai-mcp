package com.example.ocp;

import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Parameter;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Shared parameters: how to reach the cluster, which namespace, which service account, and the optional
 * Jenkins connection used to register the deployer token.
 *
 * Cluster access: when {@code ocp.apiUrl} is set the mojo logs in with {@code ocp.token} (or env OCP_TOKEN)
 * and {@code ocp.caCertFile}, exactly like the pipeline's "oc login --token". When it is not set, the
 * client auto-configures from $KUBECONFIG / ~/.kube/config / an in-cluster service account, like a
 * developer who already ran "oc login".
 */
public abstract class AbstractOcpMojo extends AbstractMojo {

    /** Namespace to provision / verify (required). */
    @Parameter(property = "ocp.namespace", required = true)
    protected String namespace;

    /** OpenShift API URL, e.g. https://api.cluster.example.com:6443. Omit to use the current kubeconfig context. */
    @Parameter(property = "ocp.apiUrl")
    protected String apiUrl;

    /** Bearer token for ocp.apiUrl. Falls back to the OCP_TOKEN environment variable. */
    @Parameter(property = "ocp.token")
    protected String token;

    /** PEM CA bundle of the API server (omit if publicly trusted). */
    @Parameter(property = "ocp.caCertFile")
    protected File caCertFile;

    /** Trust any API server certificate. Only for lab clusters. */
    @Parameter(property = "ocp.skipTlsVerify", defaultValue = "false")
    protected boolean skipTlsVerify;

    /** Deployer service account name. */
    @Parameter(property = "ocp.serviceAccount", defaultValue = "deployer")
    protected String serviceAccount;

    /** Image pull secret name. */
    @Parameter(property = "ocp.pullSecret", defaultValue = "registry-pull-secret")
    protected String pullSecretName;

    // ---- Jenkins (optional; step 7 runs only when url, user and apiToken are all present) ----

    /** Jenkins base URL, e.g. https://jenkins.example.com. Falls back to env JENKINS_URL. */
    @Parameter(property = "ocp.jenkins.url")
    protected String jenkinsUrl;

    /** Jenkins user that may create/update credentials. Falls back to env JENKINS_USER. */
    @Parameter(property = "ocp.jenkins.user")
    protected String jenkinsUser;

    /** That user's API token (not the password). Falls back to env JENKINS_API_TOKEN. */
    @Parameter(property = "ocp.jenkins.apiToken")
    protected String jenkinsApiToken;

    /** Credential ID to create/update. Default: &lt;namespace&gt;-token. Falls back to env JENKINS_CRED_ID. */
    @Parameter(property = "ocp.jenkins.credentialId")
    protected String jenkinsCredentialId;

    /** Jenkins folder path (e.g. platform/ocp) for a folder-scoped store; blank = global store. Falls back to env JENKINS_FOLDER. */
    @Parameter(property = "ocp.jenkins.folder")
    protected String jenkinsFolder;

    /** PEM CA bundle if Jenkins uses an internal CA. Falls back to env JENKINS_CA_CERT. */
    @Parameter(property = "ocp.jenkins.caCertFile")
    protected File jenkinsCaCertFile;

    protected KubernetesClient newClient() throws MojoExecutionException {
        ConfigBuilder cb;
        if (isBlank(apiUrl)) {
            cb = new ConfigBuilder(); // kubeconfig / in-cluster auto-configuration
        } else {
            String bearer = firstNonBlank(token, System.getenv("OCP_TOKEN"));
            if (isBlank(bearer)) {
                throw new MojoExecutionException("ocp.apiUrl is set but no token given (ocp.token or env OCP_TOKEN)");
            }
            cb = new ConfigBuilder(Config.empty()).withMasterUrl(apiUrl).withOauthToken(bearer);
            if (caCertFile != null) {
                if (!caCertFile.isFile()) {
                    throw new MojoExecutionException("ocp.caCertFile not found: " + caCertFile);
                }
                cb.withCaCertFile(caCertFile.getAbsolutePath());
            }
        }
        if (skipTlsVerify) {
            cb.withTrustCerts(true);
        }
        KubernetesClient client = new KubernetesClientBuilder().withConfig(cb.build()).build();
        getLog().info("Cluster: " + client.getConfiguration().getMasterUrl());
        return client;
    }

    protected String tokenSecretName() {
        return serviceAccount + "-token";
    }

    /** Decoded token of the deployer SA, or null when the secret is missing / not yet populated. */
    protected String readDeployerToken(KubernetesClient client) {
        Secret secret = client.secrets().inNamespace(namespace).withName(tokenSecretName()).get();
        if (secret == null || secret.getData() == null) {
            return null;
        }
        String encoded = secret.getData().get("token");
        if (isBlank(encoded)) {
            return null;
        }
        return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
    }

    protected boolean jenkinsConfigured() {
        return !isBlank(effectiveJenkinsUrl()) && !isBlank(effectiveJenkinsUser()) && !isBlank(effectiveJenkinsApiToken());
    }

    protected String effectiveJenkinsUrl() {
        return firstNonBlank(jenkinsUrl, System.getenv("JENKINS_URL"));
    }

    protected String effectiveJenkinsUser() {
        return firstNonBlank(jenkinsUser, System.getenv("JENKINS_USER"));
    }

    protected String effectiveJenkinsApiToken() {
        return firstNonBlank(jenkinsApiToken, System.getenv("JENKINS_API_TOKEN"));
    }

    protected String effectiveJenkinsCredentialId() {
        return firstNonBlank(jenkinsCredentialId, System.getenv("JENKINS_CRED_ID"), namespace + "-token");
    }

    protected String effectiveJenkinsFolder() {
        return firstNonBlank(jenkinsFolder, System.getenv("JENKINS_FOLDER"));
    }

    protected File effectiveJenkinsCaCert() {
        if (jenkinsCaCertFile != null) {
            return jenkinsCaCertFile;
        }
        String env = System.getenv("JENKINS_CA_CERT");
        return isBlank(env) ? null : new File(env);
    }

    /** Step 7: read the deployer token and store it in Jenkins as a Secret text credential. */
    protected void registerJenkinsCredential(KubernetesClient client) throws MojoExecutionException, MojoFailureException {
        String saToken = readDeployerToken(client);
        if (isBlank(saToken)) {
            throw new MojoFailureException("Token secret '" + tokenSecretName() + "' in namespace '" + namespace
                    + "' is empty or missing");
        }
        String credId = effectiveJenkinsCredentialId();
        String folder = effectiveJenkinsFolder();
        step("Registering deployer token in Jenkins as credential '" + credId + "' ("
                + (isBlank(folder) ? "global store" : "folder " + folder) + ")");
        JenkinsCredentialClient jenkins = new JenkinsCredentialClient(effectiveJenkinsUrl(), effectiveJenkinsUser(),
                effectiveJenkinsApiToken(), effectiveJenkinsCaCert(), getLog());
        try {
            jenkins.createOrUpdateSecretText(folder, credId, saToken,
                    "OpenShift " + serviceAccount + " SA token for namespace " + namespace);
        } catch (Exception e) {
            throw new MojoExecutionException("Jenkins credential step failed: " + e.getMessage(), e);
        }
    }

    protected void step(String message) {
        getLog().info("==> " + message);
    }

    protected static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    protected static String firstNonBlank(String... values) {
        for (String v : values) {
            if (!isBlank(v)) {
                return v;
            }
        }
        return null;
    }
}
