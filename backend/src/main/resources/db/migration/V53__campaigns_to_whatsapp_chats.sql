-- Campañas de WhatsApp a las personas que escribieron a la tienda (conversaciones), con filtros por fecha del último
-- mensaje y estado del chat. Dentro de la ventana de 24 h de WhatsApp se permite texto libre en lugar de plantilla.

-- Una campaña de WhatsApp lleva plantilla aprobada o, si es para chats recientes, texto libre (body).
DO $$
DECLARE c record;
BEGIN
    FOR c IN SELECT conname FROM pg_constraint
              WHERE conrelid = 'campaign'::regclass AND contype = 'c'
                AND pg_get_constraintdef(oid) LIKE '%WHATSAPP%' AND pg_get_constraintdef(oid) LIKE '%template_name IS NOT NULL%'
    LOOP
        EXECUTE format('ALTER TABLE campaign DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;
ALTER TABLE campaign ADD CONSTRAINT campaign_whatsapp_content_check
    CHECK (channel <> 'WHATSAPP' OR (template_name IS NOT NULL AND template_lang IS NOT NULL) OR body IS NOT NULL);

-- Cola de una campaña a chats: el destinatario es la conversación (puede no existir un contacto para ese número).
CREATE TABLE campaign_chat_recipient (
    tenant_id    uuid         NOT NULL,
    campaign_id  uuid         NOT NULL,
    chat_id      varchar(160) NOT NULL,
    phone        varchar(15)  CHECK (phone ~ '^[0-9]{5,15}$'),
    name         varchar(200),
    status       varchar(8)   NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'SKIPPED')),
    attempts     int          NOT NULL DEFAULT 0,
    error        varchar(300),
    sent_at      timestamptz,
    PRIMARY KEY (tenant_id, campaign_id, chat_id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES campaign (tenant_id, id),
    FOREIGN KEY (tenant_id, chat_id) REFERENCES conversation (tenant_id, chat_id)
);
CREATE INDEX ix_campaign_chat_recipient_queue ON campaign_chat_recipient (status, tenant_id, campaign_id) WHERE status = 'PENDING';
