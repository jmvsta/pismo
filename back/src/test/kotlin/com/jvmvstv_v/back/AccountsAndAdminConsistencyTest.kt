package com.jvmvstv_v.back

import com.jvmvstv_v.back.common.AuthException
import com.jvmvstv_v.back.common.AuthenticatedPrincipal
import com.jvmvstv_v.back.forum.model.CreateForumPostInput
import com.jvmvstv_v.back.forum.model.CreateForumReplyInput
import com.jvmvstv_v.back.forum.service.ForumService
import com.jvmvstv_v.back.questionnaire.model.QuestionnaireKind
import com.jvmvstv_v.back.questionnaire.model.SaveQuestionnaireTemplateInput
import com.jvmvstv_v.back.questionnaire.service.QuestionnaireService
import com.jvmvstv_v.back.user.email.EmailGateway
import com.jvmvstv_v.back.user.model.OauthProvider
import com.jvmvstv_v.back.user.model.RegisterInput
import com.jvmvstv_v.back.user.model.UserRole
import com.jvmvstv_v.back.user.repository.UserRepository
import com.jvmvstv_v.back.user.service.UserService
import org.assertj.core.api.Assertions.assertThat
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(
    properties = [
        "app.cors.allowed-origins=http://localhost",
        "app.stripe.api-key=sk_test_stub",
        "spring.security.oauth2.client.registration.google.client-id=test-client-id",
        "spring.security.oauth2.client.registration.google.client-secret=test-client-secret",
    ],
)
@Testcontainers
class AccountsAndAdminConsistencyTest {

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:14.24-alpine3.23")
    }

    @Autowired lateinit var userService: UserService
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var questionnaireService: QuestionnaireService
    @Autowired lateinit var forumService: ForumService
    @Autowired lateinit var dsl: DSLContext
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @MockitoSpyBean lateinit var emailGateway: EmailGateway

    @AfterEach
    fun tearDown() {
        dropFailureTriggers()
        SecurityContextHolder.clearContext()
    }

    @Nested
    inner class Sessions {

        @Test
        fun `logging in on a second device keeps the first device signed in`() {
            val email = registerUser()
            val phone = login(email)
            val laptop = login(email)

            assertThat(userRepository.findActiveUserByToken(phone)).isNotNull()
            assertThat(userRepository.findActiveUserByToken(laptop)).isNotNull()
        }

        @Test
        fun `logout ends only the session it is called from`() {
            val email = registerUser()
            val phone = login(email)
            val laptop = login(email)

            signInWithToken(phone)
            userService.logout()

            assertThat(userRepository.findActiveUserByToken(phone)).isNull()
            assertThat(userRepository.findActiveUserByToken(laptop)).isNotNull()
        }

        @Test
        fun `expired sessions of the user are removed on the next login`() {
            val email = registerUser()
            val old = login(email)
            dsl.execute("update user_sessions set expires_at = now() - interval '1 minute' where token = ?", old)

            login(email)

            assertThat(count("select count(*) from user_sessions where token = ?", old)).isZero()
        }
    }

    @Nested
    inner class RegistrationEmail {

        @Test
        fun `verification email is sent only after the registration commits`() {
            val email = uniqueEmail()
            failOn("user_sessions", "insert")

            assertThrows<Exception> { userService.register(registerInput(email)) }

            assertThat(count("select count(*) from users where email = ?", email)).isZero()
            assertThat(emailsSentTo(email)).isZero()
        }

        @Test
        fun `committed registration sends exactly one verification email`() {
            val email = registerUser()

            assertThat(emailsSentTo(email)).isEqualTo(1)
        }

        @Test
        fun `failing email delivery does not undo a committed registration`() {
            val email = uniqueEmail()
            Mockito.doThrow(IllegalStateException("mail server down"))
                .`when`(emailGateway).sendVerificationCode(anyString(), anyString())

            val user = userService.register(registerInput(email))

            assertThat(user.authToken).isNotNull()
            assertThat(count("select count(*) from users where email = ?", email)).isEqualTo(1)
        }
    }

    @Nested
    inner class OauthSignIn {

        @Test
        fun `two simultaneous first sign-ins with the same google account create one user`() {
            val email = uniqueEmail()
            val googleId = UUID.randomUUID().toString()

            val (first, second) = runOverlapping(
                first = { userService.loginWithOauth(OauthProvider.GOOGLE, googleId, email, "Tester") },
                second = { userService.loginWithOauth(OauthProvider.GOOGLE, googleId, email, "Tester") },
            )

            assertThat(first).isNull()
            assertThat(second).isNull()
            assertThat(count("select count(*) from users where email = ?", email)).isEqualTo(1)
            assertThat(count("select count(*) from user_oauth_accounts where provider_user_id = ?", googleId)).isEqualTo(1)
        }
    }

    @Nested
    inner class EmailVerificationAttempts {

        private fun signInFreshUser(): UUID {
            val email = registerUser()
            val token = login(email)
            signInWithToken(token)
            return userRepository.findActiveUserByToken(token)!!.id
        }

        private fun storedCode(userId: UUID) =
            dsl.fetchValue("select email_verification_code from users where id = ?", userId) as String

        private fun wrongCode(userId: UUID) = if (storedCode(userId) == "000000") "111111" else "000000"

        @Test
        fun `five wrong codes lock the code, even the right one is refused afterwards`() {
            val userId = signInFreshUser()
            val right = storedCode(userId)
            val wrong = wrongCode(userId)

            val messages = (1..5).map { assertThrows<AuthException> { userService.confirmEmail(wrong) }.message }

            assertThat(messages.first()).isEqualTo("Incorrect code. 4 attempt(s) left")
            assertThat(messages.last()).isEqualTo("Incorrect code. No attempts left -- request a new code")
            assertThrows<AuthException> { userService.confirmEmail(right) }
                .also { assertThat(it).hasMessage("Too many incorrect attempts -- request a new code") }
            assertThat(isVerified(userId)).isFalse()
        }

        @Test
        fun `a new code resets the attempts`() {
            val userId = signInFreshUser()
            repeat(5) { assertThrows<AuthException> { userService.confirmEmail(wrongCode(userId)) } }

            userService.resendVerificationCode()
            userService.confirmEmail(storedCode(userId))

            assertThat(isVerified(userId)).isTrue()
        }

        @Test
        fun `parallel guesses cannot use more than five attempts`() {
            val userId = signInFreshUser()
            val principal = SecurityContextHolder.getContext().authentication
            val wrong = wrongCode(userId)
            val pool = Executors.newFixedThreadPool(10)
            try {
                val calls = (1..20).map {
                    Callable {
                        SecurityContextHolder.getContext().authentication = principal
                        runCatching { userService.confirmEmail(wrong) }
                    }
                }
                pool.invokeAll(calls).forEach { it.get(10, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

            assertThat(count("select email_verification_attempts from users where id = ?", userId)).isEqualTo(5)
        }
    }

    @Nested
    inner class QuestionnaireTemplates {

        private val kind = QuestionnaireKind.EXPERIENCE

        private fun latestVersion() =
            count("select coalesce(max(version), 0) from questionnaire_versions where kind = 'experience'")

        private fun save(baseVersion: Int) = questionnaireService.saveTemplate(
            SaveQuestionnaireTemplateInput(kind, """{"sections":[],"questions":[]}""", baseVersion),
        )

        @Test
        fun `saving from the latest version publishes the next one`() {
            loginAsAdmin()
            val base = latestVersion()

            val saved = save(base)

            assertThat(saved.version).isEqualTo(base + 1)
            assertThat(count("select count(*) from questionnaire_versions where kind = 'experience' and is_active")).isEqualTo(1)
        }

        @Test
        fun `saving from an outdated version is refused`() {
            loginAsAdmin()
            val base = latestVersion()
            save(base)

            assertThrows<AuthException> { save(base) }

            assertThat(latestVersion()).isEqualTo(base + 1)
        }

        @Test
        fun `two admins saving from the same version at once publish one version`() {
            val admin = loginAsAdmin()
            val base = latestVersion()

            val (first, second) = runOverlapping(
                first = { signIn(admin, UserRole.ADMIN); save(base) },
                second = { signIn(admin, UserRole.ADMIN); save(base) },
            )

            assertThat(first).isNull()
            assertThat(second).isInstanceOf(AuthException::class.java)
            assertThat(latestVersion()).isEqualTo(base + 1)
            assertThat(count("select count(*) from questionnaire_versions where kind = 'experience' and is_active")).isEqualTo(1)
        }
    }

    @Nested
    inner class ThankingYourself {

        @Test
        fun `authors can thank their own post and reply once`() {
            val author = createUser()
            signIn(author)
            val post = forumService.createPost(CreateForumPostInput(1, "Mine", "Body", null))
            val reply = forumService.createReply(CreateForumReplyInput(post.id, null, "My reply", null))

            forumService.thankPost(post.id)
            forumService.thankPost(post.id)
            forumService.thankReply(reply.id)

            assertThat(count("select thanks_count from forum_posts where id = ?", post.id)).isEqualTo(1)
            assertThat(count("select thanks_count from forum_replies where id = ?", reply.id)).isEqualTo(1)
        }
    }

    private fun uniqueEmail() = "acc_${UUID.randomUUID().toString().take(8)}@example.test"

    private fun registerInput(email: String) =
        RegisterInput(email.substringBefore('@'), email, "Password1", null, true)

    private fun registerUser(): String {
        val email = uniqueEmail()
        userService.register(registerInput(email))
        return email
    }

    private fun login(email: String): String =
        userService.login(com.jvmvstv_v.back.user.model.LoginInput(email, "Password1")).authToken!!

    private fun createUser(role: String = "USER"): UUID {
        val id = UUID.randomUUID()
        val tag = id.toString().take(8)
        dsl.execute(
            "insert into users (id, nickname, email, role, rules_accepted_at) values (?, ?, ?, ?, now())",
            id, "user_$tag", "$tag@example.test", role,
        )
        return id
    }

    private fun loginAsAdmin(): UUID = createUser("ADMIN").also { signIn(it, UserRole.ADMIN) }

    private fun signIn(userId: UUID, role: UserRole = UserRole.USER) {
        val principal = AuthenticatedPrincipal(userId, "$userId@example.test", role, true)
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun signInWithToken(token: String) {
        val principal = userRepository.findActiveUserByToken(token)!!
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun emailsSentTo(email: String): Int =
        Mockito.mockingDetails(emailGateway).invocations
            .count { it.method.name == "sendVerificationCode" && it.arguments[0] == email }

    private fun isVerified(userId: UUID): Boolean =
        dsl.fetchValue("select email_verified_at is not null from users where id = ?", userId) as Boolean

    private fun runOverlapping(first: () -> Any?, second: () -> Any?): Pair<Throwable?, Throwable?> {
        val firstDone = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val a = pool.submit {
                TransactionTemplate(transactionManager).executeWithoutResult {
                    first()
                    firstDone.countDown()
                    check(releaseFirst.await(10, TimeUnit.SECONDS)) { "first was never released" }
                }
            }
            check(firstDone.await(10, TimeUnit.SECONDS)) { "first never finished its work" }
            val b = pool.submit { second() }
            awaitSomeoneBlockedOnALock()
            releaseFirst.countDown()
            return outcome { a.get(10, TimeUnit.SECONDS) } to outcome { b.get(10, TimeUnit.SECONDS) }
        } finally {
            releaseFirst.countDown()
            pool.shutdownNow()
        }
    }

    private fun outcome(block: () -> Any?): Throwable? =
        try {
            block(); null
        } catch (ex: ExecutionException) {
            ex.cause
        }

    private fun awaitSomeoneBlockedOnALock() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val waiting = count(
                "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'",
            )
            if (waiting > 0) return
            Thread.sleep(20)
        }
        error("Second caller never blocked on the first one's lock")
    }

    private val injectedTriggers = mutableListOf<Pair<String, String>>()

    private fun failOn(table: String, event: String) {
        val name = "test_fail_accounts_${injectedTriggers.size}"
        dsl.execute(
            """
            create or replace function $name() returns trigger language plpgsql as $$
            begin raise exception 'injected failure: % on %', tg_op, tg_table_name; end $$
            """.trimIndent(),
        )
        dsl.execute("create trigger $name before $event on $table for each row execute function $name()")
        injectedTriggers += name to table
    }

    private fun dropFailureTriggers() {
        injectedTriggers.forEach { (name, table) ->
            dsl.execute("drop trigger if exists $name on $table")
            dsl.execute("drop function if exists $name()")
        }
        injectedTriggers.clear()
    }

    private fun count(sql: String, vararg args: Any): Int = (dsl.fetchValue(sql, *args) as Number).toInt()
}
