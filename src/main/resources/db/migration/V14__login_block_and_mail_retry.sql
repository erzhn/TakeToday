-- П. 5.2.4 ТЗ: 5 неверных паролей подряд — вход для этой почты закрыт на 5 минут.
-- Отдельно от attempts / window_start: те ограничивают частоту писем с кодами.
ALTER TABLE auth_throttle ADD COLUMN failed_logins INTEGER NOT NULL DEFAULT 0;
ALTER TABLE auth_throttle ADD COLUMN login_blocked_until TIMESTAMP WITH TIME ZONE;

-- Письма о заказах: когда можно повторить отправку. SENDING — до этого времени письмо считается отправляемым
-- (если приложение упало посреди отправки, письмо не потеряется), FAILED — пауза перед следующей попыткой.
ALTER TABLE order_notifications ADD COLUMN next_attempt_at TIMESTAMP WITH TIME ZONE;
UPDATE order_notifications SET next_attempt_at = created_at WHERE status <> 'SENT';
