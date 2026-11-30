package com.saas.omnicanal.whatsapp.service;

import com.saas.omnicanal.whatsapp.repository.WhatsAppChannelSettingRepository;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

/** Conexión rápida por QR con Evolution API: vincular instancia y activar el webhook del inbox. */
@Service
public class EvolutionConnectionService {
    /** {@code checkedAt}: cuándo se consultó el estado a Evolution. */
    public record Connection(String state, String qr, java.time.Instant checkedAt) {
        public Connection(String state, String qr) {
            this(state, qr, java.time.Instant.now());
        }
    }

    private final EvolutionApiClient evolution;
    private final WhatsAppChannelSettingRepository channels;
    private final EvolutionWebhookService webhooks;
    private final String callbackBase;

    public EvolutionConnectionService(EvolutionApiClient evolution, WhatsAppChannelSettingRepository channels,
                                      EvolutionWebhookService webhooks,
                                      @Value("${EVOLUTION_CALLBACK_BASE_URL:${PUBLIC_API_BASE_URL:}}") String callbackBase) {
        this.evolution = evolution;
        this.channels = channels;
        this.webhooks = webhooks;
        this.callbackBase = callbackBase.replaceAll("/+$", "");
    }

    /** Error de red o de Evolution: registra la causa real y la incluye en el mensaje del panel. */
    static ResponseStatusException unreachable(RestClientException ex) {
        Throwable cause = ex.getMostSpecificCause();
        org.slf4j.LoggerFactory.getLogger(EvolutionConnectionService.class)
                .warn("Evolution API: la llamada falló: {}", cause.toString(), ex);
        String detail = cause.getMessage() == null || cause.getMessage().isBlank() ? cause.getClass().getSimpleName() : cause.getMessage();
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "No se pudo consultar Evolution API ("
                + (detail.length() > 200 ? detail.substring(0, 200) : detail) + ").", ex);
    }

    private String instance(UUID store) {
        if (!evolution.configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return EvolutionApiClient.instanceName(store);
    }

    /**
     * Consulta en vivo {@code GET /instance/connectionState/{instance}}, guarda el estado en whatsapp_channel_setting y,
     * si está conectada, asigna la instancia a la tienda (por ejemplo, si se vinculó desde Evolution Manager).
     */
    public Connection status(UUID store) {
        String name = instance(store);
        try {
            String state = evolution.state(name);
            remember(store, name, state);
            return new Connection(state, null);
        } catch (RestClientException ex) {
            throw unreachable(ex);
        }
    }

    /** Guarda el estado y, si la instancia (determinística de esta tienda) está abierta, la deja asignada. */
    public void remember(UUID store, String name, String state) {
        channels.saveEvolutionState(store, state);
        if ("CONNECTED".equals(state)) channels.bindEvolutionInstance(store, name);
    }

    public Connection connect(UUID store) {
        String name = instance(store);
        if (!channels.bindEvolutionInstance(store, name)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        try {
            String current = evolution.state(name);
            channels.saveEvolutionState(store, current);
            if ("CONNECTED".equals(current)) return new Connection(current, null);
            if ("UNLINKED".equals(current)) {
                try {
                    String qr = evolution.createInstance(name);
                    if (qr != null) return new Connection("PAIRING", qr);
                } catch (RestClientResponseException conflict) {
                    // Another request may have created our deterministic instance.
                    if ("UNLINKED".equals(evolution.state(name))) throw conflict;
                }
            }
            String qr = evolution.connect(name);
            return new Connection(qr == null ? evolution.state(name) : "PAIRING", qr);
        } catch (RestClientException ex) {
            throw unreachable(ex);
        }
    }

    public void enableInbox(UUID store) {
        String name = instance(store);
        if (callbackBase.isBlank()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        if (!channels.evolutionInstanceBound(store, name)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        try {
            evolution.setWebhook(name, callbackBase + EvolutionWebhookService.ROOT + "/" + store,
                    Map.of(EvolutionWebhookService.HEADER, webhooks.credential(store)));
        } catch (RestClientException ex) {
            throw unreachable(ex);
        }
    }
}
