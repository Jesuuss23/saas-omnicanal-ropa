package com.saas.omnicanal.fiscal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.saas.omnicanal.fiscal.service.BillingAccountService;
import com.saas.omnicanal.fiscal.service.FiscalAutoEmitter;
import com.saas.omnicanal.fiscal.service.FiscalDocumentService;
import com.saas.omnicanal.fiscal.service.InvoiceProvider;
import com.saas.omnicanal.payments.repository.OrderPaymentRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** Facturación unificada: pedidos web con boleta o factura, línea de delivery, emisión automática y cuota mensual. */
@SpringBootTest
@AutoConfigureMockMvc
class UnifiedBillingTests {
    static final String URL = "https://api.nubefact.com/api/v1/abc-123", TOKEN = "tok_0123456789abcdefghijXYZ";

    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;
    @Autowired TransactionTemplate tx;
    @Autowired BillingAccountService accounts;
    @Autowired FiscalDocumentService documents;
    @Autowired FiscalAutoEmitter autoEmitter;
    @Autowired OrderPaymentRepository payments;
    @MockitoBean InvoiceProvider provider;

    @Test
    void paidWebOrderGetsAnonymousReceiptWithDeliveryLineAndIsEmittedAutomatically() throws Exception {
        UUID store = connected();
        accounts.setAutoEmit(store, true);
        var order = webOrder(store, new BigDecimal("100.00"), new BigDecimal("12.50"));
        pay(store, order);

        UUID doc = db.queryForObject("SELECT id FROM fiscal_document WHERE tenant_id=? AND web_order_id=?", UUID.class, store, order.id());
        assertEquals(new BigDecimal("112.50"), db.queryForObject("SELECT total FROM fiscal_document WHERE id=?", BigDecimal.class, doc),
                "el comprobante suma prendas y delivery: lo mismo que se cobró");

        when(provider.send(any(), anyMap())).thenReturn(json.readTree("""
                {"aceptada_por_sunat":true,"sunat_responsecode":"0","enlace_del_pdf":"https://www.nubefact.com/cpe/web.pdf"}
                """));
        assertEquals(1, autoEmitter.runOnce());
        assertEquals(0, autoEmitter.runOnce(), "cada comprobante se intenta emitir solo una vez");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> body = (ArgumentCaptor<Map<String, Object>>) (Object) ArgumentCaptor.forClass(Map.class);
        verify(provider, times(1)).send(any(), body.capture());
        assertEquals("CLIENTE VARIOS", body.getValue().get("cliente_denominacion"));
        assertEquals(new BigDecimal("112.50"), body.getValue().get("total"));
        @SuppressWarnings("unchecked")
        var items = (List<Map<String, Object>>) body.getValue().get("items");
        assertEquals(2, items.size());
        assertEquals("ZZ", items.get(1).get("unidad_de_medida"));
        assertEquals("DELIVERY", items.get(1).get("codigo"));
        assertEquals(order.sku(), items.get(0).get("codigo"), "el SKU de la prenda llega como código del ítem");

        mvc.perform(get("/api/owner/stores/{s}/billing/documents?channel=WEB", store).with(owner(store)))
                .andExpect(jsonPath("$.documents[0].channel").value("WEB"))
                .andExpect(jsonPath("$.documents[0].status").value("ACCEPTED"))
                .andExpect(jsonPath("$.documents[0].environment").value("BETA"));
        mvc.perform(get("/api/owner/stores/{s}/web-orders", store).with(owner(store)))
                .andExpect(jsonPath("$.orders[0].receipt.status").value("ACCEPTED"));
    }

