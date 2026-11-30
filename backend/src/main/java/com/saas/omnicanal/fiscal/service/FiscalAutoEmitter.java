package com.saas.omnicanal.fiscal.service;

import com.saas.omnicanal.fiscal.repository.FiscalDocumentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Emisión automática: en las tiendas que la activaron, numera y envía a Nubefact los comprobantes pendientes de ventas
 * recién concretadas (POS o web). Cada comprobante se intenta solo una vez; si falla queda pendiente con el motivo
 * para emitirlo con los botones de la bandeja Comprobantes.
 */
@Component
public class FiscalAutoEmitter {
    private static final Logger log = LoggerFactory.getLogger(FiscalAutoEmitter.class);
    private final FiscalDocumentRepository documents;
    private final FiscalEmissionService emission;
    private final TransactionTemplate tx;

    FiscalAutoEmitter(FiscalDocumentRepository documents, FiscalEmissionService emission, TransactionTemplate tx) {
        this.documents = documents;
        this.emission = emission;
        this.tx = tx;
    }

    @Scheduled(fixedDelayString = "${fiscal.auto-emit-delay-ms:15000}", initialDelayString = "${fiscal.auto-emit-initial-delay-ms:45000}")
    public void tick() {
        runOnce();
    }

    /** Devuelve cuántos comprobantes quedaron aceptados por SUNAT en esta pasada. */
    public int runOnce() {
        var due = tx.execute(s -> documents.claimAutoDue(20));
        int accepted = 0;
        for (var d : due == null ? java.util.List.<FiscalDocumentRepository.Due>of() : due) {
            try {
                if ("ACCEPTED".equals(emission.emitAutomatically(d.tenant(), d.document()))) accepted++;
            } catch (RuntimeException e) {
                log.warn("Emisión automática fallida para {} / {}: {}", d.tenant(), d.document(), e.getMessage());
            }
        }
        return accepted;
    }
}
