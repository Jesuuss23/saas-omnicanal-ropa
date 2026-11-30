package com.saas.omnicanal.fiscal.service;

import com.saas.omnicanal.fiscal.model.FiscalBuyer;
import com.saas.omnicanal.fiscal.repository.FiscalDocumentRepository;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Alta del comprobante cuando una venta se concreta, en la tienda física (al cobrar en el POS) o en la virtual
 * (cuando el pedido queda pagado). Las reglas fiscales son las mismas en ambos canales ({@link FiscalBuyer}).
 */
@Service
public class FiscalDocumentService {
    /** Autor de los comprobantes que se piden solos al pagarse un pedido web. */
    public static final String WEB_CHECKOUT = "tienda virtual";

    private final FiscalDocumentRepository documents;

    public FiscalDocumentService(FiscalDocumentRepository documents) {
        this.documents = documents;
    }

    public record Requested(UUID id, String status) {}

    /** Comprobante de una venta POS recién registrada (misma transacción que la venta). */
    @Transactional(propagation = Propagation.MANDATORY)
    public Requested requestForPosSale(UUID store, UUID sale, FiscalBuyer buyer, String by) {
        var source = documents.posSale(store, sale).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        buyer.validateFor(source.total(), false);
        UUID id = documents.insert(store, source, buyer, by).orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
        return new Requested(id, "PENDING");
    }

    /** Lo que se pidió para una venta POS, para reconocer un reintento del mismo cobro. */
    public Optional<FiscalDocumentRepository.Existing> forPosSale(UUID store, UUID sale) {
        return documents.forPosSale(store, sale);
    }

    /**
     * Al pagarse un pedido web: boleta «Cliente varios» si el comprador no pidió comprobante y el total no pasa de S/ 700,
     * o el comprobante con los datos que dejó en el checkout. Si los datos no alcanzan (por ejemplo, el delivery cotizado
     * después subió el total sobre S/ 700) no se crea nada: la tienda lo emite desde el panel con los datos del comprador.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> requestForPaidWebOrder(UUID store, UUID order) {
        var web = documents.webOrder(store, order).orElse(null);
        if (web == null || !"PAID".equals(web.status()) || documents.existsForWebOrder(store, order)) return Optional.empty();
        FiscalBuyer buyer = web.buyer() == null ? FiscalBuyer.anonymousReceipt() : web.buyer();
        if (buyer.problemFor(web.source().total(), true) != null) return Optional.empty();
        return documents.insert(store, web.source(), buyer, WEB_CHECKOUT);
    }

    /** Comprobante pedido desde el panel para un pedido web ya pagado que aún no tiene uno. */
    @Transactional
    public Requested requestForWebOrder(UUID store, UUID order, FiscalBuyer buyer, String by) {
        var web = documents.webOrder(store, order).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!"PAID".equals(web.status()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Solo se emite comprobante de pedidos pagados.");
        buyer.validateFor(web.source().total(), true);
        UUID id = documents.insert(store, web.source(), buyer, by)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Este pedido ya tiene comprobante."));
        return new Requested(id, "PENDING");
    }
}
