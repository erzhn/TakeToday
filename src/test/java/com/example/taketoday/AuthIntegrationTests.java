package com.example.taketoday;
import com.example.taketoday.auth.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.mock.web.MockHttpSession;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import java.util.*;
@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:auth;MODE=PostgreSQL;DB_CLOSE_DELAY=-1","spring.datasource.username=sa","spring.datasource.password=","spring.datasource.driver-class-name=org.h2.Driver","app.admin-email=","app.admin-password="})
@Import(AuthIntegrationTests.MailConfig.class)
class AuthIntegrationTests {
 @TestConfiguration static class MailConfig { @Bean CapturingMail mail(){return new CapturingMail();} }
 static class CapturingMail extends JavaMailSenderImpl {String code;boolean fail;@Override public void send(SimpleMailMessage message){if(fail)throw new org.springframework.mail.MailSendException("test");code=message.getText().substring(9,15);} }
 @Autowired WebApplicationContext context;@Autowired JdbcTemplate db;@Autowired CapturingMail mail;
 MockMvc mvc;
 @BeforeEach void setup(){mvc=MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();db.update("DELETE FROM auth_challenges");db.update("DELETE FROM password_recovery");db.update("DELETE FROM establishments");db.update("DELETE FROM accounts");db.update("DELETE FROM auth_throttle");mail.fail=false;}
 private String register(String role) throws Exception {return postJson("/api/auth/register","{\"email\":\"user@example.com\",\"password\":\"StrongPassword123\",\"name\":\"Покупатель\",\"role\":\""+role+"\",\"establishmentName\":\"Пекарня\",\"address\":\"Бишкек\",\"contact\":\"+996700123456\",\"workingHours\":\"9–18\"}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString();}
 private String id(String json){return json.split("\"challengeId\":\"")[1].split("\"")[0];}
 private ResultActions postJson(String url,String json)throws Exception{return mvc.perform(post(url).with(csrf()).contentType("application/json").content(json));}
 private ResultActions verify(String id,String code)throws Exception{return postJson("/api/auth/verify","{\"challengeId\":\""+id+"\",\"code\":\""+code+"\"}");}
 @Test void requiresEmailCodeAndPreventsReplay()throws Exception{String challenge=id(register("CUSTOMER"));mvc.perform(get("/api/customer/home")).andExpect(status().isUnauthorized());String code=mail.code;var result=verify(challenge,code).andExpect(status().isOk()).andExpect(jsonPath("$.role").value("CUSTOMER")).andReturn();var session=(MockHttpSession)result.getRequest().getSession(false);mvc.perform(get("/api/customer/home").session(session)).andExpect(status().isOk());mvc.perform(get("/api/staff/home").session(session)).andExpect(status().isForbidden());verify(challenge,code).andExpect(status().isBadRequest());}
 @Test void forbidsAdminRegistrationAndDuplicates()throws Exception{verify(id(register("CUSTOMER")),mail.code).andExpect(status().isOk());postJson("/api/auth/register","{\"email\":\"USER@example.com\",\"password\":\"StrongPassword123\",\"name\":\"User\",\"role\":\"CUSTOMER\"}").andExpect(status().isConflict());postJson("/api/auth/register","{\"email\":\"admin@example.com\",\"password\":\"StrongPassword123\",\"name\":\"User\",\"role\":\"ADMIN\"}").andExpect(status().isBadRequest());}
 @Test void limitsWrongCodesAndPasswordAttempts()throws Exception{String challenge=id(register("CUSTOMER"));String wrong="000000".equals(mail.code)?"000001":"000000";for(int i=0;i<5;i++)verify(challenge,wrong).andExpect(status().isBadRequest());verify(challenge,mail.code).andExpect(status().isBadRequest());}
 /** П. 5.2.4 ТЗ, SPEC раздел 14: пятый неверный пароль подряд закрывает вход на 5 минут. */
 @Test void fiveWrongPasswordsInRowBlockLoginForFiveMinutes()throws Exception{
  verify(id(register("CUSTOMER")),mail.code).andExpect(status().isOk());
  String wrong="{\"email\":\"user@example.com\",\"password\":\"WrongPassword\"}",right="{\"email\":\"user@example.com\",\"password\":\"StrongPassword123\"}";
  // Верный пароль обнуляет счётчик: считаем только неверные подряд
  for(int i=0;i<4;i++)postJson("/api/auth/login",wrong).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.message").value("Неверная почта или пароль."));
  postJson("/api/auth/login",right).andExpect(status().isOk());
  for(int i=0;i<4;i++)postJson("/api/auth/login",wrong).andExpect(status().isUnauthorized());
  postJson("/api/auth/login",wrong).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.message").value("Слишком много попыток. Попробуйте через 5 минут."));
  postJson("/api/auth/login",right).andExpect(status().isTooManyRequests());
  db.update("UPDATE auth_throttle SET login_blocked_until=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1)));
  postJson("/api/auth/login",right).andExpect(status().isOk());
  // Для незарегистрированной почты ответы те же — по ним нельзя узнать, есть ли учётная запись
  String unknown="{\"email\":\"nobody@example.com\",\"password\":\"WrongPassword\"}";
  for(int i=0;i<4;i++)postJson("/api/auth/login",unknown).andExpect(status().isUnauthorized());
  postJson("/api/auth/login",unknown).andExpect(status().isTooManyRequests());
 }
 @Test void passwordRecoveryLiftsLoginBlock()throws Exception{
  verify(id(register("CUSTOMER")),mail.code).andExpect(status().isOk());
  for(int i=0;i<5;i++)postJson("/api/auth/login","{\"email\":\"user@example.com\",\"password\":\"WrongPassword\"}");
  recoverPassword("NewPassword123").andExpect(status().isOk());
  postJson("/api/auth/login","{\"email\":\"user@example.com\",\"password\":\"NewPassword123\"}").andExpect(status().isOk());
 }
 private ResultActions recoverPassword(String password)throws Exception{
  String challenge=id(postJson("/api/auth/recovery/request","{\"email\":\"user@example.com\"}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
  String token=postJson("/api/auth/recovery/verify","{\"challengeId\":\""+challenge+"\",\"code\":\""+mail.code+"\"}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString().split("\"resetToken\":\"")[1].split("\"")[0];
  return postJson("/api/auth/recovery/reset","{\"challengeId\":\""+challenge+"\",\"resetToken\":\""+token+"\",\"password\":\""+password+"\"}");
 }
 @Test void expiresCodesAndChecksCsrf()throws Exception{String challenge=id(register("CUSTOMER"));db.update("UPDATE auth_challenges SET expires_at=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1)));verify(challenge,mail.code).andExpect(status().isBadRequest());mvc.perform(post("/api/auth/login").contentType("application/json").content("{}")).andExpect(status().isForbidden());}
 @Test void isolatesStaffEstablishmentAndGuest()throws Exception{String challenge=id(register("STAFF"));var result=verify(challenge,mail.code).andExpect(status().isOk()).andReturn();var session=(MockHttpSession)result.getRequest().getSession(false);mvc.perform(get("/api/staff/home").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Пекарня"));mvc.perform(get("/api/customer/home").session(session)).andExpect(status().isForbidden());mvc.perform(get("/api/auth/me")).andExpect(jsonPath("$.role").value("GUEST"));mvc.perform(post("/api/orders").with(csrf())).andExpect(status().isUnauthorized());}
 @Test void mailFailureRollsBackRegistration()throws Exception{mail.fail=true;postJson("/api/auth/register","{\"email\":\"user@example.com\",\"password\":\"StrongPassword123\",\"name\":\"User\",\"role\":\"CUSTOMER\"}").andExpect(status().isServiceUnavailable());assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM accounts",Integer.class));}
 @Test void resetsPasswordAndRevokesOldSession()throws Exception{String challenge=id(register("CUSTOMER"));var result=verify(challenge,mail.code).andExpect(status().isOk()).andReturn();var session=(MockHttpSession)result.getRequest().getSession(false);recoverPassword("NewPassword123").andExpect(status().isOk());mvc.perform(get("/api/customer/home").session(session)).andExpect(status().isUnauthorized());postJson("/api/auth/login","{\"email\":\"user@example.com\",\"password\":\"StrongPassword123\"}").andExpect(status().isUnauthorized());}

 @Test void enabledTwoFactorRequiresCode()throws Exception{String first=id(register("CUSTOMER"));verify(first,mail.code).andExpect(status().isOk());db.update("UPDATE accounts SET two_factor_enabled=TRUE");db.update("UPDATE auth_challenges SET sent_at=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(61)));String login=id(postJson("/api/auth/login","{\"email\":\"user@example.com\",\"password\":\"StrongPassword123\"}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString());mvc.perform(get("/api/auth/me")).andExpect(jsonPath("$.role").value("GUEST"));verify(login,mail.code).andExpect(status().isOk());}
 @Test void resendInvalidatesOldChallenge()throws Exception{String old=id(register("CUSTOMER"));String oldCode=mail.code;postJson("/api/auth/resend","{\"challengeId\":\""+old+"\"}").andExpect(status().isTooManyRequests());db.update("UPDATE auth_challenges SET sent_at=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(61)));String fresh=id(postJson("/api/auth/resend","{\"challengeId\":\""+old+"\"}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString());verify(old,oldCode).andExpect(status().isBadRequest());verify(fresh,mail.code).andExpect(status().isOk());}
 @Test void logoutAndBlockRevokeAccess()throws Exception{String challenge=id(register("CUSTOMER"));var result=verify(challenge,mail.code).andExpect(status().isOk()).andReturn();var session=(MockHttpSession)result.getRequest().getSession(false);mvc.perform(post("/api/auth/logout").session(session).with(csrf())).andExpect(status().isNoContent());assertTrue(session.isInvalid());db.update("UPDATE accounts SET two_factor_enabled=TRUE");db.update("UPDATE auth_challenges SET sent_at=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(61)));String login=id(postJson("/api/auth/login","{\"email\":\"user@example.com\",\"password\":\"StrongPassword123\"}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString());session=(MockHttpSession)verify(login,mail.code).andExpect(status().isOk()).andReturn().getRequest().getSession(false);db.update("UPDATE accounts SET blocked=TRUE");mvc.perform(get("/api/customer/home").session(session)).andExpect(status().isUnauthorized());}
 @Test void unverifiedEmailCanBeRegisteredAgain()throws Exception{register("STAFF");db.update("UPDATE auth_challenges SET sent_at=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(61)));
 postJson("/api/auth/register","{\"email\":\"user@example.com\",\"password\":\"OtherPassword123\",\"name\":\"Настоящий владелец\",\"role\":\"CUSTOMER\"}").andExpect(status().isOk());
 assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM accounts",Integer.class));assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM establishments",Integer.class));
 assertEquals("CUSTOMER",db.queryForObject("SELECT role FROM accounts",String.class));}
 @Test void staffContactMustBePhoneOrEmail()throws Exception{postJson("/api/auth/register","{\"email\":\"cafe@example.com\",\"password\":\"StrongPassword123\",\"name\":\"Кафе\",\"role\":\"STAFF\",\"establishmentName\":\"Кафе\",\"address\":\"Бишкек\",\"contact\":\"12345\",\"workingHours\":\"9–18\"}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("+996")));
 postJson("/api/auth/register","{\"email\":\"cafe@example.com\",\"password\":\"StrongPassword123\",\"name\":\"Кафе\",\"role\":\"STAFF\",\"establishmentName\":\"Кафе\",\"address\":\"Бишкек\",\"contact\":\"996555341289\",\"workingHours\":\"9–18\"}").andExpect(status().isOk());
 assertEquals("+996 555 341 289",db.queryForObject("SELECT contact FROM establishments",String.class));}
 @Test void optionalTwoFactorCanBeEnabledAndDisabledInProfile() throws Exception {
  String registration = id(register("CUSTOMER"));
  verify(registration, mail.code).andExpect(status().isOk());
  assertFalse(db.queryForObject("SELECT two_factor_enabled FROM accounts", Boolean.class));
  String credentials = "{\"email\":\"user@example.com\",\"password\":\"StrongPassword123\"}";
  // Обычный вход не зависит от отправки почты, даже сразу после регистрации.
  mail.fail = true;
  var oldSession = new MockHttpSession();
  var direct = mvc.perform(post("/api/auth/login").session(oldSession).with(csrf())
    .contentType("application/json").content(credentials))
    .andExpect(status().isOk()).andExpect(jsonPath("$.challengeId").doesNotExist())
    .andExpect(jsonPath("$.role").value("CUSTOMER")).andReturn();
  assertTrue(oldSession.isInvalid());
  var session = (MockHttpSession) direct.getRequest().getSession(false);
  mvc.perform(get("/api/customer/home").session(session)).andExpect(status().isOk());
  for (int i = 0; i < 11; i++) postJson("/api/auth/login", credentials).andExpect(status().isOk());
  mvc.perform(post("/profile").session(session).with(csrf()).param("name", "Покупатель")
    .param("twoFactorEnabled", "true")).andExpect(status().is3xxRedirection());
  assertTrue(db.queryForObject("SELECT two_factor_enabled FROM accounts", Boolean.class));
  mvc.perform(get("/profile").session(session)).andExpect(status().isOk())
    .andExpect(content().string(org.hamcrest.Matchers.matchesPattern(
      "(?s).*<input(?=[^>]*name=\"twoFactorEnabled\")(?=[^>]*checked=\"checked\")[^>]*>.*")));
  mail.fail = false;
  db.update("UPDATE auth_challenges SET sent_at=?", java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(61)));
  var pending = postJson("/api/auth/login", credentials).andExpect(status().isOk()).andReturn();
  var pendingSession = (MockHttpSession) pending.getRequest().getSession(false);
  if (pendingSession != null) mvc.perform(get("/api/customer/home").session(pendingSession)).andExpect(status().isUnauthorized());
  else mvc.perform(get("/api/customer/home")).andExpect(status().isUnauthorized());
  String challenge = id(pending.getResponse().getContentAsString());
  String correct = mail.code;
  verify(challenge, "000000".equals(correct) ? "000001" : "000000").andExpect(status().isBadRequest());
  var verified = verify(challenge, correct).andExpect(status().isOk()).andReturn();
  verify(challenge, correct).andExpect(status().isBadRequest());
  session = (MockHttpSession) verified.getRequest().getSession(false);
  mvc.perform(post("/profile").session(session).with(csrf()).param("name", "Покупатель")
    .param("_twoFactorEnabled", "on")).andExpect(status().is3xxRedirection());
  assertFalse(db.queryForObject("SELECT two_factor_enabled FROM accounts", Boolean.class));
  mail.fail = true;
  postJson("/api/auth/login", credentials).andExpect(status().isOk()).andExpect(jsonPath("$.role").value("CUSTOMER"));
  db.update("UPDATE accounts SET blocked=TRUE");
  postJson("/api/auth/login", credentials).andExpect(status().isForbidden())
    .andExpect(jsonPath("$.message").value("Учётная запись заблокирована администратором."));
  // Кто не знает пароль, о блокировке не узнаёт
  postJson("/api/auth/login", "{\"email\":\"user@example.com\",\"password\":\"WrongPassword\"}").andExpect(status().isUnauthorized());
 }

 @Test void unverifiedAccountStillNeedsRegistrationCode() throws Exception {
  register("CUSTOMER");
  db.update("UPDATE auth_challenges SET sent_at=?", java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(61)));
  var pending = postJson("/api/auth/login", "{\"email\":\"user@example.com\",\"password\":\"StrongPassword123\"}")
    .andExpect(status().isOk()).andExpect(jsonPath("$.challengeId").exists()).andExpect(jsonPath("$.role").doesNotExist()).andReturn();
  assertEquals("REGISTER", db.queryForObject("SELECT purpose FROM auth_challenges WHERE consumed=FALSE", String.class));
  verify(id(pending.getResponse().getContentAsString()), mail.code).andExpect(status().isOk());
 }

 @Test void validationErrorNamesTheField()throws Exception{postJson("/api/auth/register","{\"email\":\"not-an-email\",\"password\":\"short\",\"name\":\"User\",\"role\":\"CUSTOMER\"}").andExpect(status().isBadRequest())
 .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.allOf(org.hamcrest.Matchers.containsString("почту"),org.hamcrest.Matchers.containsString("Пароль"))));}
}
