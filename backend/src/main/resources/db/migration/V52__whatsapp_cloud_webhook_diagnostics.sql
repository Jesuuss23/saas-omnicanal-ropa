-- WhatsApp Cloud API: diagnóstico de la recepción por webhook, para que el dueño vea si Meta está entregando
-- mensajes y por qué se rechazó el último intento (sin clave secreta, firma inválida, otro número...).
ALTER TABLE whatsapp_cloud_credential
    ADD COLUMN webhook_subscribed_at TIMESTAMPTZ,
    ADD COLUMN webhook_subscribe_error VARCHAR(500),
    ADD COLUMN webhook_last_received_at TIMESTAMPTZ,
    ADD COLUMN webhook_last_error VARCHAR(500),
    ADD COLUMN webhook_last_error_at TIMESTAMPTZ;
