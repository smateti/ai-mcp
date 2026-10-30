package com.example.health;

import jakarta.annotation.Resource;
import jakarta.enterprise.context.RequestScoped;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSContext;
import jakarta.jms.Queue;
import jakarta.jms.QueueBrowser;
import jakarta.json.Json;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Enumeration;
import java.util.logging.Logger;

/**
 * Same contract as jms-microprofile-app's /api/messages so load-test.* and check-queue.* work
 * against this app when pointed at port 9083.
 */
@Path("/messages")
@RequestScoped
public class HealthProducerResource {

    private static final Logger LOG = Logger.getLogger(HealthProducerResource.class.getName());

    @Resource(lookup = "jms/HealthConnectionFactory")
    private ConnectionFactory connectionFactory;

    @Resource(lookup = "jms/HealthQueue")
    private Queue queue;

    @POST
    @Consumes(MediaType.TEXT_PLAIN)
    @Produces(MediaType.APPLICATION_JSON)
    public Response sendMessage(String message) {
        try (JMSContext context = connectionFactory.createContext()) {
            context.createProducer().send(queue, message);
            LOG.info("Message sent to queue: " + message);
            return Response.ok(Json.createObjectBuilder()
                    .add("status", "Message sent successfully")
                    .add("message", message)
                    .build()).build();
        } catch (Exception e) {
            LOG.severe("Failed to send message: " + e.getMessage());
            return error(e);
        }
    }

    @GET
    @Path("/count")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getQueueDepth() {
        try (JMSContext context = connectionFactory.createContext()) {
            int count = 0;
            try (QueueBrowser browser = context.createBrowser(queue)) {
                Enumeration<?> messages = browser.getEnumeration();
                while (messages.hasMoreElements()) {
                    messages.nextElement();
                    count++;
                }
            }
            return Response.ok(Json.createObjectBuilder()
                    .add("queue", queue.getQueueName())
                    .add("depth", count)
                    .build()).build();
        } catch (Exception e) {
            LOG.severe("Failed to browse queue: " + e.getMessage());
            return error(e);
        }
    }

    private static Response error(Exception e) {
        return Response.serverError()
                .entity(Json.createObjectBuilder()
                        .add("status", "error")
                        .add("detail", String.valueOf(e.getMessage()))
                        .build())
                .build();
    }
}
