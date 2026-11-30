package com.saas.omnicanal.fiscal.model;

import java.math.BigDecimal;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Tipo de comprobante y datos del comprador, con las mismas reglas en tienda física y virtual: la factura exige RUC
 * (y dirección cuando {@code invoiceNeedsAddress}); la boleta de más de S/ 700 exige documento; sin documento se
 * emite a «Cliente varios».
 */
public record FiscalBuyer(Kind kind, DocumentType documentType, String documentNumber, String name, String address) {
    public enum Kind { BOLETA, FACTURA }
    public enum DocumentType { DNI, RUC, CE, PASSPORT }

    /** Monto desde el que una boleta debe identificar al comprador. */
    public static final BigDecimal ANONYMOUS_LIMIT = BigDecimal.valueOf(700);

    public FiscalBuyer {
        documentNumber = clean(documentNumber);
        name = clean(name);
        address = clean(address);
    }

    public static FiscalBuyer anonymousReceipt() {
        return new FiscalBuyer(Kind.BOLETA, null, null, null, null);
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    public boolean identified() {
        return documentType != null;
    }

    /** Lanza 400 con un mensaje legible si los datos no alcanzan para emitir por {@code total}. */
    public void validateFor(BigDecimal total, boolean invoiceNeedsAddress) {
        String problem = problemFor(total, invoiceNeedsAddress);
        if (problem != null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, problem);
    }

    /** El motivo por el que no se puede emitir, o null si los datos son válidos. */
    public String problemFor(BigDecimal total, boolean invoiceNeedsAddress) {
        if (kind == null) return "Elige boleta o factura.";
        if (kind == Kind.FACTURA && documentType != DocumentType.RUC) return "La factura requiere el RUC del comprador.";
        if (kind == Kind.FACTURA && invoiceNeedsAddress && address == null) return "La factura requiere la dirección fiscal del comprador.";
        if (address != null && address.length() > 250) return "La dirección no puede superar 250 caracteres.";
        if (documentType == null) {
            if (documentNumber != null || name != null) return "Elige el tipo de documento del comprador.";
            if (total.compareTo(ANONYMOUS_LIMIT) > 0) return "Las boletas de más de S/ 700 requieren el documento del comprador.";
            return null;
        }
        if (name == null || documentNumber == null) return "Escribe el número de documento y el nombre del comprador.";
        if (name.length() > 200) return "El nombre no puede superar 200 caracteres.";
        String pattern = switch (documentType) {
            case DNI -> "[0-9]{8}";
            case RUC -> "[0-9]{11}";
            case CE, PASSPORT -> "[a-zA-Z0-9-]{1,20}";
        };
        if (!documentNumber.matches(pattern)) return switch (documentType) {
            case DNI -> "El DNI tiene 8 dígitos.";
            case RUC -> "El RUC tiene 11 dígitos.";
            default -> "El documento tiene hasta 20 letras, números o guiones.";
        };
        return null;
    }
}
