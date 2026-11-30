package com.saas.omnicanal.fiscal.service;

import com.saas.omnicanal.fiscal.repository.FiscalDocumentRepository.Emission;
import com.saas.omnicanal.fiscal.repository.FiscalDocumentRepository.Line;
import com.saas.omnicanal.fiscal.repository.FiscalDocumentRepository.LineKind;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Comprobante en el formato JSON de Nubefact. Precios con IGV incluido (18 %); el delivery va como servicio (ZZ). */
final class NubefactDocumentMapper {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd-MM-yyyy");
    private static final BigDecimal FACTOR = new BigDecimal("1.18");
    private static final Map<String, String> DOCUMENT_TYPES = Map.of("RUC", "6", "DNI", "1", "CE", "4", "PASSPORT", "7");

    private NubefactDocumentMapper() {}

    static int type(String kind) {
        return "FACTURA".equals(kind) ? 1 : 2;
    }

    static Map<String, Object> document(Emission s, List<Line> lines) {
        var items = new ArrayList<Map<String, Object>>();
        BigDecimal net = BigDecimal.ZERO, gross = BigDecimal.ZERO;
        for (Line line : lines) {
            BigDecimal amount = line.amount();
            BigDecimal base = amount.divide(FACTOR, 2, RoundingMode.HALF_UP);
            net = net.add(base);
            gross = gross.add(amount);
            var item = new LinkedHashMap<String, Object>();
            item.put("unidad_de_medida", line.kind() == LineKind.SERVICE ? "ZZ" : "NIU");
            item.put("codigo", line.code());
            item.put("descripcion", line.description());
            item.put("cantidad", line.quantity());
            item.put("valor_unitario", line.unitPrice().divide(FACTOR, 10, RoundingMode.HALF_UP));
            item.put("precio_unitario", line.unitPrice());
            item.put("descuento", "");
            item.put("subtotal", base);
            item.put("tipo_de_igv", 1);
            item.put("igv", amount.subtract(base));
            item.put("total", amount);
            item.put("anticipo_regularizacion", false);
            items.add(item);
        }
        if (lines.isEmpty() || gross.compareTo(s.total()) != 0)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "El detalle del comprobante no coincide con el total cobrado.");
        String type = s.docType() == null ? "-" : DOCUMENT_TYPES.getOrDefault(s.docType(), "-");
        var doc = new LinkedHashMap<String, Object>();
        doc.put("tipo_de_comprobante", type(s.kind()));
        doc.put("serie", s.series());
        doc.put("numero", s.number());
        doc.put("sunat_transaction", 1);
        doc.put("cliente_tipo_de_documento", type);
        doc.put("cliente_numero_de_documento", s.docNumber() == null ? "00000000" : s.docNumber());
        doc.put("cliente_denominacion", s.buyerName() == null ? "CLIENTE VARIOS" : s.buyerName());
        doc.put("cliente_direccion", s.buyerAddress() == null ? "" : s.buyerAddress());
        doc.put("cliente_email", "");
        doc.put("fecha_de_emision", s.issueDate().format(DATE));
        doc.put("moneda", 1);
        doc.put("porcentaje_de_igv", new BigDecimal("18.00"));
        doc.put("total_gravada", net);
        doc.put("total_igv", gross.subtract(net));
        doc.put("total", gross);
        doc.put("enviar_automaticamente_a_la_sunat", true);
        doc.put("enviar_automaticamente_al_cliente", false);
        doc.put("items", items);
        return doc;
    }
}
