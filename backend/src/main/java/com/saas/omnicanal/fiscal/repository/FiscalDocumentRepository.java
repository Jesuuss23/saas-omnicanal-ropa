package com.saas.omnicanal.fiscal.repository;

import com.saas.omnicanal.fiscal.model.FiscalBuyer;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** SQL de los comprobantes unificados ({@code fiscal_document}) de la tienda física y la virtual. */
@Repository
public class FiscalDocumentRepository {
    private final JdbcTemplate db;

    public FiscalDocumentRepository(JdbcTemplate db) {
        this.db = db;
    }

    public enum Channel { POS, WEB }
    public enum LineKind { PRODUCT, SERVICE }

    public record Line(LineKind kind, String code, String description, int quantity, BigDecimal unitPrice) {
        public BigDecimal amount() { return unitPrice.multiply(BigDecimal.valueOf(quantity)); }
    }

    /** Venta concretada lista para facturar: total cobrado, fecha y detalle. */
    public record Source(Channel channel, UUID id, LocalDate issueDate, BigDecimal total, UUID contact, List<Line> lines) {}

    // --- Orígenes ---

    public Optional<Source> posSale(UUID tenant, UUID sale) {
        var header = db.query("""
                SELECT (created_at AT TIME ZONE 'America/Lima')::date, total FROM pos_sale WHERE tenant_id=? AND id=?
                """, (rs, n) -> new Object[]{rs.getObject(1, LocalDate.class), rs.getBigDecimal(2)}, tenant, sale);
        if (header.isEmpty()) return Optional.empty();
        var lines = db.query("""
                SELECT sku, name, size, color, quantity, unit_price FROM pos_sale_line
                 WHERE tenant_id=? AND sale_id=? ORDER BY variant_id
                """, (rs, n) -> new Line(LineKind.PRODUCT, rs.getString(1), description(rs), rs.getInt(5), rs.getBigDecimal(6)),
                tenant, sale);
        return Optional.of(new Source(Channel.POS, sale, (LocalDate) header.get(0)[0], (BigDecimal) header.get(0)[1], null, lines));
    }

    /** Datos fiscales que dejó el comprador en el checkout web. */
    public record WebOrder(String status, Source source, FiscalBuyer buyer) {}

    public Optional<WebOrder> webOrder(UUID tenant, UUID order) {
        record Header(String status, LocalDate paidOn, BigDecimal merchandise, BigDecimal fee, UUID contact, FiscalBuyer buyer) {}
        var header = db.query("""
                SELECT status, (paid_at AT TIME ZONE 'America/Lima')::date, merchandise_total,
                       CASE WHEN delivery_method='DELIVERY' AND NOT free_delivery THEN coalesce(delivery_fee,0) ELSE 0 END,
                       contact_id, fiscal_kind, buyer_doc_type, buyer_doc_number, buyer_name, buyer_address
                  FROM web_checkout_order WHERE tenant_id=? AND id=?
                """, (rs, n) -> new Header(rs.getString(1), rs.getObject(2, LocalDate.class), rs.getBigDecimal(3), rs.getBigDecimal(4),
                rs.getObject(5, UUID.class), rs.getString(6) == null ? null : new FiscalBuyer(FiscalBuyer.Kind.valueOf(rs.getString(6)),
                        rs.getString(7) == null ? null : FiscalBuyer.DocumentType.valueOf(rs.getString(7)), rs.getString(8),
                        rs.getString(9), rs.getString(10))), tenant, order).stream().findFirst();
        if (header.isEmpty()) return Optional.empty();
        Header h = header.get();
        var lines = new ArrayList<>(db.query("""
                SELECT sku, name, size, color, quantity, unit_price FROM web_order_item
                 WHERE tenant_id=? AND order_id=? ORDER BY name, size, color, variant_id
                """, (rs, n) -> new Line(LineKind.PRODUCT, rs.getString(1), description(rs), rs.getInt(5), rs.getBigDecimal(6)),
                tenant, order));
        if (h.fee().signum() > 0) lines.add(new Line(LineKind.SERVICE, "DELIVERY", "Servicio de delivery", 1, h.fee()));
        LocalDate issued = h.paidOn() == null ? LocalDate.now(java.time.ZoneId.of("America/Lima")) : h.paidOn();
        return Optional.of(new WebOrder(h.status(),
                new Source(Channel.WEB, order, issued, h.merchandise().add(h.fee()), h.contact(), List.copyOf(lines)), h.buyer()));
    }

