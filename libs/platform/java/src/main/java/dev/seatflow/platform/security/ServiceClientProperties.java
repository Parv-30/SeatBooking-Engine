package dev.seatflow.platform.security;

import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** The client-credentials identity of the calling service. */
@ConfigurationProperties("seatflow.security.client")
public record ServiceClientProperties(URI tokenUrl, String clientId, String clientSecret) {

    @Override
    public String toString() {
        return "ServiceClientProperties[tokenUrl=" + tokenUrl + ", clientId=" + clientId + ", clientSecret=***]";
    }
}
