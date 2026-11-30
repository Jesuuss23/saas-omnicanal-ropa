package com.saas.omnicanal.shared.web;

import static org.junit.jupiter.api.Assertions.*;

import com.saas.omnicanal.whatsapp.model.CloudApiCredentials;
import com.saas.omnicanal.whatsapp.service.CloudApiClient;
import com.saas.omnicanal.whatsapp.service.EvolutionApiClient;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Respuestas reales de terceros que antes terminaban en "Sin respuesta" / 502 aunque el servicio sí respondió. */
class ThirdPartyHttpTests {

    @Test
    void graphApiResponsesServedAsTextJavascriptAreRead() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v23.0/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = path.endsWith("/message_templates")
                    ? "{\"data\":[{\"id\":\"9\",\"name\":\"hola\",\"language\":\"es\",\"status\":\"APPROVED\",\"category\":\"UTILITY\",\"components\":[]}],\"paging\":{\"cursors\":{\"after\":\"x\"}}}"
                    : path.endsWith("/subscribed_apps") ? "{\"success\":true}"
                    : "{\"display_phone_number\":\"+51 902 235 011\",\"verified_name\":\"Tienda\",\"quality_rating\":\"GREEN\"}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/javascript; charset=UTF-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            var client = new CloudApiClient("http://127.0.0.1:" + server.getAddress().getPort(), "v23.0", JsonMapper.builder().build());
            var creds = new CloudApiCredentials(UUID.randomUUID(), "1481502268378522", "1468466028706362", "EAAtoken", "secret");
            assertEquals("Tienda", client.phoneNumber(creds).verifiedName());
            assertEquals("hola", client.templates(creds).get(0).name());
            assertDoesNotThrow(() -> client.subscribeApp(creds));
        } finally {
            server.stop(0);
        }
    }

    /** Como Evolution API (socket.io en el mismo puerto): corta cualquier petición que pida "Upgrade". */
    @Test
    void plainHttpServersThatDropUpgradeRequestsStillAnswer() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            Thread thread = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (Socket s = socket.accept()) {
                        var in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                        boolean upgrade = false;
                        for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine())
                            if (line.toLowerCase().startsWith("upgrade:")) upgrade = true;
                        if (upgrade) continue;
                        String body = "{\"instance\":{\"instanceName\":\"tienda-x\",\"state\":\"open\"}}";
                        s.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length()
                                + "\r\nConnection: close\r\n\r\n" + body).getBytes(StandardCharsets.US_ASCII));
                    } catch (Exception ignored) {
                        // socket cerrado al terminar la prueba
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
            var evolution = new EvolutionApiClient("http://127.0.0.1:" + socket.getLocalPort(), "key");
            assertEquals("CONNECTED", evolution.state("tienda-x"));
        }
    }
}
