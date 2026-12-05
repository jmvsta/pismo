package com.jvmvstv_v.back.letters.service

import com.jvmvstv_v.back.badges.service.LetterRankBadgeService
import com.jvmvstv_v.back.common.AuthException
import com.jvmvstv_v.back.common.AuthenticatedPrincipal
import com.jvmvstv_v.back.letters.model.CreateLetterInput
import com.jvmvstv_v.back.letters.model.LetterStatus
import com.jvmvstv_v.back.letters.model.SubmitLetterFeedbackInput
import com.jvmvstv_v.back.letters.repository.LetterRepository
import com.jvmvstv_v.back.matching.repository.MatchingRepository
import com.jvmvstv_v.back.notification.service.NotificationService
import com.jvmvstv_v.back.notification.websocket.NotificationSocketRegistry
import com.jvmvstv_v.back.user.model.UserRole
import org.assertj.core.api.Assertions.assertThat
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * LetterService against a real PostgreSQL (Testcontainers, Flyway-migrated) with real Spring
 * transactions; the test methods are deliberately NOT @Transactional, so every statement commits
 * or rolls back as in production. Failures are injected in the database with test-only triggers.
 * "Without a transaction" scenarios use a hand-built LetterServiceImpl: no Spring proxy, so its
 * @Transactional annotations do nothing and each statement autocommits.
 *
 * The websocket registry is a Mockito spy, so the tests can see exactly when a push happens.
 */
