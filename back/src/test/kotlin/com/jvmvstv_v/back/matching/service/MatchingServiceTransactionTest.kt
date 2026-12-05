package com.jvmvstv_v.back.matching.service

import com.jvmvstv_v.back.common.AuthException
import com.jvmvstv_v.back.common.AuthenticatedPrincipal
import com.jvmvstv_v.back.matching.repository.MatchingRepository
import com.jvmvstv_v.back.notification.service.NotificationService
import com.jvmvstv_v.back.user.model.UserRole
import com.jvmvstv_v.back.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID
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
class MatchingServiceTransactionTest {

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:14.24-alpine3.23")
    }

    @Autowired lateinit var matchingService: MatchingService
    @Autowired lateinit var matchingRepository: MatchingRepository
    @Autowired lateinit var notificationService: NotificationService
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var dsl: DSLContext
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private val nonTransactionalService: MatchingService by lazy {
        MatchingServiceImpl(matchingRepository, notificationService, userRepository)
    }

    private lateinit var alice: UUID
    private lateinit var bob: UUID
    private lateinit var stranger: UUID

    @BeforeEach
    fun setUp() {
        dsl.execute("update users set role = 'USER' where role = 'MODERATOR'")
        alice = createUser()
        bob = createUser()
        stranger = createUser()
    }

    @AfterEach
    fun tearDown() {
        dropFailureTriggers()
        SecurityContextHolder.clearContext()
    }

    @Nested
    inner class SendRequest {

        @Test
        fun `failing notification insert rolls back the request`() {
            loginAs(alice)
            failOn("notifications", "insert")

            assertThrows<Exception> { matchingService.sendPenPalRequest(bob, "hi") }

            assertThat(countRequests(alice, bob)).isZero()
        }

        @Test
        fun `without a transaction the same failure leaves a request bob is never told about`() {
            loginAs(alice)
            failOn("notifications", "insert")

            assertThrows<Exception> { nonTransactionalService.sendPenPalRequest(bob, "hi") }

            assertThat(countRequests(alice, bob, "PENDING")).isEqualTo(1)
            assertThat(countNotifications(bob, "PEN_PAL_REQUEST")).isZero()
        }

        @Test
        fun `request to a missing or suspended user is refused instead of failing with a 500`() {
            val suspended = createUser(status = "SUSPENDED")
            loginAs(alice)

            assertThrows<AuthException> { matchingService.sendPenPalRequest(UUID.randomUUID(), null) }
                .also { assertThat(it).hasMessage("User not found") }
            assertThrows<AuthException> { matchingService.sendPenPalRequest(suspended, null) }
                .also { assertThat(it).hasMessage("This user can't receive pen pal requests") }
        }

        @Test
        fun `double send creates one request and a clear error instead of a 500`() {
            val (_, second) = runOverlapping(
                first = { asUser(alice) { matchingService.sendPenPalRequest(bob, "hi") } },
                second = { asUser(alice) { matchingService.sendPenPalRequest(bob, "hi") } },
            )

            assertThat(second).isInstanceOf(AuthException::class.java)
                .hasMessage("You already have a pending request to this person")
            assertThat(countRequests(alice, bob)).isEqualTo(1)
        }

        @Test
        fun `simultaneous mutual requests end in one connection, not two pending requests`() {
            val (first, second) = runOverlapping(
                first = { asUser(alice) { matchingService.sendPenPalRequest(bob, "hi bob") } },
                second = { asUser(bob) { matchingService.sendPenPalRequest(alice, "hi alice") } },
            )

            assertThat(first).isNull()
            assertThat(second).isNull()
            assertThat(countActiveConnections(alice, bob)).isEqualTo(1)
            assertThat(countRequests(alice, bob, "PENDING") + countRequests(bob, alice, "PENDING")).isZero()
        }
    }

    @Nested
    inner class RespondAndCancel {

        @Test
        fun `failing notification on accept rolls back the acceptance and the connection`() {
            val requestId = pendingRequest(alice, bob)
            loginAs(bob)
            failOn("notifications", "insert")

            assertThrows<Exception> { matchingService.respondToPenPalRequest(requestId, true) }

            assertThat(requestStatus(requestId)).isEqualTo("PENDING")
            assertThat(countActiveConnections(alice, bob)).isZero()
        }

        @Test
        fun `without a transaction the same failure connects them but alice is never told`() {
            val requestId = pendingRequest(alice, bob)
            loginAs(bob)
            failOn("notifications", "insert")

            assertThrows<Exception> { nonTransactionalService.respondToPenPalRequest(requestId, true) }

            assertThat(requestStatus(requestId)).isEqualTo("ACCEPTED")
            assertThat(countActiveConnections(alice, bob)).isEqualTo(1)
            assertThat(countNotifications(alice, "PEN_PAL_ACCEPTED")).isZero()
        }

        @Test
        fun `double accept creates one connection and a clear error instead of a 500`() {
            val requestId = pendingRequest(alice, bob)

            val (_, second) = runOverlapping(
                first = { asUser(bob) { matchingService.respondToPenPalRequest(requestId, true) } },
                second = { asUser(bob) { matchingService.respondToPenPalRequest(requestId, true) } },
            )

            assertThat(second).isInstanceOf(AuthException::class.java)
            assertThat(countActiveConnections(alice, bob)).isEqualTo(1)
            assertThat(countNotifications(alice, "PEN_PAL_ACCEPTED")).isEqualTo(1)
        }

        @Test
        fun `cancel racing an accept cannot cancel an accepted request`() {
            val requestId = pendingRequest(alice, bob)

            val (_, cancel) = runOverlapping(
                first = { asUser(bob) { matchingService.respondToPenPalRequest(requestId, true) } },
                second = { asUser(alice) { matchingService.cancelPenPalRequest(requestId) } },
            )

            assertThat(cancel).isInstanceOf(AuthException::class.java).hasMessage("This request is no longer pending")
            assertThat(requestStatus(requestId)).isEqualTo("ACCEPTED")
            assertThat(countActiveConnections(alice, bob)).isEqualTo(1)
        }

        @Test
        fun `only the addressee responds and only the requester cancels`() {
            val requestId = pendingRequest(alice, bob)

            loginAs(stranger)
            assertThrows<AuthException> { matchingService.respondToPenPalRequest(requestId, true) }
            assertThrows<AuthException> { matchingService.cancelPenPalRequest(requestId) }
            loginAs(alice)
            assertThrows<AuthException> { matchingService.respondToPenPalRequest(requestId, true) }

            assertThat(requestStatus(requestId)).isEqualTo("PENDING")
        }
    }

    @Nested
    inner class EndConnection {

        @Test
        fun `ending twice at the same time ends it once`() {
            val connectionId = connect(alice, bob)

            val (_, second) = runOverlapping(
                first = { asUser(alice) { matchingService.endConnection(connectionId) } },
                second = { asUser(bob) { matchingService.endConnection(connectionId) } },
            )

            assertThat(second).isInstanceOf(AuthException::class.java).hasMessage("This connection has already ended")
            assertThat(endedBy(connectionId)).isEqualTo(alice)
        }

        @Test
        fun `stranger cannot end someone else's connection`() {
            val connectionId = connect(alice, bob)
            loginAs(stranger)

            assertThrows<AuthException> { matchingService.endConnection(connectionId) }
            assertThat(countActiveConnections(alice, bob)).isEqualTo(1)
        }
    }

    @Nested
    inner class HideProfile {

        @Test
        fun `cannot hide yourself or a user that does not exist`() {
            loginAs(alice)

            assertThrows<AuthException> { matchingService.hideProfile(alice) }
            assertThrows<AuthException> { matchingService.hideProfile(UUID.randomUUID()) }
            matchingService.hideProfile(bob)

            assertThat(count("select count(*) from user_profile_hides where user_id = ?", alice)).isEqualTo(1)
        }
    }

    @Nested
    inner class LetterFromModerators {

        private lateinit var mod1: UUID
        private lateinit var mod2: UUID

        @BeforeEach
        fun moderators() {
            mod1 = createUser(role = "MODERATOR")
            mod2 = createUser(role = "MODERATOR")
        }

        /** Fails the notification of whichever moderator is reached second. */
        private fun failOnSecondModerator() = failOn(
            "notifications", "insert",
            condition = "new.user_id in ('$mod1', '$mod2') and exists " +
                "(select 1 from notifications where user_id in ('$mod1', '$mod2'))",
        )

        @Test
        fun `failure at the second moderator rolls back the first one too`() {
            failOnSecondModerator()
            loginAs(alice)

            assertThrows<Exception> { matchingService.requestLetterFromModerators() }

            assertThat(countActiveConnections(alice, mod1) + countActiveConnections(alice, mod2)).isZero()
            assertThat(countRequests(alice, mod1) + countRequests(alice, mod2)).isZero()
        }

        @Test
        fun `without a transaction the same failure connects both but one moderator is never told`() {
            failOnSecondModerator()
            loginAs(alice)

            assertThrows<Exception> { nonTransactionalService.requestLetterFromModerators() }

            assertThat(countActiveConnections(alice, mod1) + countActiveConnections(alice, mod2)).isEqualTo(2)
            assertThat(countNotifications(mod1, "PEN_PAL_REQUEST") + countNotifications(mod2, "PEN_PAL_REQUEST"))
                .isEqualTo(1)
        }

        @Test
        fun `double click connects to each moderator once, without an error`() {
            val (first, second) = runOverlapping(
                first = { asUser(alice) { matchingService.requestLetterFromModerators() } },
                second = { asUser(alice) { matchingService.requestLetterFromModerators() } },
            )

            assertThat(first).isNull()
            assertThat(second).isNull()
            assertThat(countActiveConnections(alice, mod1)).isEqualTo(1)
            assertThat(countActiveConnections(alice, mod2)).isEqualTo(1)
        }

        @Test
        fun `notification names the user even when the reused pending request came from the moderator`() {
            pendingRequest(mod1, alice) // the moderator reached out first and alice never answered
            loginAs(alice)

            matchingService.requestLetterFromModerators()

            assertThat(countActiveConnections(alice, mod1)).isEqualTo(1)
            assertThat(dsl.fetchValue("select body from notifications where user_id = ? and type = 'PEN_PAL_REQUEST'", mod1))
                .isEqualTo("${nickname(alice)} asked to be sent a letter")
        }

        @Test
        fun `suspended moderators are not asked`() {
            dsl.execute("update users set status = 'SUSPENDED' where id = ?", mod2)
            loginAs(alice)

            matchingService.requestLetterFromModerators()

            assertThat(countActiveConnections(alice, mod1)).isEqualTo(1)
            assertThat(countActiveConnections(alice, mod2)).isZero()
        }
    }

    // ---- fixtures ---------------------------------------------------------------------------

    private fun createUser(role: String = "USER", status: String = "ACTIVE"): UUID {
        val id = UUID.randomUUID()
        val tag = id.toString().take(8)
        dsl.execute(
            "insert into users (id, nickname, email, role, status, rules_accepted_at) values (?, ?, ?, ?, ?, now())",
            id, "user_$tag", "$tag@example.test", role, status,
        )
        return id
    }

    private fun loginAs(userId: UUID) {
        val principal = AuthenticatedPrincipal(userId, "$userId@example.test", UserRole.USER, true)
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun <T> asUser(userId: UUID, block: () -> T): T {
        loginAs(userId)
        return block()
    }

    private fun pendingRequest(from: UUID, to: UUID): UUID = asUser(from) { matchingService.sendPenPalRequest(to, null).id }

    private fun connect(a: UUID, b: UUID): UUID {
        val requestId = pendingRequest(a, b)
        asUser(b) { matchingService.respondToPenPalRequest(requestId, true) }
        return dsl.fetchValue("select id from pen_pal_connections where request_id = ?", requestId) as UUID
    }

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

    // ---- failure injection ------------------------------------------------------------------

    private val injectedTriggers = mutableListOf<Pair<String, String>>()

    private fun failOn(table: String, event: String, condition: String = "true") {
        val name = "test_fail_matching_${injectedTriggers.size}"
        dsl.execute(
            """
            create or replace function $name() returns trigger language plpgsql as $$
            begin
                if $condition then raise exception 'injected failure: % on %', tg_op, tg_table_name; end if;
                return new;
            end $$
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

    // ---- assertion helpers (each its own autocommit statement) ------------------------------

    private fun count(sql: String, vararg args: Any): Int = (dsl.fetchValue(sql, *args) as Number).toInt()

    private fun countRequests(from: UUID, to: UUID, status: String? = null): Int =
        if (status == null) {
            count("select count(*) from pen_pal_requests where requester_id = ? and addressee_id = ?", from, to)
        } else {
            count(
                "select count(*) from pen_pal_requests where requester_id = ? and addressee_id = ? and status = ?",
                from, to, status,
            )
        }

    private fun countActiveConnections(a: UUID, b: UUID): Int = count(
        "select count(*) from pen_pal_connections where ended_at is null and " +
            "((user_a_id = ? and user_b_id = ?) or (user_a_id = ? and user_b_id = ?))",
        a, b, b, a,
    )

    private fun requestStatus(requestId: UUID): String =
        dsl.fetchValue("select status from pen_pal_requests where id = ?", requestId) as String

    private fun countNotifications(userId: UUID, type: String) =
        count("select count(*) from notifications where user_id = ? and type = ?", userId, type)

    private fun nickname(userId: UUID): String =
        dsl.fetchValue("select nickname from users where id = ?", userId) as String

    private fun endedBy(connectionId: UUID): UUID? =
        dsl.fetchValue("select ended_by_id from pen_pal_connections where id = ?", connectionId) as UUID?
}
