package com.saas.omnicanal.shared.web;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Clientes HTTP con timeouts explícitos para APIs de terceros. Siempre HTTP/1.1: con HTTP/2 por defecto, el cliente del JDK
 * manda a los servidores {@code http://} una petición de "Upgrade: h2c", y los servidores que atienden WebSocket en el
 * mismo puerto (Evolution API con socket.io) cortan esa conexión, así que la llamada falla sin respuesta.
 */
public final class HttpClients {
    private HttpClients() {}

    public static RestClient.Builder builder(Duration connect, Duration read) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(connect).build());
        factory.setReadTimeout(read);
        return RestClient.builder().requestFactory(factory);
    }

    public static RestClient.Builder standard() {
        return builder(Duration.ofSeconds(5), Duration.ofSeconds(15));
    }
}