    @Test
    void checkoutAsksForTheBuyerDocumentOver700AndAddressForInvoices() throws Exception {
        UUID store = connected();
        db.update("UPDATE tenant SET pickup_enabled=true, pickup_address='Gamarra 123', pickup_hours='9-18', pickup_revision=1 WHERE id=?", store);
        UUID reservation = reservation(store, new BigDecimal("400.00"));
        String path = "/api/public/stores/{s}/reservation/guest";

        mvc.perform(post(path, store).header("X-Reservation-Key", reservation).contentType("application/json")
                .content("{\"method\":\"PICKUP\",\"pickupRevision\":1}")).andExpect(status().isBadRequest());
        mvc.perform(post(path, store).header("X-Reservation-Key", reservation).contentType("application/json")
                .content("""
                        {"method":"PICKUP","pickupRevision":1,"fiscal":{"kind":"FACTURA","documentType":"RUC","documentNumber":"20123456789","customerName":"Compras SAC"}}
                        """)).andExpect(status().isBadRequest());
        mvc.perform(post(path, store).header("X-Reservation-Key", reservation).contentType("application/json")
                .content("""
                        {"method":"PICKUP","pickupRevision":1,"fiscal":{"kind":"FACTURA","documentType":"RUC","documentNumber":"20123456789",
                         "customerName":"Compras SAC","address":"Av. Arequipa 100, Lima"}}
                        """)).andExpect(status().isOk());

        UUID order = db.queryForObject("SELECT id FROM web_checkout_order WHERE tenant_id=? AND reservation_id=?", UUID.class, store, reservation);
        pay(store, new Order(order, reservation, null));
        var row = db.queryForMap("SELECT kind, buyer_doc_number, buyer_address, channel FROM fiscal_document WHERE tenant_id=? AND web_order_id=?",
                store, order);
        assertEquals("FACTURA", row.get("kind"));
        assertEquals("20123456789", row.get("buyer_doc_number"));
        assertEquals("Av. Arequipa 100, Lima", row.get("buyer_address"));
        assertEquals("WEB", row.get("channel"));
    }

