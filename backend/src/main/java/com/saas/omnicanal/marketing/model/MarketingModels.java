package com.saas.omnicanal.marketing.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public final class MarketingModels {
    private MarketingModels() {}

    public enum Channel { EMAIL, WHATSAPP }

    /**
     * A quién va la campaña.
     * <ul>
     * <li>{@code audience} CONTACTS (por defecto): contactos con consentimiento para el canal. {@code buyers}: ANY (todos),
     * BUYERS (compraron al menos una vez pagado) o NON_BUYERS (nunca pagaron).</li>
     * <li>{@code audience} CHATS (solo WhatsApp): personas que escribieron a la tienda, filtradas por el estado del chat
     * ({@code chatStatus}: ANY, OPEN, ESCALATED, CLOSED o NOT_CLOSED) y por la fecha de su último mensaje.</li>
     * </ul>
     */
    public record Segment(String buyers, Integer lastOrderWithinDays, Integer noOrderForDays, BigDecimal minSpent,
                          String audience, String chatStatus, Instant lastMessageAfter, Instant lastMessageBefore,
                          Integer lastMessageWithinHours, Integer noMessageForDays) {
        public static Segment all() {
            return new Segment("ANY", null, null, null, "CONTACTS", null, null, null, null, null);
        }

        public boolean chats() {
            return "CHATS".equals(audience);
        }
    }

    public record Stats(long total, long pending, long sent, long failed, long skipped) {}

    public record Campaign(UUID id, String name, Channel channel, Segment segment, String subject, String body,
                           String templateName, String templateLang, String status, String createdBy, Instant createdAt,
                           Instant startedAt, Instant finishedAt, long revision, Stats stats) {
        /** WhatsApp con texto libre: solo para chats dentro de la ventana de 24 horas. */
        public boolean freeText() {
            return channel == Channel.WHATSAPP && templateName == null && body != null;
        }
    }

    public record Recipient(UUID tenant, UUID campaign, UUID contact, String destination, String name, String unsubscribeToken) {}

    /** Destinatario de una campaña a chats: la conversación, con su número si se conoce. */
    public record ChatRecipient(UUID tenant, UUID campaign, String chat, String phone, String name) {}

    public record AbandonedSettings(boolean enabled, int delayMinutes, String templateName, String templateLang, long revision) {}

    public record AbandonedCart(UUID tenant, UUID reservation, String phone, String name) {}

    public record Preferences(String storeName, String email, boolean emailOptIn, boolean whatsappOptIn) {}
}
