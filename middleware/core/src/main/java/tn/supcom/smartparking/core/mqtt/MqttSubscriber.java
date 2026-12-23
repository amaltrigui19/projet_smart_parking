package tn.supcom.smartparking.core.mqtt;

import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.eclipse.paho.client.mqttv3.IMqttActionListener;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.MqttTopic;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

/**
 * Single MQTT connection of the server to Mosquitto (TLS, account "server", contract §5.3).
 * Started with the application; subscribes (QoS 1) to the topic filter of every {@link MqttMessageHandler}
 * bean and forwards each message to the matching handlers. Reconnects by itself if the broker goes away,
 * and retries every {@value #RETRY_SECONDS} s if the broker is not up yet when WildFly starts.
 */
@ApplicationScoped
public class MqttSubscriber {

    private static final Logger LOG = Logger.getLogger(MqttSubscriber.class.getName());
    private static final int QOS = 1;
    private static final long RETRY_SECONDS = 10;

    @Inject
    MqttSettings settings;

    @Inject
    @Any
    Instance<MqttMessageHandler> handlerBeans;

    @Resource
    ManagedScheduledExecutorService scheduler;

    private final List<MqttMessageHandler> handlers = new CopyOnWriteArrayList<>();
    private MqttAsyncClient client;
    private MqttConnectOptions options;
    private volatile boolean stopped;

    public MqttSubscriber() {
        // For CDI
    }

    /** For unit tests: no broker, only {@link #dispatch}. */
    MqttSubscriber(List<MqttMessageHandler> handlers) {
        this.handlers.addAll(handlers);
    }

    /** Called by CDI when the application starts. */
    void onStartup(@Observes Startup startup) {
        start();
    }

    synchronized void start() {
        if (!settings.enabled()) {
            LOG.info("MQTT disabled (MQTT_ENABLED=false): no anomaly or spot state will be received.");
            return;
        }
        if (settings.password().isEmpty()) {
            LOG.warning("MQTT_PASSWORD_SERVER is not set: the server does not connect to the broker.");
            return;
        }
        handlerBeans.forEach(handlers::add);
        try {
            options = new MqttConnectOptions();
            options.setUserName(settings.user());
            options.setPassword(settings.password().get().toCharArray());
            options.setCleanSession(true);
            options.setAutomaticReconnect(true);
            options.setKeepAliveInterval(30);
            options.setSocketFactory(MqttTls.socketFactory(Path.of(settings.caFile())));
            // The broker is reached as "localhost" on the VM but its certificate may only name the domain:
            // the name is checked by our verifier, against MQTT_TLS_HOSTNAME.
            options.setHttpsHostnameVerificationEnabled(false);
            options.setSSLHostnameVerifier(MqttTls.verifier(settings.expectedHostname()));

            client = new MqttAsyncClient(settings.serverUri(),
                    "smartparking-server-" + UUID.randomUUID().toString().substring(0, 8), new MemoryPersistence());
            client.setCallback(new Callback());
            connect();
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "MQTT client could not be created", e);
        }
    }

    /** true while the server is connected to the broker. */
    public boolean connected() {
        MqttAsyncClient c = client;
        return c != null && c.isConnected();
    }

    private synchronized void connect() {
        if (stopped || client == null) {
            return;
        }
        try {
            client.connect(options, null, new IMqttActionListener() {
                @Override
                public void onSuccess(IMqttToken token) {
                    // subscriptions are made in connectComplete
                }

                @Override
                public void onFailure(IMqttToken token, Throwable error) {
                    LOG.warning("MQTT connection to " + settings.serverUri() + " failed (" + error
                            + "), new attempt in " + RETRY_SECONDS + " s");
                    retryLater();
                }
            });
        } catch (MqttException e) {
            LOG.warning("MQTT connection to " + settings.serverUri() + " failed (" + e + ")");
            retryLater();
        }
    }

    private void retryLater() {
        if (!stopped && scheduler != null) {
            scheduler.schedule(this::connect, RETRY_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void subscribeAll() {
        for (MqttMessageHandler h : handlers) {
            try {
                client.subscribe(h.topicFilter(), QOS);
                LOG.info("MQTT: subscribed to " + h.topicFilter());
            } catch (MqttException e) {
                LOG.log(Level.SEVERE, "MQTT: subscription to " + h.topicFilter() + " failed", e);
            }
        }
    }

    /** Sends the message to every handler whose filter matches the topic. Never throws. */
    void dispatch(String topic, String payload) {
        for (MqttMessageHandler h : handlers) {
            if (!MqttTopic.isMatched(h.topicFilter(), topic)) {
                continue;
            }
            try {
                h.handle(topic, payload);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "MQTT message on " + topic + " dropped: " + e.getMessage(), e);
            }
        }
    }

    @PreDestroy
    synchronized void stop() {
        stopped = true;
        if (client == null) {
            return;
        }
        try {
            if (client.isConnected()) {
                client.disconnect().waitForCompletion(2000);
            }
            client.close();
        } catch (MqttException e) {
            LOG.fine(() -> "MQTT close: " + e);
        }
        client = null;
    }

    private final class Callback implements MqttCallbackExtended {
        @Override
        public void connectComplete(boolean reconnect, String serverUri) {
            LOG.info("MQTT: connected to " + serverUri + (reconnect ? " (reconnection)" : ""));
            // clean session: subscriptions are lost with the connection, make them again
            subscribeAll();
        }

        @Override
        public void connectionLost(Throwable cause) {
            LOG.warning("MQTT: connection lost (" + cause + "), automatic reconnection");
        }

        @Override
        public void messageArrived(String topic, MqttMessage message) {
            // Never throw here: Paho would close the connection
            dispatch(topic, new String(message.getPayload(), StandardCharsets.UTF_8));
        }

        @Override
        public void deliveryComplete(IMqttDeliveryToken token) {
            // the server does not publish yet (parking/P1/config: later sprint)
        }
    }
}
