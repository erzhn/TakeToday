package com.example.taketoday.notification;

import com.example.taketoday.payment.PaymentResult;
import com.example.taketoday.payment.PaymentService;
import com.example.taketoday.stage3.PaymentTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Письма о заказах (п. 4.9 ТЗ, SPEC раздел 11): каждое один раз, ошибки почты — с ограниченным числом повторов. */
class OrderNotificationTests extends PaymentTestSupport {

    @MockitoBean JavaMailSender mail;
    @Autowired OrderNotificationService notifications;
    @Autowired PaymentService payments;

    private OrderNotificationJob job;

    @BeforeEach
    void createJob() {
        // Сам бин в тестах выключен (app.notifications.enabled=false) — запускаем проходы вручную
        job = new OrderNotificationJob(db, clock, notifications, true);
    }

    private UUID paidOrder() {
        UUID id = reserve(2);
        String provider = payments.start(id, customer).substring("/mock-pay/".length());
        assertEquals(PaymentResult.PAID, payments.complete(provider, true, "4242", null));
        return id;
    }

    private Map<String, Object> letter(UUID id, String key) {
        return db.queryForMap("SELECT * FROM order_notifications WHERE order_id = ? AND event_key = ?", id, key);
    }

    @Test
    void receiptIsSentOnceWithDateAndCard() {
        UUID id = paidOrder();
        job.sendDueNotifications();
        job.sendDueNotifications();

        ArgumentCaptor<SimpleMailMessage> sent = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mail, times(1)).send(sent.capture());
        String text = sent.getValue().getText();
        assertEquals("buyer@example.com", sent.getValue().getTo()[0]);
        for (String part : new String[]{"Заказ №" + id.toString().substring(0, 8).toUpperCase(), "Набор выпечки на вечер",
                "Пекарня «Тандыр»", "Стоимость: 500 сом", "Дата оплаты: ", "Карта: •••• 4242", "Код получения: "}) {
            assertTrue(text.contains(part), part + " в письме:\n" + text);
        }
        assertEquals("SENT", letter(id, "PAYMENT_CONFIRMED").get("status"));
    }

    @Test
    void failedLetterIsRetriedWithPausesAndThenReported() {
        UUID id = paidOrder();
        doThrow(new MailSendException("нет связи")).when(mail).send(any(SimpleMailMessage.class));

        job.sendDueNotifications();
        job.sendDueNotifications();
        verify(mail, times(1)).send(any(SimpleMailMessage.class)); // сразу не повторяем

        long passed = 0;
        for (int minutes : new int[]{1, 5, 15, 60, 600, 600}) {
            passed += minutes * 60L + 1;
            advance(passed);
            job.sendDueNotifications();
        }
        verify(mail, times(OrderNotificationService.MAX_ATTEMPTS)).send(any(SimpleMailMessage.class));
        assertEquals("FAILED", letter(id, "PAYMENT_CONFIRMED").get("status"));
        assertEquals(1, count("SELECT COUNT(*) FROM audit_log WHERE order_id = ? AND event_type = 'ERROR'", id));
        assertEquals("PAID", order(id).get("status"), "ошибка почты не мешает заказу");
    }

    @Test
    void letterInterruptedByRestartIsSentAgain() {
        UUID id = paidOrder();
        // Приложение остановилось между «начали отправку» и ответом почты
        db.update("""
                INSERT INTO order_notifications(id, order_id, type, event_key, status, attempts, created_at, next_attempt_at)
                VALUES (?, ?, 'PAYMENT_CONFIRMED', 'PAYMENT_CONFIRMED', 'SENDING', 1, ?, ?)
                """, UUID.randomUUID(), id, Timestamp.from(now), Timestamp.from(now.plusSeconds(600)));
        doNothing().when(mail).send(any(SimpleMailMessage.class));

        job.sendDueNotifications();
        assertEquals("SENDING", letter(id, "PAYMENT_CONFIRMED").get("status"), "может быть, оно ещё отправляется");
        advance(601);
        job.sendDueNotifications();
        assertEquals("SENT", letter(id, "PAYMENT_CONFIRMED").get("status"));
        verify(mail, times(1)).send(any(SimpleMailMessage.class));
    }
}
