package com.example.ocp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.maven.plugin.logging.Log;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;

/**
 * Port of add-jenkins-credential.sh: creates or updates a "Secret text" credential through the Jenkins
 * credentials REST API, honouring the CSRF crumb and folder-scoped stores.
 */
final class JenkinsCredentialClient {

    private static final String STRING_CREDENTIALS_CLASS = "org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl";

    private final String baseUrl;
    private final String basicAuth;
    private final HttpClient http;
    private final Log log;
    private final ObjectMapper json = new ObjectMapper();

    JenkinsCredentialClient(String url, String user, String apiToken, File caCert, Log log) {
        this.baseUrl = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.basicAuth = "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + apiToken).getBytes(StandardCharsets.UTF_8));
        this.log = log;
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (caCert != null) {
            builder.sslContext(sslContextTrusting(caCert));
        }
        this.http = builder.build();
    }

    void createOrUpdateSecretText(String folder, String credentialId, String secret, String description)
            throws IOException, InterruptedException {
        String store = storeUrl(folder);
        String crumbHeader = null;
        String crumbValue = null;

        // CSRF crumb (needed on most Jenkins installs; absent when CSRF protection is off)
        HttpResponse<String> crumb = send(get(baseUrl + "/crumbIssuer/api/json", null, null));
        if (crumb.statusCode() == 200) {
            JsonNode node = json.readTree(crumb.body());
            crumbHeader = node.path("crumbRequestField").asText(null);
            crumbValue = node.path("crumb").asText(null);
        }

        ObjectNode credentials = json.createObjectNode();
        credentials.put("scope", "GLOBAL");
        credentials.put("id", credentialId);
        credentials.put("secret", secret);
        credentials.put("description", description);
        credentials.put("$class", STRING_CREDENTIALS_CLASS);

        HttpResponse<String> exists = send(get(store + "/credential/" + credentialId + "/api/json", crumbHeader, crumbValue));
        String url;
        String payload;
        if (exists.statusCode() == 200) {
            log.info("==> Credential '" + credentialId + "' exists - updating");
            ObjectNode update = credentials.deepCopy();
            update.put("stapler-class", STRING_CREDENTIALS_CLASS);
            url = store + "/credential/" + credentialId + "/updateSubmit";
            payload = json.writeValueAsString(update);
        } else if (exists.statusCode() == 404) {
            log.info("==> Creating credential '" + credentialId + "'");
            ObjectNode create = json.createObjectNode();
            create.put("", "0");
            create.set("credentials", credentials);
            url = store + "/createCredentials";
            payload = json.writeValueAsString(create);
        } else {
            throw new IOException("Unexpected HTTP " + exists.statusCode() + " looking up credential at " + store
                    + ": " + abbreviate(exists.body()));
        }

        HttpRequest.Builder post = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", basicAuth)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("json=" + URLEncoder.encode(payload, StandardCharsets.UTF_8)));
        if (crumbHeader != null && crumbValue != null) {
            post.header(crumbHeader, crumbValue);
        }
        HttpResponse<String> result = send(post.build());
        if (result.statusCode() >= 400) {
            throw new IOException("Jenkins rejected the credential (HTTP " + result.statusCode() + "): " + abbreviate(result.body()));
        }
        log.info("==> Done: Jenkins credential '" + credentialId + "' (HTTP " + result.statusCode() + ")");
    }

    private String storeUrl(String folder) {
        if (folder == null || folder.trim().isEmpty()) {
            return baseUrl + "/credentials/store/system/domain/_";
        }
        String jobPath = folder.replaceAll("^/+|/+$", "").replace("/", "/job/");
        return baseUrl + "/job/" + jobPath + "/credentials/store/folder/domain/_";
    }

    private HttpRequest get(String url, String crumbHeader, String crumbValue) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", basicAuth)
                .GET();
        if (crumbHeader != null && crumbValue != null) {
            b.header(crumbHeader, crumbValue);
        }
        return b.build();
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String abbreviate(String body) {
        if (body == null) {
            return "";
        }
        String oneLine = body.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 300 ? oneLine.substring(0, 300) + "..." : oneLine;
    }

    private static SSLContext sslContextTrusting(File pemBundle) {
        try (InputStream in = Files.newInputStream(pemBundle.toPath())) {
            Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            int i = 0;
            for (Certificate c : certs) {
                ks.setCertificateEntry("jenkins-ca-" + (i++), c);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx;
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot load Jenkins CA bundle " + pemBundle + ": " + e.getMessage(), e);
        }
    }
}
