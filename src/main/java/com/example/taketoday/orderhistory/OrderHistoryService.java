package com.example.taketoday.orderhistory;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** «Мои заказы» и «Заказы заведения» (п. 4.8.3, 4.8.4 ТЗ). История — по страницам, она растёт без ограничений. */
@Service
public class OrderHistoryService {

    static final int PAGE_SIZE = 20;

    /** @param number номер страницы с нуля */
    public record Page(List<OrderHistoryEntry> orders, int number, boolean hasNext) {
    }

    private final JdbcTemplate db;
    private final Clock clock;

    public OrderHistoryService(JdbcTemplate db, @Qualifier("reservationClock") Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    /** Ждут оплаты или выдачи. Их всегда немного, поэтому показываем все. */
    public List<OrderHistoryEntry> currentCustomerOrders(UUID customerId) {
        Instant now = clock.instant();
        return db.query(BASE_SQL + " WHERE r.customer_id = ? AND " + CURRENT + " ORDER BY r.created_at DESC",
                mapper(now), customerId, Timestamp.from(now));
    }

    public Page completedCustomerOrders(UUID customerId, int page) {
        Instant now = clock.instant();
        return page(BASE_SQL + " WHERE r.customer_id = ? AND NOT (" + CURRENT + ") ORDER BY r.created_at DESC",
                page, now, customerId, Timestamp.from(now));
    }

    /** Сначала текущие заказы, потом история. */
    public Page staffOrders(UUID staffId, int page) {
        Instant now = clock.instant();
        return page(BASE_SQL + " JOIN offers o2 ON o2.id = r.offer_id "
                        + "JOIN establishments e2 ON e2.id = o2.establishment_id WHERE e2.owner_id = ? "
                        + "ORDER BY CASE WHEN " + CURRENT + " THEN 0 ELSE 1 END, r.created_at DESC",
                page, now, staffId, Timestamp.from(now));
    }

    /** Читаем на одну строку больше, чтобы узнать, есть ли следующая страница. */
    private Page page(String sql, int page, Instant now, Object... args) {
        List<OrderHistoryEntry> rows = db.query(
                sql + ", r.id LIMIT " + (PAGE_SIZE + 1) + " OFFSET " + (long) page * PAGE_SIZE, mapper(now), args);
        boolean hasNext = rows.size() > PAGE_SIZE;
        return new Page(hasNext ? rows.subList(0, PAGE_SIZE) : rows, page, hasNext);
    }

    private static final String CURRENT = "r.status IN ('AWAITING_PAYMENT', 'PAID') AND r.pickup_end > ?";

    private static final String BASE_SQL = """
            SELECT r.id, r.title, r.establishment_name, r.address, r.amount, r.quantity,
                   r.created_at, r.expires_at, r.pickup_start, r.pickup_end, r.pickup_code, r.status, r.cancel_reason,
                   r.refund_status,
                   a.name AS customer_name, a.email AS customer_email
            FROM reservation_orders r
            JOIN accounts a ON a.id = r.customer_id
            """;

    private static RowMapper<OrderHistoryEntry> mapper(Instant now) {
        return (rs, row) -> new OrderHistoryEntry(
                    rs.getObject("id", UUID.class), rs.getString("title"), rs.getString("establishment_name"),
                    rs.getString("address"), rs.getInt("amount"), rs.getInt("quantity"),
                    rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("pickup_start").toInstant(),
                    rs.getTimestamp("pickup_end").toInstant(), rs.getString("pickup_code"), rs.getString("status"),
                    rs.getString("cancel_reason"), rs.getString("refund_status"),
                    rs.getString("customer_name"), rs.getString("customer_email"),
                    rs.getTimestamp("expires_at").toInstant(), now);
    }
}