@SpringBootTest(
    properties = [
        "app.cors.allowed-origins=http://localhost",
        "app.stripe.api-key=sk_test_stub",
        "spring.security.oauth2.client.registration.google.client-id=test-client-id",
        "spring.security.oauth2.client.registration.google.client-secret=test-client-secret",
    ],
)
@Testcontainers
class LetterServiceTransactionTest {

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:14.24-alpine3.23")
    }

    @Autowired lateinit var letterService: LetterService
    @Autowired lateinit var letterRepository: LetterRepository
    @Autowired lateinit var matchingRepository: MatchingRepository
    @Autowired lateinit var letterRankBadgeService: LetterRankBadgeService
    @Autowired lateinit var notificationService: NotificationService
    @Autowired lateinit var dsl: DSLContext
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @MockitoSpyBean lateinit var socketRegistry: NotificationSocketRegistry

    private val nonTransactionalService: LetterService by lazy {
        LetterServiceImpl(letterRepository, matchingRepository, letterRankBadgeService, notificationService)
    }

    private lateinit var sender: UUID
    private lateinit var recipient: UUID
    private lateinit var stranger: UUID
    private lateinit var connectionId: UUID

    @BeforeEach
    fun setUp() {
        sender = createUser()
        recipient = createUser()
        stranger = createUser()
        connectionId = createConnection(sender, recipient)
    }

    @AfterEach
    fun tearDown() {
        dropFailureTriggers()
        SecurityContextHolder.clearContext()
    }

    // ---- 1. atomicity ---------------------------------------------------------------------

    @Nested
    inner class CreateLetter {

        @Test
        fun `failing status event insert rolls back the draft`() {
            loginAs(sender)
            failOn("letter_status_events", "insert")

            assertThrows<Exception> { letterService.createLetter(letterInput()) }

            assertThat(countLettersFrom(sender)).isZero()
        }

        // The status UPDATE autocommits before the event INSERT fails: the recipient gets a letter
        // that looks sent, with no status history and no notification.
        @Test
        fun `without a transaction the same failure leaves a sent letter with no history or notification`() {
            loginAs(sender)
            failOn("letter_status_events", "insert")

            assertThrows<Exception> { nonTransactionalService.createLetter(letterInput()) }

            assertThat(letterStatuses(sender)).containsExactly("SENT")
            val letterId = dsl.fetchValue("select id from letters where sender_id = ?", sender) as UUID
            assertThat(count("select count(*) from letter_status_events where letter_id = ?", letterId)).isZero()
            assertThat(countNotifications(recipient, "LETTER_SENT")).isZero()
        }

        @Test
        fun `failing notification insert rolls back the sent letter and pushes nothing`() {
            loginAs(sender)
            failOn("notifications", "insert")

            assertThrows<Exception> { letterService.createLetter(letterInput()) }

            assertThat(countLettersFrom(sender)).isZero()
            assertThat(pushesTo(recipient)).isZero()
        }

        @Test
        fun `stranger cannot send a letter through someone else's connection`() {
            loginAs(stranger)

            assertThrows<AuthException> {
                letterService.createLetter(CreateLetterInput(connectionId, recipient, null, "hi"))
            }
            assertThat(countLettersFrom(stranger)).isZero()
        }
    }

    // ---- 4. websocket push only after commit ----------------------------------------------

    @Nested
    inner class PushAfterCommit {

        @Test
        fun `committed letter pushes the notification to the recipient once`() {
            loginAs(sender)

            letterService.createLetter(letterInput())

            assertThat(countNotifications(recipient, "LETTER_SENT")).isEqualTo(1)
            assertThat(pushesTo(recipient)).isEqualTo(1)
        }

        @Test
        fun `rolled back transaction stores no notification and pushes nothing`() {
            loginAs(sender)

            assertThrows<IllegalStateException> {
                TransactionTemplate(transactionManager).executeWithoutResult {
                    letterService.createLetter(letterInput()) // joins the outer transaction
                    assertThat(pushesTo(recipient)).isZero()  // not pushed yet: not committed
                    error("rolled back after the letter was created")
                }
            }

            assertThat(countNotifications(recipient, "LETTER_SENT")).isZero()
            assertThat(pushesTo(recipient)).isZero()
        }
    }

    // ---- 2. races ---------------------------------------------------------------------------

    @Nested
    inner class Races {

        /** A confirms and keeps its transaction open; B confirms the same letter and must lose. */
        @Test
        fun `two concurrent delivery confirmations deliver once and notify once`() {
            loginAs(sender)
            val letterId = letterService.createLetter(letterInput()).id

            val (_, second) = runOverlapping(
                first = { asUser(recipient) { letterService.confirmDelivery(letterId) } },
                second = { asUser(recipient) { letterService.confirmDelivery(letterId) } },
            )

            assertThat(second).isInstanceOf(AuthException::class.java)
                .hasMessage("This letter isn't awaiting delivery confirmation")
            assertThat(letterStatus(letterId)).isEqualTo("DELIVERED")
            assertThat(countEvents(letterId, "DELIVERED")).isEqualTo(1)
            assertThat(countNotifications(sender, "LETTER_DELIVERED")).isEqualTo(1)
        }

        /** The recipient confirms while the sender cancels: the delivered letter must survive. */
        @Test
        fun `cancel racing a delivery confirmation does not delete the delivered letter`() {
            loginAs(sender)
            val letterId = letterService.createLetter(letterInput()).id

            val (_, cancel) = runOverlapping(
                first = { asUser(recipient) { letterService.confirmDelivery(letterId) } },
                second = { asUser(sender) { letterService.cancelLetter(letterId) } },
            )

            assertThat(cancel).isInstanceOf(AuthException::class.java)
                .hasMessage("This letter has already been delivered")
            assertThat(letterStatus(letterId)).isEqualTo("DELIVERED")
        }

        @Test
        fun `double feedback gets a clear error instead of a 500`() {
            val letterId = deliveredLetter()
            loginAs(recipient)
            letterService.submitFeedback(feedback(letterId))

            val ex = assertThrows<AuthException> { letterService.submitFeedback(feedback(letterId)) }

            assertThat(ex).hasMessage("You've already left feedback on this letter")
        }
    }

    // ---- 3. authorization -----------------------------------------------------------------

    @Nested
    inner class UpdateLetterStatusRules {

        @Test
        fun `sender can move a sent letter in transit and add tracking events`() {
            val letterId = sentLetter()
            loginAs(sender)

            letterService.updateStatus(letterId, LetterStatus.IN_TRANSIT, "Belgrade", null)
            letterService.updateStatus(letterId, LetterStatus.IN_TRANSIT, "Vienna", null)

            assertThat(letterStatus(letterId)).isEqualTo("IN_TRANSIT")
            assertThat(countEvents(letterId, "IN_TRANSIT")).isEqualTo(2)
        }

        @Test
        fun `sender can mark a letter lost, and nothing moves it afterwards`() {
            val letterId = sentLetter()
            loginAs(sender)
            letterService.updateStatus(letterId, LetterStatus.LOST, null, null)

            assertThrows<AuthException> { letterService.updateStatus(letterId, LetterStatus.IN_TRANSIT, null, null) }
            assertThat(letterStatus(letterId)).isEqualTo("LOST")
        }

        @Test
        fun `stranger and recipient cannot change the status`() {
            val letterId = sentLetter()

            loginAs(stranger)
            assertThrows<AuthException> { letterService.updateStatus(letterId, LetterStatus.LOST, null, null) }
            loginAs(recipient)
            assertThrows<AuthException> { letterService.updateStatus(letterId, LetterStatus.LOST, null, null) }

            assertThat(letterStatus(letterId)).isEqualTo("SENT")
        }

        @Test
        fun `sender cannot deliver, resend or redraft through updateLetterStatus`() {
            val letterId = sentLetter()
            loginAs(sender)

            listOf(LetterStatus.DELIVERED, LetterStatus.SENT, LetterStatus.DRAFT).forEach { target ->
                assertThrows<AuthException> { letterService.updateStatus(letterId, target, null, null) }
            }

            assertThat(letterStatus(letterId)).isEqualTo("SENT")
            assertThat(countNotifications(sender, "LETTER_DELIVERED")).isZero()
        }
    }

    @Nested
    inner class ReadAndFeedbackRules {

        @Test
        fun `letter is visible to sender and recipient only`() {
            val letterId = sentLetter()

            loginAs(sender)
            assertThat(letterService.findById(letterId)).isNotNull()
            loginAs(recipient)
            assertThat(letterService.findById(letterId)).isNotNull()
            loginAs(stranger)
            assertThat(letterService.findById(letterId)).isNull()
        }

        @Test
        fun `connection letters are visible to its two members only`() {
            sentLetter()

            loginAs(recipient)
            assertThat(letterService.forConnection(connectionId)).hasSize(1)
            loginAs(stranger)
            assertThrows<AuthException> { letterService.forConnection(connectionId) }
        }

        @Test
        fun `recipient cannot rate a letter before it has arrived`() {
            val letterId = sentLetter()
            loginAs(sender)
            letterService.updateStatus(letterId, LetterStatus.IN_TRANSIT, null, null)
            loginAs(recipient)

            val ex = assertThrows<AuthException> { letterService.submitFeedback(feedback(letterId)) }

            assertThat(ex).hasMessage("You can leave feedback once the letter has arrived")
            assertThat(hasFeedback(letterId)).isFalse()
        }

        @Test
        fun `only the recipient can leave feedback`() {
            val letterId = deliveredLetter()

            loginAs(stranger)
            assertThrows<AuthException> { letterService.submitFeedback(feedback(letterId)) }
            loginAs(sender)
            assertThrows<AuthException> { letterService.submitFeedback(feedback(letterId)) }
            assertThat(hasFeedback(letterId)).isFalse()

            loginAs(recipient)
            letterService.submitFeedback(feedback(letterId))
            assertThat(hasFeedback(letterId)).isTrue()
        }
    }

    // ---- fixtures ---------------------------------------------------------------------------

    private fun createUser(): UUID {
        val id = UUID.randomUUID()
        val tag = id.toString().take(8)
        dsl.execute(
            "insert into users (id, nickname, email, rules_accepted_at) values (?, ?, ?, now())",
            id, "user_$tag", "$tag@example.test",
        )
        return id
    }

    private fun createConnection(a: UUID, b: UUID): UUID {
        val id = UUID.randomUUID()
        val (low, high) = if (a.toString() < b.toString()) a to b else b to a // user_a_id < user_b_id
        dsl.execute("insert into pen_pal_connections (id, user_a_id, user_b_id) values (?, ?, ?)", id, low, high)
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

    private fun letterInput() = CreateLetterInput(connectionId, recipient, null, "Hello from the test")

    private fun sentLetter(): UUID = asUser(sender) { letterService.createLetter(letterInput()).id }

    private fun deliveredLetter(): UUID = sentLetter().also { asUser(recipient) { letterService.confirmDelivery(it) } }

    private fun feedback(letterId: UUID) = SubmitLetterFeedbackInput(letterId, 5, 5, "Lovely", null, null)

    /**
     * Runs [first] inside a transaction that stays open until [second] is blocked on the
     * first one's row lock, then commits it. Returns each side's failure (null = succeeded).
     */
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
            awaitBlockedOnRowLock()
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

    private fun awaitBlockedOnRowLock() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val waiting = dsl.fetchValue(
                "select count(*) from pg_stat_activity " +
                    "where datname = current_database() and wait_event_type = 'Lock' and query ilike '%letters%'",
            ) as Number
            if (waiting.toInt() > 0) return
            Thread.sleep(20)
        }
        error("Second writer never blocked on the first one's row lock")
    }

    private fun pushesTo(userId: UUID): Int =
        Mockito.mockingDetails(socketRegistry).invocations
            .count { it.method.name == "send" && it.arguments[0] == userId }

    // ---- failure injection ------------------------------------------------------------------

    private val injectedTriggers = mutableListOf<Pair<String, String>>()

    private fun failOn(table: String, event: String) {
        dsl.execute(
            """
            create or replace function test_injected_failure() returns trigger language plpgsql as $$
            begin raise exception 'injected failure: % on %', tg_argv[0], tg_table_name; end $$
            """.trimIndent(),
        )
        val name = "test_fail_letters_${injectedTriggers.size}"
        dsl.execute("create trigger $name before $event on $table for each row execute function test_injected_failure('$event')")
        injectedTriggers += name to table
    }

    private fun dropFailureTriggers() {
        injectedTriggers.forEach { (name, table) -> dsl.execute("drop trigger if exists $name on $table") }
        injectedTriggers.clear()
    }

    // ---- assertion helpers (each its own autocommit statement) ------------------------------

    private fun count(sql: String, vararg args: Any): Int = (dsl.fetchValue(sql, *args) as Number).toInt()

    private fun countLettersFrom(userId: UUID) = count("select count(*) from letters where sender_id = ?", userId)

    private fun letterStatuses(userId: UUID): List<String> =
        dsl.fetch("select status from letters where sender_id = ?", userId).map { it.get(0, String::class.java) }

    private fun letterStatus(letterId: UUID): String? =
        dsl.fetchValue("select status from letters where id = ?", letterId) as String?

    private fun countEvents(letterId: UUID, status: String) =
        count("select count(*) from letter_status_events where letter_id = ? and status = ?", letterId, status)

    private fun countNotifications(userId: UUID, type: String) =
        count("select count(*) from notifications where user_id = ? and type = ?", userId, type)

    private fun hasFeedback(letterId: UUID): Boolean =
        dsl.fetchValue("select exists(select 1 from letter_feedback where letter_id = ?)", letterId) as Boolean
}
