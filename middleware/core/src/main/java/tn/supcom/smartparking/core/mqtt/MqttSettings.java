package tn.supcom.smartparking.core.mqtt;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Connection to the Mosquitto broker (contract §5.1 and §5.3), read through MicroProfile Config,
 * i.e. the WildFly environment variables set by infra/50-wildfly.sh.
 */
@ApplicationScoped
public class MqttSettings {

    /** false: the server does not connect to the broker (e.g. API alone, without Mosquitto). */
    @Inject
    @ConfigProperty(name = "MQTT_ENABLED", defaultValue = "true")
    boolean enabled;

    @Inject
    @ConfigProperty(name = "MQTT_HOST", defaultValue = "mqtt")
    String host;

    @Inject
    @ConfigProperty(name = "MQTT_PORT", defaultValue = "8883")
    int port;

    /** Broker account of the server (contract §5.3): reads parking/P1/#, writes parking/P1/config. */
    @Inject
    @ConfigProperty(name = "MQTT_USER", defaultValue = "server")
    String user;

    @Inject
    @ConfigProperty(name = "MQTT_PASSWORD_SERVER")
    Optional<String> password;

    /**
     * Extra certificate authority (PEM) trusted for the broker, on top of the JVM ones: the local CA of
     * the broker before Let's Encrypt is set up. Ignored if the file does not exist (Let's Encrypt on the VM).
     */
    @Inject
    @ConfigProperty(name = "MQTT_TLS_CA_FILE", defaultValue = "/opt/smartparking/certs/ca.pem")
    String caFile;

    /**
     * Name that the broker certificate must contain. WildFly reaches the broker as "localhost" on the VM,
     * but the Let's Encrypt certificate of the VM only names the domain: set it to DOMAIN.
     * Empty: the host name ({@code MQTT_HOST}) is checked.
     */
    @Inject
    @ConfigProperty(name = "MQTT_TLS_HOSTNAME")
    Optional<String> tlsHostname;

    public boolean enabled() {
        return enabled;
    }

    public String serverUri() {
        return "ssl://" + host + ":" + port;
    }

    public String user() {
        return user;
    }

    public Optional<String> password() {
        return password.filter(p -> !p.isBlank());
    }

    public String caFile() {
        return caFile;
    }

    public String expectedHostname() {
        return tlsHostname.filter(h -> !h.isBlank()).orElse(host);
    }
}
