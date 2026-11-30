package com.saas.omnicanal.fiscal.controller;

import static com.saas.omnicanal.shared.security.OwnerAccess.requireOwner;

import com.saas.omnicanal.fiscal.model.FiscalBuyer;
import com.saas.omnicanal.fiscal.repository.FiscalDocumentRepository;
import com.saas.omnicanal.fiscal.service.FiscalDocumentService;
import com.saas.omnicanal.fiscal.service.FiscalEmissionService;
import com.saas.omnicanal.team.model.StoreSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Bandeja unificada de comprobantes (tienda física y virtual): lista, numeración, envío, consulta y archivos. */
@RestController
@RequestMapping("/api/owner/stores/{store}/billing/documents")
class FiscalDocumentsController {
    private final FiscalDocumentRepository documents;
    private final FiscalDocumentService requests;
    private final FiscalEmissionService emission;

    FiscalDocumentsController(FiscalDocumentRepository documents, FiscalDocumentService requests, FiscalEmissionService emission) {
        this.documents = documents;
        this.requests = requests;
        this.emission = emission;
    }

    record Page(List<FiscalDocumentRepository.Listed> documents, boolean more) {}
    enum Status { PENDING, SUBMITTED, ACCEPTED, REJECTED }

    @GetMapping
    ResponseEntity<Page> list(@PathVariable UUID store, Authentication auth, @RequestParam(defaultValue = "0") int page,
                              @RequestParam(required = false) FiscalDocumentRepository.Channel channel,
                              @RequestParam(required = false) Status status,
                              @RequestParam(required = false) FiscalBuyer.Kind kind,
                              @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                              @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        requireOwner(store, auth);
        if (page < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var filter = new FiscalDocumentRepository.Filter(channel, status == null ? null : status.name(),
                kind == null ? null : kind.name(), from, to, null);
        var rows = documents.list(store, filter, 21, page * 20L);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Page(rows.subList(0, Math.min(rows.size(), 20)), rows.size() > 20));
    }

    @GetMapping("/{id}")
    ResponseEntity<FiscalDocumentRepository.Listed> get(@PathVariable UUID store, @PathVariable UUID id, Authentication auth) {
        requireOwner(store, auth);
        var row = documents.list(store, new FiscalDocumentRepository.Filter(null, null, null, null, null, id), 1, 0)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(row);
    }

    record WebOrderRequest(@NotNull UUID webOrder, @NotNull FiscalBuyer.Kind kind, FiscalBuyer.DocumentType documentType,
                           @Size(max = 20) String documentNumber, @Size(max = 200) String customerName,
                           @Size(max = 250) String address) {}

    /** Comprobante para un pedido web pagado que no lo tiene (por ejemplo, datos incompletos al pagar). */
    @PostMapping
    FiscalDocumentService.Requested create(@PathVariable UUID store, Authentication auth, @Valid @RequestBody WebOrderRequest in) {
        requireOwner(store, auth);
        var buyer = new FiscalBuyer(in.kind(), in.documentType(), in.documentNumber(), in.customerName(), in.address());
        return requests.requestForWebOrder(store, in.webOrder(), buyer, actor(auth));
    }

    @PostMapping("/{id}/number")
    FiscalEmissionService.Numbered number(@PathVariable UUID store, @PathVariable UUID id, Authentication auth) {
        requireOwner(store, auth);
        return emission.number(store, id);
    }

    @PostMapping("/{id}/send")
    FiscalEmissionService.Result send(@PathVariable UUID store, @PathVariable UUID id, Authentication auth) {
        requireOwner(store, auth);
        return emission.send(store, id);
    }

    @PostMapping("/{id}/reconcile")
    FiscalEmissionService.Result reconcile(@PathVariable UUID store, @PathVariable UUID id, Authentication auth) {
        requireOwner(store, auth);
        return emission.reconcile(store, id);
    }

    record Download(String filename, byte[] content) {}

    @GetMapping("/{id}/files/{kind}")
    ResponseEntity<Download> download(@PathVariable UUID store, @PathVariable UUID id, @PathVariable String kind, Authentication auth) {
        requireOwner(store, auth);
        boolean xml = "xml".equals(kind);
        if (!xml && !"cdr".equals(kind)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var stored = documents.file(store, id, xml).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (stored.content() == null || stored.content().isBlank()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        String docType = "FACTURA".equals(stored.kind()) ? "01" : "03";
        String stem = String.join("-", stored.issuerRuc(), docType, stored.series(), String.valueOf(stored.number()));
        var file = new Download(xml ? stem + ".xml" : "R-" + stem + ".zip", fileBytes(stored.content(), xml));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(file);
    }

    /** Nubefact entrega XML y CDR en zip Base64. El XML se descomprime para descargarlo e imprimirlo. */
    private static byte[] fileBytes(String stored, boolean xml) {
        try {
            byte[] bytes = Base64.getDecoder().decode(stored.replaceAll("\\s+", ""));
            if (bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K') throw new IllegalArgumentException();
            if (!xml) return bytes;
            try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (!entry.isDirectory() && entry.getName().toLowerCase(Locale.ROOT).endsWith(".xml")) {
                        byte[] content = zip.readNBytes(5 * 1024 * 1024 + 1);
                        if (content.length == 0 || content.length > 5 * 1024 * 1024) throw new IllegalArgumentException();
                        return content;
                    }
                }
            }
            throw new IllegalArgumentException();
        } catch (IllegalArgumentException | java.io.IOException malformed) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "El archivo guardado de Nubefact tiene un formato inválido.");
        }
    }

    static String actor(Authentication auth) {
        return auth.getDetails() instanceof StoreSession s && s.email() != null ? s.email() : "propietario";
    }
}
