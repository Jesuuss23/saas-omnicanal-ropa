-- Facturación unificada: el comprobante (boleta o factura) deja de colgar de la venta POS y se vuelve un documento
-- propio que puede venir de la tienda física (pos_sale) o de la tienda virtual (web_checkout_order).
-- Las tablas anteriores (pos_fiscal_request, beta_pos_document_number) se copian aquí y quedan solo como historial.

CREATE TABLE fiscal_document (
    tenant_id          uuid          NOT NULL REFERENCES tenant (id),
    id                 uuid          NOT NULL DEFAULT gen_random_uuid(),
    channel            varchar(4)    NOT NULL CHECK (channel IN ('POS', 'WEB')),
    pos_sale_id        uuid,
    web_order_id       uuid,
    kind               varchar(8)    NOT NULL CHECK (kind IN ('BOLETA', 'FACTURA')),
    buyer_doc_type     varchar(10)   CHECK (buyer_doc_type IN ('DNI', 'RUC', 'CE', 'PASSPORT')),
    buyer_doc_number   varchar(20),
    buyer_name         varchar(200),
    buyer_address      varchar(250),
    contact_id         uuid,
    -- Fecha de la venta concretada (hora de Lima): pos_sale.created_at o web_checkout_order.paid_at.
    issue_date         date          NOT NULL,
    total              numeric(14,2) NOT NULL CHECK (total > 0),
    status             varchar(10)   NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SUBMITTED', 'ACCEPTED', 'REJECTED')),
    issuer_ruc         varchar(11),
    series             varchar(4),
    number             integer       CHECK (number BETWEEN 1 AND 99999999),
    numbered_at        timestamptz,
    environment        varchar(10)   CHECK (environment IN ('BETA', 'PRODUCTION')),
    submitted_at       timestamptz,
    provider_response  jsonb,
    reconcile_attempts integer       NOT NULL DEFAULT 0,
    next_reconcile_at  timestamptz,
    -- Emisión automática: se intenta una sola vez; si falla queda para los botones manuales con el motivo.
    auto_attempted_at  timestamptz,
    last_error         varchar(500),
    created_at         timestamptz   NOT NULL DEFAULT now(),
    created_by         varchar(254),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, pos_sale_id) REFERENCES pos_sale (tenant_id, id),
    FOREIGN KEY (tenant_id, web_order_id) REFERENCES web_checkout_order (tenant_id, id),
    FOREIGN KEY (tenant_id, contact_id) REFERENCES contact (tenant_id, id),
    FOREIGN KEY (issuer_ruc, series) REFERENCES beta_document_counter (issuer_ruc, series),
    UNIQUE (issuer_ruc, series, number),
    CONSTRAINT ck_fiscal_document_source CHECK (
        (channel = 'POS' AND pos_sale_id IS NOT NULL AND web_order_id IS NULL)
        OR (channel = 'WEB' AND web_order_id IS NOT NULL AND pos_sale_id IS NULL)),
    CONSTRAINT ck_fiscal_document_buyer CHECK (
        (buyer_doc_type IS NULL AND buyer_doc_number IS NULL AND buyer_name IS NULL)
        OR (buyer_doc_type IS NOT NULL AND buyer_doc_number IS NOT NULL AND buyer_name IS NOT NULL)),
    CONSTRAINT ck_fiscal_document_invoice_ruc CHECK (kind <> 'FACTURA' OR buyer_doc_type = 'RUC'),
    CONSTRAINT ck_fiscal_document_number CHECK (num_nonnulls(issuer_ruc, series, number, numbered_at) IN (0, 4)),
    CONSTRAINT ck_fiscal_document_sent CHECK (status = 'PENDING' OR (number IS NOT NULL AND submitted_at IS NOT NULL))
);
CREATE UNIQUE INDEX ux_fiscal_document_pos_sale ON fiscal_document (tenant_id, pos_sale_id) WHERE pos_sale_id IS NOT NULL;
CREATE UNIQUE INDEX ux_fiscal_document_web_order ON fiscal_document (tenant_id, web_order_id) WHERE web_order_id IS NOT NULL;
CREATE INDEX ix_fiscal_document_list ON fiscal_document (tenant_id, created_at DESC, id DESC);
CREATE INDEX ix_fiscal_document_reconcile_due ON fiscal_document (next_reconcile_at) WHERE status = 'SUBMITTED';
CREATE INDEX ix_fiscal_document_auto_due ON fiscal_document (created_at) WHERE status = 'PENDING' AND auto_attempted_at IS NULL;

-- Detalle inmutable de lo facturado. El delivery va como línea de servicio para que el total cuadre con lo cobrado.
CREATE TABLE fiscal_document_line (
    tenant_id   uuid          NOT NULL,
    document_id uuid          NOT NULL,
    line_no     integer       NOT NULL CHECK (line_no > 0),
    kind        varchar(8)    NOT NULL CHECK (kind IN ('PRODUCT', 'SERVICE')),
    code        varchar(50)   NOT NULL,
    description varchar(250)  NOT NULL,
    quantity    integer       NOT NULL CHECK (quantity > 0),
    unit_price  numeric(12,2) NOT NULL CHECK (unit_price > 0),
    PRIMARY KEY (tenant_id, document_id, line_no),
    FOREIGN KEY (tenant_id, document_id) REFERENCES fiscal_document (tenant_id, id)
);

