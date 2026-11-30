package com.saas.omnicanal.fiscal.service;

import com.saas.omnicanal.fiscal.repository.FiscalDocumentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Consulta en segundo plano los comprobantes enviados sin resultado (respuesta perdida o SUNAT lenta), de ambos canales.
 * Espera creciente entre consultas y como máximo 10 intentos; después queda para revisión manual.
 * Nunca reenvía un comprobante: reenviar podría duplicar un documento que SUNAT sí recibió.
 */
@Component
public class FiscalReconciler {
    private static final Logger log = LoggerFactory.getLogger(FiscalReconciler.class);
    private final FiscalDocumentRepository documents;
    private final FiscalEmissionService emission;
    private final TransactionTemplate tx;

    FiscalReconciler(FiscalDocumentRepository documents, FiscalEmissionService emission, TransactionTemplate tx) {
        this.documents = documents;
        this.emission = emission;
        this.tx = tx;
    }

    @Scheduled(fixedDelayString = "${fiscal.reconcile-delay-ms:60000}", initialDelayString = "${fiscal.reconcile-initial-delay-ms:90000}")
    public void tick() {
        runOnce();
    }

    public int runOnce() {
        var due = tx.execute(s -> documents.claimReconcileDue(20));
        int resolved = 0;
        for (var d : due == null ? java.util.List.<FiscalDocumentRepository.Due>of() : due) {
            try {
                if (!"SUBMITTED".equals(emission.reconcile(d.tenant(), d.document()).status())) resolved++;
            } catch (RuntimeException e) {
                log.info("Conciliación pendiente para {} / {}: {}", d.tenant(), d.document(), e.getMessage());
            }
        }
        return resolved;
    }
}
