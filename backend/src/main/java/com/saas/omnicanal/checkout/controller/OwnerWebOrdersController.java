package com.saas.omnicanal.checkout.controller;

import com.saas.omnicanal.checkout.service.OrderTrackingTokens;

import com.saas.omnicanal.checkout.repository.WebOrderItemRepository;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import org.springframework.transaction.annotation.Transactional;
import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/owner/stores/{store}/web-orders")
class OwnerWebOrdersController {
    private final JdbcTemplate db;

    private final WebOrderItemRepository orderItems;

    OwnerWebOrdersController(JdbcTemplate db, WebOrderItemRepository orderItems) {
        this.db = db;
        this.orderItems = orderItems;
    }

    enum Status { PENDING_PAYMENT, PAID, CANCELLED, EXPIRED }
    record Summary(UUID id, String name, String phone, BigDecimal total, String status, Instant createdAt, String method, String address, String pickupHours, boolean freeDelivery, BigDecimal fee, BigDecimal latitude, BigDecimal longitude, Receipt receipt, String fiscalKind) {}
    /** Comprobante del pedido (tienda virtual) en la bandeja unificada; null si aún no tiene. */
    record Receipt(UUID id, String kind, String status, String series, Integer number, String lastError) {}
    record Page(List<Summary> orders, boolean more) {}

    private static void requireOwner(UUID store, Principal principal) {
        if (principal == null || !store.toString().equals(principal.getName()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    @GetMapping
    Page list(@PathVariable UUID store, Principal principal, @RequestParam(defaultValue="0") int page,
              @RequestParam(required=false) Status status) {
        requireOwner(store, principal);
        if (page < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var rows = db.query("""
                SELECT o.id, o.guest_name, o.guest_phone, o.merchandise_total, o.status, o.created_at, o.delivery_method, o.fulfillment_address, o.pickup_hours, o.free_delivery, o.delivery_fee,o.destination_lat,o.destination_lon,
                       d.id, d.kind, d.status, d.series, d.number, d.last_error, o.fiscal_kind
                FROM web_checkout_order o
                LEFT JOIN fiscal_document d ON (d.tenant_id,d.web_order_id)=(o.tenant_id,o.id)
                WHERE o.tenant_id=? AND o.status=coalesce(?,o.status)
                ORDER BY o.created_at DESC,o.id DESC LIMIT 21 OFFSET ?
                """, (rs,n)->new Summary(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),
                rs.getBigDecimal(4),rs.getString(5),rs.getTimestamp(6).toInstant(),rs.getString(7),rs.getString(8),rs.getString(9),rs.getBoolean(10),rs.getBigDecimal(11),rs.getBigDecimal(12),rs.getBigDecimal(13),
                rs.getObject(14,UUID.class)==null ? null : new Receipt(rs.getObject(14,UUID.class),rs.getString(15),rs.getString(16),rs.getString(17),rs.getObject(18,Integer.class),rs.getString(19)),
                rs.getString(20)),
                store,status==null ? null : status.name(),20L*page);
        return new Page(rows.stream().limit(20).toList(),rows.size()>20);
    }

    record DeliveryQuote(@NotNull @PositiveOrZero @Digits(integer=12, fraction=2) BigDecimal fee) {}

    @PutMapping("/{order}/delivery-quote")
    @Transactional
    DeliveryQuote quote(@PathVariable UUID store, @PathVariable UUID order, Principal principal,
                        @Valid @RequestBody DeliveryQuote quote) {
        requireOwner(store,principal);
        var reservations = db.query("""
                SELECT r.id FROM cart_reservation r JOIN web_checkout_order o
                  ON (o.tenant_id,o.reservation_id)=(r.tenant_id,r.id)
                 WHERE o.tenant_id=? AND o.id=? FOR UPDATE OF r
                """,(rs,n)->rs.getObject(1,UUID.class),store,order);
        if (reservations.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        int changed=db.update("""
                UPDATE web_checkout_order o SET delivery_fee=?
                FROM cart_reservation r
                WHERE o.tenant_id=? AND o.id=? AND (o.tenant_id,o.reservation_id)=(r.tenant_id,r.id)
                  AND NOT r.released AND r.expires_at>clock_timestamp()
                  AND o.delivery_method='DELIVERY' AND o.status='PENDING_PAYMENT' AND NOT o.free_delivery
                  AND (o.delivery_fee IS NULL OR o.delivery_fee=?)
                """,quote.fee(),store,order,quote.fee());
        if (changed==0) throw new ResponseStatusException(HttpStatus.CONFLICT);
        return quote;
    }

    record Tracking(String token) {}

    @GetMapping("/{order}/tracking")
    ResponseEntity<Tracking> tracking(@PathVariable UUID store, @PathVariable UUID order, Principal principal) {
        requireOwner(store, principal);
        UUID reservation = db.query("""
                SELECT reservation_id FROM web_checkout_order WHERE tenant_id=? AND id=?
                """, (rs,n)->rs.getObject(1,UUID.class),store,order)
                .stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Tracking(OrderTrackingTokens.token(store,order,reservation)));
    }

    @GetMapping("/{order}/items")
    List<WebOrderItemRepository.Item> items(@PathVariable UUID store, @PathVariable UUID order, Principal principal) {
        requireOwner(store, principal);
        var rows = orderItems.list(store, order);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return rows;
    }
}