    @Test
    void orderWithoutEnoughDataIsBilledFromThePanelOnce() throws Exception {
        UUID store = connected();
        // El delivery se cotizó después y el total pasó de S/ 700 sin DNI: no se crea la boleta sola.
        var order = webOrder(store, new BigDecimal("690.00"), new BigDecimal("20.00"));
        pay(store, order);
        assertEquals(0, db.queryForObject("SELECT count(*) FROM fiscal_document WHERE tenant_id=?", Integer.class, store));

        String request = """
                {"webOrder":"%s","kind":"BOLETA","documentType":"DNI","documentNumber":"12345678","customerName":"Ana Pérez"}
                """.formatted(order.id());
        mvc.perform(post("/api/owner/stores/{s}/billing/documents", store).with(owner(store)).with(csrf())
                        .contentType("application/json").content(request.replace("12345678", "123")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/owner/stores/{s}/billing/documents", store).with(owner(store)).with(csrf())
                        .contentType("application/json").content(request))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
        mvc.perform(post("/api/owner/stores/{s}/billing/documents", store).with(owner(store)).with(csrf())
                        .contentType("application/json").content(request))
                .andExpect(status().isConflict());
    }

    @Test
    void failedAutomaticEmissionStaysPendingWithTheReasonAndQuotaIsEnforced() throws Exception {
        UUID store = connected();
        accounts.setAutoEmit(store, true);
        when(provider.send(any(), anyMap())).thenThrow(new InvoiceProvider.ProviderException(400, "20", "Nubefact: dato inválido", true, false));
        var first = webOrder(store, new BigDecimal("50.00"), BigDecimal.ZERO);
        pay(store, first);
        assertEquals(0, autoEmitter.runOnce());
        var row = db.queryForMap("SELECT status, last_error FROM fiscal_document WHERE tenant_id=? AND web_order_id=?", store, first.id());
        assertEquals("PENDING", row.get("status"));
        assertTrue(((String) row.get("last_error")).contains("Nubefact: dato inválido"));

        // Cuota mensual del plan: con 1 comprobante numerado y límite 1, el siguiente no se numera.
        db.update("""
                INSERT INTO tenant_entitlement_override(tenant_id,entitlement_key,enabled,limit_value,reason)
                VALUES (?, 'fiscal.documents.monthly', true, 1, 'prueba')
                """, store);
        var second = webOrder(store, new BigDecimal("60.00"), BigDecimal.ZERO);
        pay(store, second);
        UUID doc = db.queryForObject("SELECT id FROM fiscal_document WHERE tenant_id=? AND web_order_id=?", UUID.class, store, second.id());
        mvc.perform(post("/api/owner/stores/{s}/billing/documents/{d}/number", store, doc).with(owner(store)).with(csrf()))
                .andExpect(status().isPaymentRequired());
    }

    record Order(UUID id, UUID reservation, String sku) {}

    private void pay(UUID store, Order order) {
        tx.executeWithoutResult(t -> {
            assertTrue(payments.markPaid(store, order.id(), order.reservation()));
            documents.requestForPaidWebOrder(store, order.id());
        });
    }

    private UUID reservation(UUID store, BigDecimal unitPrice) {
        UUID product = UUID.randomUUID(), variant = UUID.randomUUID(), reservation = UUID.randomUUID();
        db.update("INSERT INTO product(id,tenant_id,name) VALUES (?,?,?)", product, store, "Casaca");
        db.update("""
                INSERT INTO product_variant(id,product_id,tenant_id,sku,size,color,price,stock_physical,stock_reserved)
                VALUES (?,?,?,?,'L','Negro',?,5,2)""", variant, product, store, "CA-" + variant.toString().substring(0, 8), unitPrice);
        db.update("INSERT INTO cart_reservation(tenant_id,id,guest_name,guest_phone,expires_at) VALUES (?,?,'Ana','51987654321',now()+interval '10 minutes')",
                store, reservation);
        db.update("INSERT INTO cart_reservation_line VALUES (?,?,?,2,?)", store, reservation, variant, unitPrice);
        return reservation;
    }

    private Order webOrder(UUID store, BigDecimal merchandise, BigDecimal deliveryFee) {
        UUID reservation = reservation(store, merchandise.divide(BigDecimal.valueOf(2))), order = UUID.randomUUID();
        db.update("""
                INSERT INTO web_checkout_order(tenant_id,id,reservation_id,guest_name,guest_phone,merchandise_total,
                    delivery_method,fulfillment_address,delivery_fee) VALUES (?,?,?,'Ana','51987654321',?,'DELIVERY','Av. Lima 1',?)
                """, store, order, reservation, merchandise, deliveryFee);
        String sku = db.queryForObject("SELECT sku FROM web_order_item WHERE tenant_id=? AND order_id=?", String.class, store, order);
        return new Order(order, reservation, sku);
    }

    private UUID connected() {
        UUID store = UUID.randomUUID();
        db.update("INSERT INTO tenant(id,name) VALUES (?, 'Tienda Unificada')", store);
        db.update("INSERT INTO tenant_subscription(tenant_id,plan_code,status,trial_ends_at) VALUES (?, 'TRIAL', 'TRIAL', now() + interval '5 days')", store);
        String ruc = "20" + String.format("%09d", Math.abs(store.getMostSignificantBits() % 1_000_000_000L));
        db.update("INSERT INTO tenant_fiscal_issuer(tenant_id,ruc,legal_name,address,ubigeo,revision) VALUES (?,?,'Tienda SAC','Av. Lima 1','150101',1)", store, ruc);
        accounts.connect(store, new BillingAccountService.Input(URL, TOKEN, "beta", "fff1", "bbb1"));
        return store;
    }

    private static RequestPostProcessor owner(UUID store) {
        return SecurityMockMvcRequestPostProcessors.user(store.toString()).roles("OWNER");
    }

    private static RequestPostProcessor csrf() {
        return SecurityMockMvcRequestPostProcessors.csrf();
    }
}
