package com.example.health;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.HealthCheckResponseBuilder;
import org.eclipse.microprofile.health.Liveness;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Liveness probe for the MDB activation spec.
 *
 * Liberty exposes every pausable endpoint (HTTP endpoints and MDB activation specs) through the
 * ServerEndpointControl MBean. The same MBean is what mq-console-app and mdb-control.* call over the
 * JMX REST connector to pause/resume the MDB. This check calls it in-process, on the platform
 * MBeanServer, so it needs no credentials and no network hop.
 *
 * Result: GET /health/live answers 200 {"status":"UP"} while the activation spec is running and
 * 503 {"status":"DOWN"} once it is paused (manually, or by Liberty after it gave up reconnecting to MQ),
 * so a Kubernetes/OpenShift livenessProbe on /health/live restarts the pod instead of leaving a consumer
 * that silently stopped consuming.
 */
@Liveness
@ApplicationScoped
public class ActivationSpecLivenessCheck implements HealthCheck {

    private static final Logger LOG = Logger.getLogger(ActivationSpecLivenessCheck.class.getName());
    private static final String ENDPOINT_CONTROL = "WebSphere:feature=kernel,name=ServerEndpointControl";
    private static final String[] STRING_SIGNATURE = {"java.lang.String"};

    @Inject
    @ConfigProperty(name = "health.mdb.endpoint")
    String endpoint;

    @Override
    public HealthCheckResponse call() {
        HealthCheckResponseBuilder response = HealthCheckResponse.named("mdb-activation-spec")
                .withData("endpoint", endpoint);
        try {
            MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
            ObjectName control = new ObjectName(ENDPOINT_CONTROL);
            if (!mbs.isRegistered(control)) {
                return response.withData("error", "MBean not registered: " + ENDPOINT_CONTROL).down().build();
            }
            // Both throw IllegalArgumentException while the endpoint name is unknown (app still starting, or misconfigured).
            boolean paused = invokeBoolean(mbs, control, "isPaused");
            boolean active = invokeBoolean(mbs, control, "isActive");
            response.withData("paused", paused).withData("active", active);
            if (paused || !active) {
                LOG.warning("Activation spec " + endpoint + " is " + (paused ? "PAUSED" : "not active") + "; reporting liveness DOWN");
                return response.down().build();
            }
            return response.up().build();
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Liveness check for " + endpoint + " failed: " + rootMessage(e), e);
            return response.withData("error", rootMessage(e)).down().build();
        }
    }

    private boolean invokeBoolean(MBeanServer mbs, ObjectName name, String operation) throws Exception {
        Object result = mbs.invoke(name, operation, new Object[]{endpoint}, STRING_SIGNATURE);
        return Boolean.TRUE.equals(result);
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}
