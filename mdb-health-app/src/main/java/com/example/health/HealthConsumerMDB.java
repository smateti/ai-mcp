package com.example.health;

import jakarta.ejb.MessageDriven;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageListener;
import jakarta.jms.TextMessage;
import java.util.logging.Logger;

/**
 * Consumes HEALTH.QUEUE on IBM MQ. All connection details come from the jmsActivationSpec with id
 * "mdb-health-app/HealthConsumerMDB" in server.xml. Liberty registers this endpoint with its
 * ServerEndpointControl MBean as "mdb-health-app#mdb-health-app.war#HealthConsumerMDB", which is what
 * {@link ActivationSpecLivenessCheck} inspects.
 */
@MessageDriven(name = "HealthConsumerMDB")
public class HealthConsumerMDB implements MessageListener {

    private static final Logger LOG = Logger.getLogger(HealthConsumerMDB.class.getName());

    @Override
    public void onMessage(Message message) {
        try {
            if (message instanceof TextMessage textMessage) {
                String text = textMessage.getText();
                LOG.info("=== MDB Received message from queue: " + text + " ===");
                // Simulate processing delay (200-500ms) mimicking real business logic
                Thread.sleep(200 + (long) (Math.random() * 300));
            } else {
                LOG.warning("Received non-text message of type: " + message.getClass().getName());
            }
        } catch (JMSException | InterruptedException e) {
            LOG.severe("Error processing JMS message: " + e.getMessage());
        }
    }
}
