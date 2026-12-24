package com.example.taketoday.orderhistory;

import com.example.taketoday.payment.PaymentException;
import com.example.taketoday.payment.PaymentResult;
import com.example.taketoday.payment.PaymentService;
import com.example.taketoday.stage3.PaymentTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;


import java.sql.Timestamp;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** «Мои заказы», «Заказы заведения» и страница заказа: оплата из списка, отмена заведением, страницы истории. */
class OrderListTests extends PaymentTestSupport {

    @Autowired PaymentService payments;


    private UUID paidOrder(int quantity) {
        UUID id = reserve(quantity);
        String provider = payments.start(id, customer).substring("/mock-pay/".length());
        assertEquals(PaymentResult.PAID, payments.complete(provider, true, "4242", null));
        return id;
    }

    @Test
    void unpaidReservationCanBePaidFromTheListWhileItIsActive() throws Exception {
        UUID id = reserve(1);
        String link = "href=\"/reservations/" + id + "\"";
        mvc.perform(get("/orders").with(as(customer))).andExpect(content().string(containsString(link)));
        advance(181);
        mvc.perform(get("/orders").with(as(customer))).andExpect(content().string(not(containsString(link))));
    }

    @Test
    void venueCannotCancelOrderFromItsOrderList() throws Exception {
        UUID id = paidOrder(1);
        mvc.perform(get("/staff/orders").with(as(staff))).andExpect(status().isOk())
                .andExpect(content().string(containsString(((String) order(id).get("title")))))
                .andExpect(content().string(not(containsString("/cancel"))));
        mvc.perform(post("/staff/orders/" + id + "/cancel").with(as(staff)).with(csrf()).param("reason", "Набор закончился"))
                .andExpect(status().isNotFound());
        assertEquals("PAID", order(id).get("status"));
    }

    @Test
    void bellIsMarkedOnlyWhenOrdersWaitForPickup() throws Exception {
        mvc.perform(get("/staff/orders").with(as(staff))).andExpect(content().string(not(containsString("dot-badge"))));
        paidOrder(1);
        mvc.perform(get("/staff/orders").with(as(staff))).andExpect(content().string(containsString("dot-badge")));
    }

    @Test
    void historyIsSplitIntoPages() throws Exception {
        for (int i = 0; i < OrderHistoryService.PAGE_SIZE + 1; i++) {
            db.update("""
                    INSERT INTO reservation_orders (id, customer_id, offer_id, request_key, title, establishment_name,
                        address, amount, quantity, unit_price, pickup_start, pickup_end, status, created_at, expires_at)
                    VALUES (?, ?, ?, ?, ?, 'Пекарня', 'Бишкек', 250, 1, 250, ?, ?, 'ISSUED', ?, ?)
                    """, UUID.randomUUID(), customer, offer, UUID.randomUUID(), "Набор-" + i + "-",
                    Timestamp.from(now.minusSeconds(7200)), Timestamp.from(now.minusSeconds(3600)),
                    Timestamp.from(now.minusSeconds(10_000 - i)), Timestamp.from(now.minusSeconds(9_000 - i)));
        }
        for (String url : new String[]{"/orders", "/staff/orders"}) {
            UUID viewer = url.startsWith("/staff") ? staff : customer;
            mvc.perform(get(url).with(as(viewer))).andExpect(status().isOk())
                    .andExpect(content().string(containsString("Набор-20-")))
                    .andExpect(content().string(not(containsString("Набор-0-"))))
                    .andExpect(content().string(containsString(url + "?page=1")));
            mvc.perform(get(url).param("page", "1").with(as(viewer))).andExpect(status().isOk())
                    .andExpect(content().string(containsString("Набор-0-")))
                    .andExpect(content().string(not(containsString("Набор-20-"))))
                    .andExpect(content().string(not(containsString(url + "?page=2"))));
            mvc.perform(get(url).param("page", "-5").with(as(viewer))).andExpect(status().isOk());
        }
    }

    /** Возврат по жалобе (п. 4.10.3): заказ остаётся выданным, но покупатель должен видеть, что деньги вернули. */
    @Test
    void buyerSeesManualRefundOfIssuedAndExpiredOrder() throws Exception {
        UUID issued = paidOrder(1);
        db.update("UPDATE reservation_orders SET status = 'ISSUED', issued_at = ? WHERE id = ?", Timestamp.from(now), issued);
        UUID expired = paidOrder(1);
        db.update("UPDATE reservation_orders SET status = 'PICKUP_EXPIRED' WHERE id = ?", expired);
        mvc.perform(get("/orders/" + expired).with(as(customer)))
                .andExpect(content().string(containsString("деньги не возвращаются")));

        UUID admin = account("admin@example.com", "Администратор", "ADMIN");
        for (UUID id : new UUID[]{issued, expired}) {
            mvc.perform(post("/admin/orders/" + id + "/refund").with(as(admin)).with(csrf()).param("reason", "Внутренний комментарий"))
                    .andExpect(flash().attribute("success", "Деньги возвращены покупателю."));
            mvc.perform(get("/orders/" + id).with(as(customer)))
                    .andExpect(content().string(containsString("Возврат 250 сом")))
                    .andExpect(content().string(containsString("деньги возвращены")))
                    .andExpect(content().string(not(containsString("деньги не возвращаются"))))
                    .andExpect(content().string(not(containsString("Внутренний комментарий"))));
        }
    }

    /** Бронь истекла между проверкой и началом оплаты: порции должны вернуться сразу, а не после фоновой задачи. */
    @Test
    void holdThatExpiresWhilePaymentStartsIsReleasedAtOnce() {
        UUID id = reserve(2);
        // При проверке заказа бронь ещё действует, а к началу оплаты — уже нет
        when(clock.instant()).thenReturn(now).thenReturn(now.plusSeconds(181));
        assertThrows(PaymentException.class, () -> payments.start(id, customer));
        assertEquals("CANCELLED", order(id).get("status"));

        assertEquals(0, ((Number) offerRow().get("reserved_portions")).intValue());
    }
}
