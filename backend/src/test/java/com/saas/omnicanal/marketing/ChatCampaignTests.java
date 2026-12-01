package com.saas.omnicanal.marketing;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.saas.omnicanal.marketing.model.MarketingModels.Channel;
import com.saas.omnicanal.marketing.model.MarketingModels.Segment;
import com.saas.omnicanal.marketing.service.CampaignWorker;
import com.saas.omnicanal.marketing.service.MarketingService;
import com.saas.omnicanal.marketing.service.MarketingService.Draft;
import com.saas.omnicanal.whatsapp.model.SendResult;
import com.saas.omnicanal.whatsapp.model.WhatsAppProvider;
import com.saas.omnicanal.whatsapp.repository.WhatsAppChannelSettingRepository;
import com.saas.omnicanal.whatsapp.service.CloudApiClient;
import com.saas.omnicanal.whatsapp.service.CloudApiService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

/** Campañas de WhatsApp a quienes escribieron: filtros por estado y fecha, y texto libre solo dentro de 24 horas. */
@SpringBootTest
class ChatCampaignTests {
    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry props) {
        props.add("SECRETS_ENCRYPTION_KEY", () -> "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
    }

    @Autowired JdbcTemplate db;
    @Autowired MarketingService marketing;
    @Autowired CampaignWorker worker;
    @Autowired CloudApiService cloud;
    @Autowired WhatsAppChannelSettingRepository channels;
    @MockitoBean CloudApiClient client;

    UUID store;
    String recent, older, escalated, lid, unsubscribed;

    @BeforeEach
    void setUp() {
        store = UUID.randomUUID();
        db.update("INSERT INTO tenant(id,name) VALUES (?, 'Tienda Chats')", store);
        db.update("INSERT INTO tenant_subscription(tenant_id,plan_code,status,trial_ends_at) VALUES (?, 'TRIAL', 'TRIAL', now() + interval '5 days')", store);
        db.update("INSERT INTO tenant_entitlement_override(tenant_id,entitlement_key,enabled,limit_value,reason) VALUES (?, 'campaigns.whatsapp', true, 100, 'prueba')", store);
        cloud.save(store, new CloudApiService.CredentialsInput(String.valueOf(System.nanoTime()), "998877665544", "EAAtoken", "secret", 0));
        channels.setActiveProvider(store, WhatsAppProvider.CLOUD_API);
        long n = System.nanoTime() % 1_000_000_000L;
        recent = chat("519" + (10_000_000 + n % 9_000_000) + "@s.whatsapp.net", 1, "OPEN");
        older = chat("519" + (20_000_000 + n % 9_000_000) + "@s.whatsapp.net", 72, "CLOSED");
        escalated = chat("519" + (30_000_000 + n % 9_000_000) + "@s.whatsapp.net", 10, "ESCALATED");
        lid = chat((100_000_000_000L + n) + "@lid", 2, "OPEN");
        unsubscribed = chat("519" + (40_000_000 + n % 9_000_000) + "@s.whatsapp.net", 1, "OPEN");
        db.update("INSERT INTO contact(tenant_id,full_name,phone,unsubscribed_at) VALUES (?,?,?,now())", store, "Baja", unsubscribed.split("@")[0]);
        db.update("INSERT INTO contact(tenant_id,full_name,phone) VALUES (?,?,?)", store, "Rosa Pérez", older.split("@")[0]);
    }

    @Test
    void filtersByChatStatusAndLastMessageDate() {
        // Con plantilla hace falta el número: el chat @lid no entra, y nunca quien se dio de baja.
        assertEquals(3, count(chats("ANY", null, null, null, null), false));
        assertEquals(2, count(chats("NOT_CLOSED", null, null, null, null), false));
        assertEquals(1, count(chats("ESCALATED", null, null, null, null), false));
        assertEquals(1, count(chats("CLOSED", null, null, null, null), false));
        assertEquals(2, count(chats("ANY", null, null, 24, null), false), "escribieron en las últimas 24 h");
        assertEquals(1, count(chats("ANY", null, null, null, 2), false), "sin escribir hace más de 2 días");
        Instant now = Instant.now();
        assertEquals(1, count(chats("ANY", now.minus(5, ChronoUnit.HOURS), null, null, null), false), "después de");
        assertEquals(2, count(chats("ANY", null, now.minus(5, ChronoUnit.HOURS), null, null), false), "antes de");
        assertEquals(1, count(chats("ANY", now.minus(4, ChronoUnit.DAYS), now.minus(2, ChronoUnit.DAYS), null, null), false), "entre fechas");
        var reversed = assertThrows(ResponseStatusException.class, () -> count(chats("ANY", now, now.minus(1, ChronoUnit.DAYS), null, null), false));
        assertEquals(400, reversed.getStatusCode().value());

        // Texto libre: solo quienes escribieron en las últimas 24 horas (el @lid sí, porque se responde por el chat).
        assertEquals(3, count(chats("ANY", null, null, null, null), true));
        var contacts = assertThrows(ResponseStatusException.class, () -> marketing.preview(store, Channel.WHATSAPP, Segment.all(), true));
        assertEquals(400, contacts.getStatusCode().value());
        var email = assertThrows(ResponseStatusException.class,
                () -> marketing.preview(store, Channel.EMAIL, chats("ANY", null, null, null, null), false));
        assertEquals(400, email.getStatusCode().value());
    }

    @Test
    void freeTextGoesOnlyToChatsInsideThe24HourWindow() {
        when(client.sendText(any(), anyString(), anyString())).thenReturn(SendResult.accepted("wamid.1"));
        var bad = assertThrows(ResponseStatusException.class, () -> marketing.create(store,
                new Draft("Texto", Channel.WHATSAPP, Segment.all(), null, "Hola", null, null), "dueno@test"));
        assertEquals(400, bad.getStatusCode().value(), "texto libre a contactos no se permite");

        var draft = marketing.create(store, new Draft("Seguimiento", Channel.WHATSAPP, chats("ANY", null, null, null, null), null,
                "¡Hola! Ya llegaron las tallas que buscabas.", null, null), "dueno@test");
        var launched = marketing.launch(store, draft.id(), draft.revision());
        assertEquals(3, launched.stats().total());

        // El escalado sale de la ventana antes de que pase el trabajador: se omite.
        db.update("UPDATE conversation SET last_inbound_at = now() - interval '30 hours' WHERE tenant_id=? AND chat_id=?", store, escalated);
        while (worker.drainChatsOnce() > 0) { /* vacía la cola */ }

        var done = marketing.overview(store).campaigns().get(0);
        assertEquals("SENT", done.status());
        assertEquals(1, done.stats().sent());
        assertEquals(1, done.stats().skipped());
        assertEquals(1, done.stats().failed(), "Cloud API no responde chats @lid");
        verify(client).sendText(any(), eq(recent.split("@")[0]), eq("¡Hola! Ya llegaron las tallas que buscabas."));
        assertEquals("ACCEPTED", db.queryForObject("SELECT status FROM whatsapp_manual_reply WHERE tenant_id=? AND chat_id=?",
                String.class, store, recent), "queda en el historial de la bandeja");
        assertEquals(1, marketing.overview(store).whatsapp().usedThisMonth());
    }

    @Test
    void templateCampaignToOlderChatsUsesThePhoneAndContactName() {
        db.update("INSERT INTO whatsapp_cloud_template(tenant_id,template_id,name,language,category,status,components) VALUES (?,?,?,?,?,?,CAST(? AS jsonb))",
                store, "t1", "vuelve", "es", "MARKETING", "APPROVED", "[{\"type\":\"BODY\",\"text\":\"Hola {{1}}, te extrañamos\"}]");
        when(client.sendTemplate(any(), anyString(), anyString(), anyString(), anyList())).thenReturn(SendResult.accepted("wamid.2"));
        var draft = marketing.create(store, new Draft("Reactivar", Channel.WHATSAPP, chats("CLOSED", null, null, null, 2), null,
                null, "vuelve", "es"), "dueno@test");
        marketing.launch(store, draft.id(), draft.revision());
        while (worker.drainChatsOnce() > 0) { /* vacía la cola */ }
        verify(client).sendTemplate(any(), eq(older.split("@")[0]), eq("vuelve"), eq("es"), eq(java.util.List.of("Rosa")));
        assertEquals(1, marketing.overview(store).campaigns().get(0).stats().sent());
    }

    private long count(Segment s, boolean freeText) {
        return marketing.preview(store, Channel.WHATSAPP, s, freeText).recipients();
    }

    private static Segment chats(String status, Instant after, Instant before, Integer withinHours, Integer noMessageDays) {
        return new Segment(null, null, null, null, "CHATS", status, after, before, withinHours, noMessageDays);
    }

    private String chat(String chat, int hoursAgo, String status) {
        db.update("INSERT INTO whatsapp_inbound_message(tenant_id,chat_id,message_id,body,received_at) VALUES (?,?,?,?, now() - make_interval(hours => ?))",
                store, chat, "m-" + UUID.randomUUID(), "Hola", hoursAgo);
        db.update("""
                INSERT INTO conversation(tenant_id,chat_id,status,last_inbound_at,escalated_at)
                VALUES (?,?,?, now() - make_interval(hours => ?), CASE WHEN ? = 'ESCALATED' THEN now() END)
                """, store, chat, status, hoursAgo, status);
        return chat;
    }
}
