package com.example.taketoday.notification;

import com.example.taketoday.common.AppTime;
import com.example.taketoday.payment.AuditLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Отправка одного письма о заказе (п. 4.9 ТЗ, SPEC раздел 11). Таблица order_notifications хранит, что уже ушло.
 *
 * <ul>
 *     <li>не получилось — повторяем с растущей паузой, всего 5 попыток, потом запись в журнал событий;</li>
 *     <li>приложение остановилось посреди отправки — через 10 минут письмо отправится ещё раз;</li>
 *     <li>ошибка почты никогда не мешает оплате, отмене и возврату.</li>
 * </ul>
 */
@Service
public class OrderNotificationService {

    static final int MAX_ATTEMPTS = 5;
    /** Паузы после 1-й, 2-й, 3-й и 4-й неудачной попытки. */
    private static final List<Duration> RETRY_AFTER = List.of(
            Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1));
    /** Сколько письмо считается «отправляется»: больше любого ожидания SMTP из application.yml. */
    private static final Duration SENDING_LEASE = Duration.ofMinutes(10);

    private static final Logger log = LoggerFactory.getLogger(OrderNotificationService.class);

    private final JdbcTemplate db;
    private final JavaMailSender mail;
    private final Clock clock;
    private final AuditLog audit;
    private final String from;

    public OrderNotificationService(JdbcTemplate db, JavaMailSender mail, Clock clock, AuditLog audit,
                                    @Value("${app.mail-from}") String from) {
        this.db = db;
        this.mail = mail;
        this.clock = clock;
        this.audit = audit;
        this.from = from;
    }

    public void send(OrderNotificationType type, String eventKey, OrderNotification order) {
        if (!claim(type, eventKey, order.id())) {
            return;
        }
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(from);
            message.setTo(order.email());
            message.setSubject(subject(type));
            message.setText(text(type, order));
            mail.send(message);
        } catch (RuntimeException exception) {
            markFailed(type, eventKey, order.id(), exception);
            return;
        }
        markSent(eventKey, order.id());
    }

    private boolean claim(OrderNotificationType type, String eventKey, UUID orderId) {
        Instant now = clock.instant();
        Timestamp leaseEnd = Timestamp.from(now.plus(SENDING_LEASE));
        int inserted = db.update("""
                INSERT INTO order_notifications(id, order_id, type, event_key, status, attempts, created_at, next_attempt_at)
                VALUES (?, ?, ?, ?, 'SENDING', 1, ?, ?)
                ON CONFLICT DO NOTHING
                """, UUID.randomUUID(), orderId, type.name(), eventKey, Timestamp.from(now), leaseEnd);
        if (inserted == 1) {
            return true;
        }
        return db.update("""
                UPDATE order_notifications
                SET status = 'SENDING', attempts = attempts + 1, last_error = NULL, next_attempt_at = ?
                WHERE order_id = ? AND event_key = ? AND status IN ('FAILED', 'SENDING') AND attempts < ?
                  AND (next_attempt_at IS NULL OR next_attempt_at <= ?)
                """, leaseEnd, orderId, eventKey, MAX_ATTEMPTS, Timestamp.from(now)) == 1;
    }

    private void markSent(String eventKey, UUID orderId) {
        db.update("""
                UPDATE order_notifications
                SET status = 'SENT', sent_at = ?, last_error = NULL, next_attempt_at = NULL
                WHERE order_id = ? AND event_key = ?
                """, Timestamp.from(clock.instant()), orderId, eventKey);
    }

    private void markFailed(OrderNotificationType type, String eventKey, UUID orderId, RuntimeException error) {
        String message = error.getMessage() == null || error.getMessage().isBlank()
                ? "Неизвестная ошибка отправки" : error.getMessage();
        Integer attempts = db.queryForObject(
                "SELECT attempts FROM order_notifications WHERE order_id = ? AND event_key = ?",
                Integer.class, orderId, eventKey);
        boolean last = attempts == null || attempts >= MAX_ATTEMPTS;
        db.update("""
                UPDATE order_notifications
                SET status = 'FAILED', last_error = ?, next_attempt_at = ?
                WHERE order_id = ? AND event_key = ?
                """, message.substring(0, Math.min(message.length(), 500)),
                last ? null : Timestamp.from(clock.instant().plus(RETRY_AFTER.get(attempts - 1))), orderId, eventKey);
        log.warn("Письмо {} по заказу {} не отправлено (попытка {}): {}", type, orderId, attempts, message);
        if (last) {
            audit.log(AuditLog.ERROR, orderId, null, null,
                    "Письмо «" + subject(type) + "» не отправлено после " + MAX_ATTEMPTS + " попыток");
        }
    }

    private static String subject(OrderNotificationType type) {
        return switch (type) {
            case PAYMENT_CONFIRMED -> "TakeToday — заказ оплачен";
            case PICKUP_REMINDER -> "TakeToday — скоро заканчивается время выдачи";
            case ORDER_CANCELLED -> "TakeToday — заказ отменён";
            case REFUND_UPDATED -> "TakeToday — изменился статус возврата";
        };
    }

    private static String text(OrderNotificationType type, OrderNotification order) {
        String common = "Заказ №" + order.number() + "\n"
                + "Набор: " + order.title() + "\n"
                + "Заведение: " + order.establishmentName() + "\n"
                + "Адрес: " + order.address() + "\n"
                + "Количество: " + order.quantity() + "\n"
                + "Стоимость: " + order.amount() + " сом\n"
                + "Получение: " + AppTime.format(order.pickupStart()) + " — " + AppTime.format(order.pickupEnd());
        return switch (type) {
            // Чек (SPEC, раздел 11): номер, дата, заведение, набор, сумма, последние 4 цифры карты
            case PAYMENT_CONFIRMED -> common + "\n\nОплата подтверждена."
                    + (order.paidAt() == null ? "" : "\nДата оплаты: " + AppTime.format(order.paidAt()))
                    + (order.cardLast4() == null ? "" : "\nКарта: •••• " + order.cardLast4())
                    + "\nКод получения: " + order.codeGroups()
                    + "\nПокажите этот код сотруднику заведения при получении заказа.";
            case PICKUP_REMINDER -> common + "\n\nНапоминаем: время выдачи заказа скоро закончится.";
            case ORDER_CANCELLED -> common + "\n\nЗаказ отменён."
                    + (order.refundStatus().equals("NONE") ? "" : "\nСтатус возврата: " + refundText(order.refundStatus()) + ".");
            case REFUND_UPDATED -> common + "\n\nСтатус возврата денег: " + refundText(order.refundStatus()) + ".";
        };
    }

    private static String refundText(String status) {
        return switch (status) {
            case "PENDING" -> "ожидает обработки";
            case "COMPLETED" -> "выполнен";
            case "FAILED" -> "не выполнен, требуется обращение в поддержку";
            default -> "не требуется";
        };
    }

    public record OrderNotification(UUID id, String email, String title, String establishmentName,
                                    String address, int amount, int quantity, Instant pickupStart,
                                    Instant pickupEnd, String pickupCode, String status,
                                    String refundStatus, Instant paidAt, String cardLast4) {
        public String number() { return id.toString().substring(0, 8).toUpperCase(); }

        public String codeGroups() {
            return pickupCode == null ? "не сформирован" : pickupCode.substring(0, 3) + " " + pickupCode.substring(3);
        }
    }
}