    private static String description(ResultSet rs) throws SQLException {
        String color = rs.getString(4);
        return rs.getString(2) + " - talla " + rs.getString(3) + (color == null || color.isBlank() ? "" : " " + color);
    }

    // --- Alta ---

    /** Crea el comprobante pendiente; si la venta ya tiene uno, no hace nada y devuelve vacío. */
    public Optional<UUID> insert(UUID tenant, Source source, FiscalBuyer buyer, String by) {
        String conflict = source.channel() == Channel.POS
                ? "(tenant_id, pos_sale_id) WHERE pos_sale_id IS NOT NULL"
                : "(tenant_id, web_order_id) WHERE web_order_id IS NOT NULL";
        var id = db.query("""
                INSERT INTO fiscal_document(tenant_id, channel, pos_sale_id, web_order_id, kind, buyer_doc_type, buyer_doc_number,
                                            buyer_name, buyer_address, contact_id, issue_date, total, created_by)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT %s DO NOTHING RETURNING id
                """.formatted(conflict), (rs, n) -> rs.getObject(1, UUID.class), tenant, source.channel().name(),
                source.channel() == Channel.POS ? source.id() : null, source.channel() == Channel.WEB ? source.id() : null,
                buyer.kind().name(), buyer.documentType() == null ? null : buyer.documentType().name(), buyer.documentNumber(),
                buyer.name(), buyer.address(), source.contact(), source.issueDate(), source.total(), by == null ? null : left(by, 254))
                .stream().findFirst();
        id.ifPresent(doc -> {
            int no = 1;
            for (Line line : source.lines()) {
                db.update("""
                        INSERT INTO fiscal_document_line(tenant_id, document_id, line_no, kind, code, description, quantity, unit_price)
                        VALUES (?,?,?,?,?,?,?,?)
                        """, tenant, doc, no++, line.kind().name(), left(line.code(), 50), left(line.description(), 250),
                        line.quantity(), line.unitPrice());
            }
        });
        return id;
    }

    public record Existing(UUID id, String status, FiscalBuyer buyer) {}

    public Optional<Existing> forPosSale(UUID tenant, UUID sale) {
        return db.query("""
                SELECT id, status, kind, buyer_doc_type, buyer_doc_number, buyer_name, buyer_address
                  FROM fiscal_document WHERE tenant_id=? AND pos_sale_id=?
                """, (rs, n) -> new Existing(rs.getObject(1, UUID.class), rs.getString(2), buyer(rs, 3)), tenant, sale)
                .stream().findFirst();
    }

