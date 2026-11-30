package com.saas.omnicanal.fiscal.service;

import com.saas.omnicanal.fiscal.repository.FiscalDocumentRepository;
import com.saas.omnicanal.subscription.model.Entitlements;
import com.saas.omnicanal.subscription.service.EntitlementService;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/**
 * Numeración, envío y conciliación de comprobantes con el {@link InvoiceProvider} de la tienda (Nubefact), sin importar
 * si vienen de la tienda física o de la virtual. El envío se reclama antes de llamar al proveedor: una respuesta perdida
 * nunca provoca un reenvío automático; el estado se resuelve consultando. Solo se permite reenviar cuando el proveedor
 * confirma que el comprobante no se generó (credenciales o datos inválidos).
 */
@Service
public class FiscalEmissionService {
    private final FiscalDocumentRepository documents;
    private final TransactionTemplate tx;
    private final InvoiceProvider provider;
    private final BillingAccountService accounts;
    private final EntitlementService entitlements;

    FiscalEmissionService(FiscalDocumentRepository documents, TransactionTemplate tx, InvoiceProvider provider,
                          BillingAccountService accounts, EntitlementService entitlements) {
        this.documents = documents;
        this.tx = tx;
        this.provider = provider;
        this.accounts = accounts;
        this.entitlements = entitlements;
    }

    public record Numbered(String series, int number) {}
    public record Result(String status) {}

    /** Asigna el correlativo de la serie de la tienda. Cuenta para la cuota mensual de comprobantes del plan. */
    public Numbered number(UUID store, UUID id) {
        return tx.execute(t -> {
            var pending = documents.lockPending(store, id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "No existe un comprobante pendiente con ese código."));
            if (pending.number() != null) return new Numbered(pending.series(), pending.number());
            var issuer = documents.lockIssuer(store).orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                    "Guarda los datos del emisor y conecta tu cuenta de Nubefact en Facturación."));
            entitlements.requireQuota(store, Entitlements.FISCAL_DOCUMENTS_MONTHLY, documents.numberedThisMonth(store), 1);
            String series = "FACTURA".equals(pending.kind()) ? issuer.invoiceSeries() : issuer.receiptSeries();
            int number = documents.nextNumber(issuer.ruc(), series).orElseThrow(() -> new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "La serie " + series + " agotó sus correlativos."));
            documents.assignNumber(store, id, issuer.ruc(), series, number);
            return new Numbered(series, number);
        });
    }

    public Result send(UUID store, UUID id) {
        var saved = documents.emission(store, id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "No existe ese comprobante."));
        if (!"PENDING".equals(saved.status())) return new Result(saved.status());
        if (saved.number() == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "Asigna primero el número del comprobante.");
        var active = accounts.active(store);
        var document = NubefactDocumentMapper.document(saved, documents.lines(store, id));
        // Se confirma antes de enviar: una caída o una respuesta perdida nunca permite un reenvío automático.
        boolean claimed = Boolean.TRUE.equals(tx.execute(t -> documents.claimSubmission(store, id, active.environment())));
        if (!claimed) return new Result(documents.status(store, id).orElseThrow());
        JsonNode reply;
        try {
            reply = provider.send(active.credentials(), document);
        } catch (InvoiceProvider.ProviderException ex) {
            documents.saveError(store, id, ex.code(), ex.getMessage(), ex.httpStatus());
            if (ex.credentials()) accounts.markError(store, ex.getMessage());
            if (ex.notCreated()) {
                // Nubefact confirmó que no lo generó: se puede corregir y volver a enviar con el mismo número.
                documents.backToPending(store, id);
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, ex.getMessage());
            }
            return new Result("SUBMITTED");
        }
        return store(store, id, reply);
    }

    /** Numera y envía sin intervención (emisión automática). Los errores quedan en el comprobante para verlos en la bandeja. */
    public String emitAutomatically(UUID store, UUID id) {
        try {
            number(store, id);
            return send(store, id).status();
        } catch (ResponseStatusException ex) {
            documents.setLastError(store, id, "Emisión automática: " + (ex.getReason() == null ? "no se pudo emitir." : ex.getReason()));
            return documents.status(store, id).orElse("PENDING");
        }
    }

    public Result reconcile(UUID store, UUID id) {
        var attempt = documents.emission(store, id).filter(FiscalDocumentRepository.Emission::submitted)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Este comprobante aún no se envió."));
        if (!"SUBMITTED".equals(attempt.status())) return new Result(attempt.status());
        var active = accounts.active(store);
        JsonNode reply;
        try {
            reply = provider.status(active.credentials(), NubefactDocumentMapper.type(attempt.kind()), attempt.series(), attempt.number());
        } catch (InvoiceProvider.ProviderException ex) {
            if (ex.credentials()) accounts.markError(store, ex.getMessage());
            // 24: Nubefact no lo tiene. No llegó a generarse, así que puede volver a enviarse.
            if ("24".equals(ex.code())) {
                tx.executeWithoutResult(t -> {
                    if ("SUBMITTED".equals(documents.lockStatus(store, id))) documents.backToPending(store, id);
                });
                return new Result(documents.status(store, id).orElseThrow());
            }
            throw new ResponseStatusException(ex.notCreated() ? HttpStatus.UNPROCESSABLE_ENTITY : HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }
        return store(store, id, reply);
    }

    /** ACCEPTED/REJECTED solo con respuesta de SUNAT; cualquier otra cosa queda enviada para consultarla luego. */
    static String outcome(JsonNode reply) {
        if (reply.path("aceptada_por_sunat").asBoolean(false)) return "ACCEPTED";
        String code = reply.path("sunat_responsecode").asText("").strip();
        if (!code.isEmpty() && !code.equals("0")) return "REJECTED";
        return "SUBMITTED";
    }

    private Result store(UUID store, UUID id, JsonNode reply) {
        String outcome = outcome(reply);
        return tx.execute(t -> {
            String current = documents.lockStatus(store, id);
            documents.saveReply(store, id, reply.toString());
            if (!"SUBMITTED".equals(current)) return new Result(current);
            if (!"SUBMITTED".equals(outcome)) documents.setStatus(store, id, outcome);
            return new Result(outcome);
        });
    }
}