-- Interruptor por tienda: emitir sola la boleta o factura al concretar la venta. Apagado por defecto para que
-- ninguna tienda conectada empiece a enviar a SUNAT sin decidirlo.
ALTER TABLE store_billing_account ADD COLUMN auto_emit boolean NOT NULL DEFAULT false;

-- Datos fiscales que el comprador deja en el checkout web (se copian al comprobante cuando el pedido se paga).
ALTER TABLE web_checkout_order
    ADD COLUMN fiscal_kind      varchar(8)  CHECK (fiscal_kind IN ('BOLETA', 'FACTURA')),
    ADD COLUMN buyer_doc_type   varchar(10) CHECK (buyer_doc_type IN ('DNI', 'RUC', 'CE', 'PASSPORT')),
    ADD COLUMN buyer_doc_number varchar(20),
    ADD COLUMN buyer_name       varchar(200),
    ADD COLUMN buyer_address    varchar(250),
    ADD CONSTRAINT ck_web_order_buyer CHECK (
        (buyer_doc_type IS NULL AND buyer_doc_number IS NULL AND buyer_name IS NULL)
        OR (buyer_doc_type IS NOT NULL AND buyer_doc_number IS NOT NULL AND buyer_name IS NOT NULL)),
    ADD CONSTRAINT ck_web_order_invoice CHECK (
        fiscal_kind IS DISTINCT FROM 'FACTURA' OR (buyer_doc_type = 'RUC' AND coalesce(length(trim(buyer_address)), 0) > 0));

-- El SKU es el código del ítem en el comprobante; los pedidos web no lo guardaban.
ALTER TABLE web_order_item ADD COLUMN sku varchar(50);
UPDATE web_order_item i SET sku = v.sku
  FROM product_variant v WHERE (v.tenant_id, v.id) = (i.tenant_id, i.variant_id);
ALTER TABLE web_order_item ALTER COLUMN sku SET NOT NULL;

CREATE OR REPLACE FUNCTION snapshot_web_order_items() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO web_order_item(tenant_id,order_id,variant_id,name,size,color,quantity,unit_price,sku)
    SELECT NEW.tenant_id,NEW.id,l.variant_id,p.name,v.size,v.color,l.quantity,l.unit_price,v.sku
    FROM cart_reservation_line l
    JOIN product_variant v ON (v.tenant_id,v.id)=(l.tenant_id,l.variant_id)
    JOIN product p ON (p.tenant_id,p.id)=(v.tenant_id,v.product_id)
    WHERE l.tenant_id=NEW.tenant_id AND l.reservation_id=NEW.reservation_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Pedido sin prendas reservadas';
    END IF;
    RETURN NEW;
END;
$$;

-- Comprobantes del POS ya existentes.
CREATE TEMPORARY TABLE pos_document_map ON COMMIT DROP AS
SELECT f.tenant_id, f.sale_id, gen_random_uuid() AS document_id FROM pos_fiscal_request f;

INSERT INTO fiscal_document (tenant_id, id, channel, pos_sale_id, kind, buyer_doc_type, buyer_doc_number, buyer_name,
                             issue_date, total, status, issuer_ruc, series, number, numbered_at, submitted_at,
                             provider_response, reconcile_attempts, next_reconcile_at, auto_attempted_at, created_at, created_by)
SELECT f.tenant_id, m.document_id, 'POS', f.sale_id, f.kind, f.document_type, f.document_number, f.customer_name,
       (s.created_at AT TIME ZONE 'America/Lima')::date, s.total,
       CASE f.status WHEN 'BETA_REVIEW' THEN 'SUBMITTED' WHEN 'BETA_ACCEPTED' THEN 'ACCEPTED'
                     WHEN 'BETA_REJECTED' THEN 'REJECTED' ELSE 'PENDING' END,
       n.issuer_ruc, n.series, n.number, CASE WHEN n.number IS NOT NULL THEN f.created_at END,
       n.submitted_at, n.provider_response, f.reconcile_attempts, f.next_reconcile_at,
       f.created_at, f.created_at, 'migración V51'
  FROM pos_fiscal_request f
  JOIN pos_document_map m USING (tenant_id, sale_id)
  JOIN pos_sale s ON (s.tenant_id, s.id) = (f.tenant_id, f.sale_id)
  LEFT JOIN beta_pos_document_number n ON (n.tenant_id, n.sale_id) = (f.tenant_id, f.sale_id);

INSERT INTO fiscal_document_line (tenant_id, document_id, line_no, kind, code, description, quantity, unit_price)
SELECT l.tenant_id, m.document_id, row_number() OVER (PARTITION BY l.tenant_id, l.sale_id ORDER BY l.variant_id),
       'PRODUCT', l.sku, l.name, l.quantity, l.unit_price
  FROM pos_sale_line l JOIN pos_document_map m USING (tenant_id, sale_id);

COMMENT ON TABLE pos_fiscal_request IS 'Historial anterior a V51; los comprobantes viven en fiscal_document';
COMMENT ON TABLE beta_pos_document_number IS 'Historial anterior a V51; los comprobantes viven en fiscal_document';