    public boolean existsForWebOrder(UUID tenant, UUID order) {
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM fiscal_document WHERE tenant_id=? AND web_order_id=?)", Boolean.class, tenant, order));
    }

    private static FiscalBuyer buyer(ResultSet rs, int from) throws SQLException {
        String type = rs.getString(from + 1);
        return new FiscalBuyer(FiscalBuyer.Kind.valueOf(rs.getString(from)), type == null ? null : FiscalBuyer.DocumentType.valueOf(type),
                rs.getString(from + 2), rs.getString(from + 3), rs.getString(from + 4));
    }

    // --- Numeración ---

    /** Bloquea el comprobante pendiente; devuelve su tipo y, si ya tiene, su número. */
    public record Pending(String kind, String series, Integer number) {}

    public Optional<Pending> lockPending(UUID tenant, UUID id) {
        return db.query("SELECT kind, series, number FROM fiscal_document WHERE tenant_id=? AND id=? AND status='PENDING' FOR UPDATE",
                (rs, n) -> new Pending(rs.getString(1), rs.getString(2), rs.getObject(3, Integer.class)), tenant, id).stream().findFirst();
    }

    public record Issuer(String ruc, String invoiceSeries, String receiptSeries) {}

    /** Bloquea el emisor: la numeración y el control de cuota de cada tienda van uno a la vez. */
    public Optional<Issuer> lockIssuer(UUID tenant) {
        return db.query("""
                SELECT i.ruc, a.invoice_series, a.receipt_series
                  FROM tenant_fiscal_issuer i JOIN store_billing_account a USING (tenant_id)
                 WHERE i.tenant_id=? FOR UPDATE OF i FOR SHARE OF a
                """, (rs, n) -> new Issuer(rs.getString(1), rs.getString(2), rs.getString(3)), tenant).stream().findFirst();
    }

    /** Comprobantes numerados en el mes calendario actual (hora de Lima), para la cuota del plan. */
    public long numberedThisMonth(UUID tenant) {
        Long count = db.queryForObject("""
                SELECT count(*) FROM fiscal_document WHERE tenant_id=?
                   AND numbered_at >= (date_trunc('month', now() AT TIME ZONE 'America/Lima') AT TIME ZONE 'America/Lima')
                """, Long.class, tenant);
        return count == null ? 0 : count;
    }

    public Optional<Integer> nextNumber(String ruc, String series) {
        return db.query("""
                INSERT INTO beta_document_counter(issuer_ruc,series,last_number) VALUES (?,?,1)
                ON CONFLICT (issuer_ruc,series) DO UPDATE
                   SET last_number=beta_document_counter.last_number+1
                 WHERE beta_document_counter.last_number<99999999 RETURNING last_number
                """, (rs, n) -> rs.getInt(1), ruc, series).stream().findFirst();
    }

    public void assignNumber(UUID tenant, UUID id, String ruc, String series, int number) {
        db.update("UPDATE fiscal_document SET issuer_ruc=?, series=?, number=?, numbered_at=now() WHERE tenant_id=? AND id=?",
                ruc, series, number, tenant, id);
    }

    // --- Envío y conciliación ---

    public record Emission(String status, String kind, String docType, String docNumber, String buyerName, String buyerAddress,
                           LocalDate issueDate, BigDecimal total, String series, Integer number, boolean submitted) {}

    public Optional<Emission> emission(UUID tenant, UUID id) {
        return db.query("""
                SELECT status, kind, buyer_doc_type, buyer_doc_number, buyer_name, buyer_address, issue_date, total, series, number,
                       submitted_at IS NOT NULL
                  FROM fiscal_document WHERE tenant_id=? AND id=?
                """, (rs, n) -> new Emission(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getObject(7, LocalDate.class), rs.getBigDecimal(8), rs.getString(9), rs.getObject(10, Integer.class),
                rs.getBoolean(11)), tenant, id).stream().findFirst();
    }

    public List<Line> lines(UUID tenant, UUID id) {
        return db.query("""
                SELECT kind, code, description, quantity, unit_price FROM fiscal_document_line
                 WHERE tenant_id=? AND document_id=? ORDER BY line_no
                """, (rs, n) -> new Line(LineKind.valueOf(rs.getString(1)), rs.getString(2), rs.getString(3), rs.getInt(4),
                rs.getBigDecimal(5)), tenant, id);
    }

    public Optional<String> status(UUID tenant, UUID id) {
        return db.query("SELECT status FROM fiscal_document WHERE tenant_id=? AND id=?", (rs, n) -> rs.getString(1), tenant, id)
                .stream().findFirst();
    }

    public String lockStatus(UUID tenant, UUID id) {
        return db.queryForObject("SELECT status FROM fiscal_document WHERE tenant_id=? AND id=? FOR UPDATE", String.class, tenant, id);
    }

    /** Reclama el envío (PENDING → SUBMITTED) antes de llamar al proveedor. */
    public boolean claimSubmission(UUID tenant, UUID id, String environment) {
        return db.update("""
                UPDATE fiscal_document SET status='SUBMITTED', submitted_at=now(), provider_response=NULL, environment=?,
                       last_error=NULL, reconcile_attempts=0, next_reconcile_at=NULL
                 WHERE tenant_id=? AND id=? AND status='PENDING' AND number IS NOT NULL
                """, environment, tenant, id) == 1;
    }

    /** El proveedor confirmó que no lo generó: vuelve a pendiente con el mismo número. */
    public void backToPending(UUID tenant, UUID id) {
        db.update("UPDATE fiscal_document SET status='PENDING' WHERE tenant_id=? AND id=? AND status='SUBMITTED'", tenant, id);
    }

    public void saveReply(UUID tenant, UUID id, String reply) {
        db.update("""
                UPDATE fiscal_document SET provider_response=COALESCE(provider_response,'{}'::jsonb) - 'error' || CAST(? AS jsonb)
                 WHERE tenant_id=? AND id=?
                """, reply, tenant, id);
    }

    public void setStatus(UUID tenant, UUID id, String status) {
        db.update("UPDATE fiscal_document SET status=?, last_error=NULL WHERE tenant_id=? AND id=?", status, tenant, id);
    }

    public void saveError(UUID tenant, UUID id, String code, String message, int httpStatus) {
        db.update("""
                UPDATE fiscal_document SET provider_response=COALESCE(provider_response,'{}'::jsonb) ||
                    jsonb_build_object('error', jsonb_build_object('codigo',CAST(? AS text),'errors',CAST(? AS text)),
                                       'transportHttpStatus', CAST(? AS integer)),
                       last_error=left(?,500)
                 WHERE tenant_id=? AND id=?
                """, code, message, httpStatus, message, tenant, id);
    }

    public void setLastError(UUID tenant, UUID id, String message) {
        db.update("UPDATE fiscal_document SET last_error=left(?,500) WHERE tenant_id=? AND id=?", message, tenant, id);
    }

    public record Due(UUID tenant, UUID document) {}

    /**
     * Toma comprobantes enviados sin resultado cuya próxima consulta ya venció y agenda la siguiente con espera creciente
     * (2, 4, 8… minutos, tope de 6 horas, máximo 10 intentos). Se agenda antes de consultar: un fallo no repite en bucle.
     */
    public List<Due> claimReconcileDue(int limit) {
        return db.query("""
                WITH due AS (
                    SELECT tenant_id, id FROM fiscal_document
                     WHERE status = 'SUBMITTED' AND reconcile_attempts < 10
                       AND coalesce(next_reconcile_at, submitted_at + interval '2 minutes') <= now()
                     ORDER BY coalesce(next_reconcile_at, submitted_at) LIMIT ? FOR UPDATE SKIP LOCKED)
                UPDATE fiscal_document f SET reconcile_attempts = f.reconcile_attempts + 1,
                       next_reconcile_at = now() + least(power(2, f.reconcile_attempts + 1) * interval '1 minute', interval '6 hours')
                  FROM due WHERE f.tenant_id = due.tenant_id AND f.id = due.id
                RETURNING f.tenant_id, f.id
                """, (rs, n) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), limit);
    }

    /** Toma comprobantes pendientes de tiendas con emisión automática que aún no se intentaron emitir solos. */
    public List<Due> claimAutoDue(int limit) {
        return db.query("""
                WITH due AS (
                    SELECT f.tenant_id, f.id FROM fiscal_document f
                      JOIN store_billing_account a ON a.tenant_id = f.tenant_id AND a.auto_emit AND a.status = 'ACTIVE'
                     WHERE f.status = 'PENDING' AND f.auto_attempted_at IS NULL
                     ORDER BY f.created_at LIMIT ? FOR UPDATE OF f SKIP LOCKED)
                UPDATE fiscal_document f SET auto_attempted_at = now()
                  FROM due WHERE f.tenant_id = due.tenant_id AND f.id = due.id
                RETURNING f.tenant_id, f.id
                """, (rs, n) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), limit);
    }

    // --- Bandeja ---

    public record Submission(OffsetDateTime attemptedAt, String cdrCode, String description, List<String> notes,
                             String errorCode, String errorMessage, Integer httpStatus) {}
    public record Listed(UUID id, String channel, UUID origin, OffsetDateTime created, LocalDate issueDate, String kind, BigDecimal total,
                         String customer, String customerDocument, String status, String series, Integer number, boolean hasXml,
                         boolean hasCdr, String pdfUrl, String environment, String lastError, Submission submission) {}
    public record Filter(Channel channel, String status, String kind, LocalDate from, LocalDate to, UUID id) {}

    private static final String LISTED = """
            SELECT id, channel, coalesce(pos_sale_id, web_order_id) AS origin, created_at, issue_date, kind, total, buyer_name,
                   buyer_doc_number, status, series, number,
                   NULLIF(btrim(provider_response->>'xml_zip_base64'),'') IS NOT NULL AS has_xml,
                   NULLIF(btrim(provider_response->>'cdr_zip_base64'),'') IS NOT NULL AS has_cdr,
                   NULLIF(provider_response->>'enlace_del_pdf','') AS pdf_url, environment, last_error, submitted_at,
                   NULLIF(provider_response->>'sunat_responsecode','') AS cdr_code,
                   NULLIF(provider_response->>'sunat_description','') AS description,
                   ARRAY_REMOVE(ARRAY[NULLIF(provider_response->>'sunat_note',''),
                                      NULLIF(provider_response->>'sunat_soap_error','')], NULL) AS notes,
                   provider_response#>>'{error,codigo}' AS error_code,
                   provider_response#>>'{error,errors}' AS error_message,
                   provider_response->>'transportHttpStatus' AS transport_status
              FROM fiscal_document
            """;

    public List<Listed> list(UUID tenant, Filter filter, int limit, long offset) {
        return db.query(LISTED + """
                 WHERE tenant_id=? AND channel=coalesce(?,channel) AND status=coalesce(?,status) AND kind=coalesce(?,kind)
                   AND issue_date >= coalesce(CAST(? AS date), issue_date) AND issue_date <= coalesce(CAST(? AS date), issue_date)
                   AND id=coalesce(CAST(? AS uuid), id)
                 ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
                """, FiscalDocumentRepository::listed, tenant, filter.channel() == null ? null : filter.channel().name(),
                filter.status(), filter.kind(), filter.from(), filter.to(), filter.id(), limit, offset);
    }

    private static Listed listed(ResultSet rs, int row) throws SQLException {
        var attemptedAt = rs.getObject("submitted_at", OffsetDateTime.class);
        String http = rs.getString("transport_status");
        Submission submission = attemptedAt == null ? null : new Submission(attemptedAt, rs.getString("cdr_code"),
                rs.getString("description"), List.of((String[]) rs.getArray("notes").getArray()), rs.getString("error_code"),
                rs.getString("error_message"), http != null && http.matches("[1-5][0-9]{2}") ? Integer.valueOf(http) : null);
        return new Listed(rs.getObject("id", UUID.class), rs.getString("channel"), rs.getObject("origin", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("issue_date", LocalDate.class), rs.getString("kind"),
                rs.getBigDecimal("total"), rs.getString("buyer_name"), rs.getString("buyer_doc_number"), rs.getString("status"),
                rs.getString("series"), rs.getObject("number", Integer.class), rs.getBoolean("has_xml"), rs.getBoolean("has_cdr"),
                pdfUrl(rs.getString("pdf_url")), rs.getString("environment"), rs.getString("last_error"), submission);
    }

    /** Solo enlaces https de Nubefact (los guarda el proveedor, pero se muestran como enlace en el panel y al comprador). */
    public static String pdfUrl(String url) {
        return url != null && url.matches("^https://([a-z0-9-]+\\.)*nubefact\\.com/[^\\s\"'<>]*$") ? url : null;
    }

    public record StoredFile(String issuerRuc, String kind, String series, int number, String content) {}

    public Optional<StoredFile> file(UUID tenant, UUID id, boolean xml) {
        return db.query("""
                SELECT issuer_ruc, kind, series, number,
                       CASE WHEN ? THEN provider_response->>'xml_zip_base64' ELSE provider_response->>'cdr_zip_base64' END
                  FROM fiscal_document WHERE tenant_id=? AND id=? AND number IS NOT NULL
                """, (rs, n) -> new StoredFile(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getString(5)),
                xml, tenant, id).stream().findFirst();
    }

    /** Comprobante aceptado de un pedido web, para mostrarlo en el enlace de seguimiento del comprador. */
    public record Receipt(String kind, String series, int number, String pdfUrl) {}

    public Optional<Receipt> acceptedForWebOrder(UUID tenant, UUID order) {
        return db.query("""
                SELECT kind, series, number, NULLIF(provider_response->>'enlace_del_pdf','') FROM fiscal_document
                 WHERE tenant_id=? AND web_order_id=? AND status='ACCEPTED'
                """, (rs, n) -> new Receipt(rs.getString(1), rs.getString(2), rs.getInt(3), pdfUrl(rs.getString(4))), tenant, order)
                .stream().findFirst();
    }

    private static String left(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
