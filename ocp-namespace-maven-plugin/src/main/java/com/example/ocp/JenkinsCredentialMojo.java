package com.example.ocp;

import io.fabric8.kubernetes.client.KubernetesClient;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;

/**
 * Port of add-jenkins-credential.sh on its own: read &lt;sa&gt;-token from the namespace and create/update the
 * Jenkins "Secret text" credential (default ID &lt;namespace&gt;-token).
 *
 * <pre>
 * mvn com.example:ocp-namespace-maven-plugin:jenkins-credential -Docp.namespace=my-app \
 *     -Docp.jenkins.url=https://jenkins.example.com    # user/token from env JENKINS_USER / JENKINS_API_TOKEN
 * </pre>
 */
@Mojo(name = "jenkins-credential", requiresProject = false, threadSafe = true)
public class JenkinsCredentialMojo extends AbstractOcpMojo {

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        String problem = NamespaceNames.validate(namespace);
        if (problem != null) {
            throw new MojoFailureException(problem);
        }
        if (!jenkinsConfigured()) {
            throw new MojoFailureException("Jenkins connection required: ocp.jenkins.url, ocp.jenkins.user, ocp.jenkins.apiToken "
                    + "(or env JENKINS_URL, JENKINS_USER, JENKINS_API_TOKEN)");
        }
        try (KubernetesClient client = newClient()) {
            registerJenkinsCredential(client);
        }
    }
}
