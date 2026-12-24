package com.example.taketoday.notification;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Письма о заказах (п. 4.9 ТЗ). Каждые 5 секунд берём только те заказы, по которым письмо ещё не ушло
 * и подошло время попытки, — старые заказы повторно не перебираем. Попытки и паузы — в OrderNotificationService.
 */
@Component
@ConditionalOnProperty(name = "app.notifications.enabled", havingValue = "true", matchIfMissing = true)
public class OrderNotificationJob {

    private static final long REMINDER_SECONDS = 30 * 60;
    /** Не больше писем одного вида за проход, остальные — в следующем. */
    private static final int BATCH = 50;

    private final JdbcTemplate db;
    private final Clock clock;
    private final OrderNotificationService notifications;
    private final boolean enabled;

    public OrderNotificationJob(JdbcTemplate db, Clock clock, OrderNotificationService notifications,
                                @Value("${app.reservations.expiry-enabled:true}") boolean enabled) {
        this.db = db;
        this.clock = clock;
        this.notifications = notifications;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 5000)
    public void sendDueNotifications() {
        if (!enabled) {
            return;
        }
        Instant now = clock.instant();
        if (now == null) {
            return;
        }
        send(OrderNotificationType.PAYMENT_CONFIRMED, "'PAYMENT_CONFIRMED'", now, "r.status = 'PAID'");
        send(OrderNotificationType.PICKUP_REMINDER, "'PICKUP_REMINDER'", now,
                "r.status = 'PAID' AND r.pickup_end > ? AND r.pickup_end <= ?",
                Timestamp.from(now), Timestamp.from(now.plusSeconds(REMINDER_SECONDS)));
        // Письмо об отмене — только по оплаченным заказам: неоплаченная бронь, которая истекла за 3 минуты
        // или которую покупатель сам отменил, письма не требует
        send(OrderNotificationType.ORDER_CANCELLED, "'ORDER_CANCELLED'", now,
                "r.status = 'CANCELLED' AND r.paid_at IS NOT NULL");
        // Каждое изменение возврата — отдельное письмо, поэтому в ключе есть статус
        send(OrderNotificationType.REFUND_UPDATED, "'REFUND_UPDATED:' || r.refund_status", now,
                "r.refund_status IN ('PENDING', 'COMPLETED', 'FAILED')");
    }

    /** @param eventKey SQL-выражение ключа письма: по нему одно и то же письмо не уходит дважды */
    private void send(OrderNotificationType type, String eventKey, Instant now, String condition, Object... arguments) {
        String sql = """
                SELECT r.id, a.email, r.title, r.establishment_name, r.address, r.amount, r.quantity,
                       r.pickup_start, r.pickup_end, r.pickup_code, r.status, r.refund_status, r.paid_at,
                       (SELECT p.card_last4 FROM payments p WHERE p.order_id = r.id AND p.status = 'SUCCEEDED'
                        ORDER BY p.completed_at LIMIT 1) AS card_last4,
                       %1$s AS event_key
                FROM reservation_orders r
                JOIN accounts a ON a.id = r.customer_id
                WHERE %2$s
                  AND NOT EXISTS (SELECT 1 FROM order_notifications n
                                  WHERE n.order_id = r.id AND n.event_key = %1$s
                                    AND (n.status = 'SENT' OR n.attempts >= ? OR n.next_attempt_at > ?))
                ORDER BY r.created_at
                LIMIT %3$d
                """.formatted(eventKey, condition, BATCH);
        List<Object> args = new ArrayList<>(List.of(arguments));
        args.add(OrderNotificationService.MAX_ATTEMPTS);
        args.add(Timestamp.from(now));
        // Сначала читаем список целиком, потом отправляем: пока идёт почта, соединение с базой не занято
        Map<String, OrderNotificationService.OrderNotification> due = new LinkedHashMap<>();
        db.query(sql, rs -> {
            Timestamp paidAt = rs.getTimestamp("paid_at");
            due.put(rs.getString("id") + "/" + rs.getString("event_key"), new OrderNotificationService.OrderNotification(
                    rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("title"),
                    rs.getString("establishment_name"), rs.getString("address"), rs.getInt("amount"),
                    rs.getInt("quantity"), rs.getTimestamp("pickup_start").toInstant(),
                    rs.getTimestamp("pickup_end").toInstant(), rs.getString("pickup_code"),
                    rs.getString("status"), rs.getString("refund_status"),
                    paidAt == null ? null : paidAt.toInstant(), rs.getString("card_last4")));
        }, args.toArray());
        due.forEach((key, order) -> notifications.send(type, key.substring(key.indexOf('/') + 1), order));
    }
}
