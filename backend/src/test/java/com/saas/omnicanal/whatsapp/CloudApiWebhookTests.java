package com.saas.omnicanal.whatsapp;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

import com.saas.omnicanal.shared.crypto.Hmac;
import com.saas.omnicanal.whatsapp.model.WhatsAppProvider;
import com.saas.omnicanal.whatsapp.repository.WhatsAppChannelSettingRepository;
import com.saas.omnicanal.whatsapp.service.CloudApiClient;
import com.saas.omnicanal.whatsapp.service.CloudApiService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CloudApiWebhookTests {
    static final String APP_SECRET = "test-app-secret-" + UUID.randomUUID();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry props) {
        props.add("SECRETS_ENCRYPTION_KEY", () -> "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired CloudApiService cloud;
    @Autowired WhatsAppChannelSettingRepository channels;
    @MockitoBean CloudApiClient client;

    UUID store;
    String phoneNumberId;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() {
        store = UUID.randomUUID();
        phoneNumberId = String.valueOf(System.nanoTime());
        db.update("INSERT INTO tenant(id,name) VALUES (?,?)", store, "Tienda Cloud");
        cloud.save(store, new CloudApiService.CredentialsInput(phoneNumberId, "998877665544", "EAAtoken", APP_SECRET, 0));
    }

    @Test
    void secretsAreStoredEncryptedAndNeverExposed() {
        byte[] stored = db.queryForObject("SELECT access_token_ciphertext FROM whatsapp_cloud_credential WHERE tenant_id=?",
                byte[].class, store);
        assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains("EAAtoken"));
        var channel = cloud.channel(store);
        assertTrue(channel.accessTokenConfigured());
        assertTrue(channel.appSecretConfigured());
        assertEquals("EAAtoken", cloud.credentials(store).orElseThrow().accessToken());
    }

    @Test
    void metaVerificationHandshakeRequiresTheStoreVerifyToken() throws Exception {
        String base = "/api/webhooks/whatsapp-cloud/" + store + "?hub.mode=subscribe&hub.challenge=12345&hub.verify_token=";
        var ok = get(base + cloud.verifyToken(store));
        assertEquals(200, ok.statusCode());
        assertEquals("12345", ok.body());
        assertEquals(403, get(base + "otro").statusCode());
    }

    @Test
    void signedMessagesAreStoredOnceAndRoutedByPhoneNumberId() throws Exception {
        String body = """
                {"object":"whatsapp_business_account","entry":[{"id":"1","changes":[{"field":"messages","value":{
                  "messaging_product":"whatsapp","metadata":{"display_phone_number":"51999","phone_number_id":"%s"},
                  "messages":[{"from":"51987654321","id":"wamid.TEST1","timestamp":"1","type":"text","text":{"body":"Hola, ¿tienen talla M?"}}]
                }}]}]}""".formatted(phoneNumberId);
        String signature = "sha256=" + Hmac.sha256Hex(APP_SECRET, body.getBytes(StandardCharsets.UTF_8));

        assertEquals(401, post(body, "sha256=00").statusCode());
        assertEquals(401, post(body, null).statusCode());
        var first = post(body, signature);
        assertEquals(200, first.statusCode());
        assertTrue(first.body().contains("\"inserted\":1"));
        assertTrue(post(body, signature).body().contains("\"inserted\":0"), "reintento de Meta no duplica");

        String provider = db.queryForObject("""
                SELECT provider FROM whatsapp_inbound_message WHERE tenant_id=? AND chat_id='51987654321@s.whatsapp.net'
                """, String.class, store);
        assertEquals("CLOUD_API", provider);

        String foreign = body.replace(phoneNumberId, "123450000");
        var ignored = post(foreign, "sha256=" + Hmac.sha256Hex(APP_SECRET, foreign.getBytes(StandardCharsets.UTF_8)));
        assertTrue(ignored.body().contains("\"inserted\":0"));

        var channel = cloud.channel(store);
        assertNotNull(channel.webhookLastReceivedAt(), "el panel muestra cuándo llegó el último webhook");
        assertTrue(channel.webhookLastError().contains("123450000"), "el panel explica que llegó otro phone_number_id");
    }

    @Test
    void rejectedWebhooksLeaveAReasonForTheOwner() throws Exception {
        String body = """
                {"object":"whatsapp_business_account","entry":[]}""";
        assertEquals(401, post(body, "sha256=00").statusCode());
        assertTrue(cloud.channel(store).webhookLastError().contains("firma"));

        UUID other = UUID.randomUUID();
        db.update("INSERT INTO tenant(id,name) VALUES (?,?)", other, "Sin secreto");
        cloud.save(other, new CloudApiService.CredentialsInput(String.valueOf(System.nanoTime()), "998877665544", "EAAtoken", null, 0));
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/webhooks/whatsapp-cloud/" + other))
                .header("Content-Type", "application/json").header("X-Hub-Signature-256", "sha256=00")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        assertEquals(401, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertTrue(cloud.channel(other).webhookLastError().contains("clave secreta"));
    }

    @Test
    void verificationSubscribesTheAppSyncsTemplatesAndSwitchesTheInbox() {
        var creds = cloud.credentials(store).orElseThrow();
        when(client.phoneNumber(any())).thenReturn(new CloudApiClient.PhoneNumber("+51 999", "Tienda", "GREEN"));
        when(client.templates(any())).thenReturn(List.of(new CloudApiClient.Template("1", "hola", "es", "UTILITY", "APPROVED",
                "[{\"type\":\"BODY\",\"text\":\"Hola {{1}}\"}]")));

        var channel = cloud.verify(store);

        verify(client).subscribeApp(argThat(c -> c.wabaId().equals(creds.wabaId())));
        assertEquals("VERIFIED", channel.status());
        assertNotNull(channel.webhookSubscribedAt());
        assertNull(channel.webhookSubscribeError());
        assertEquals(1, cloud.templates(store).size());
        assertEquals(1, cloud.templates(store).get(0).bodyParameters());
        assertEquals(WhatsAppProvider.CLOUD_API, channels.activeProvider(store));
    }

    @Test
    void aFailedSubscriptionIsShownButDoesNotBlockVerification() {
        when(client.phoneNumber(any())).thenReturn(new CloudApiClient.PhoneNumber("+51 999", "Tienda", "GREEN"));
        doThrow(new CloudApiClient.GraphException(403, "(#200) Permissions error")).when(client).subscribeApp(any());

        var channel = cloud.verify(store);

        assertEquals("VERIFIED", channel.status());
        assertNull(channel.webhookSubscribedAt());
        assertEquals("(#200) Permissions error", channel.webhookSubscribeError());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String body, String signature) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/webhooks/whatsapp-cloud/" + store))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (signature != null) request.header("X-Hub-Signature-256", signature);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
