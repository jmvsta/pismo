package com.jvmvstv_v.back

import com.jvmvstv_v.back.about.repository.AboutRepository
import com.jvmvstv_v.back.about.service.AboutService
import com.jvmvstv_v.back.about.service.AboutServiceImpl
import com.jvmvstv_v.back.address.model.CreateAddressInput
import com.jvmvstv_v.back.address.repository.AddressRepository
import com.jvmvstv_v.back.address.service.AddressService
import com.jvmvstv_v.back.address.service.AddressServiceImpl
import com.jvmvstv_v.back.common.AuthException
import com.jvmvstv_v.back.common.AuthenticatedPrincipal
import com.jvmvstv_v.back.image.service.ImageService
import com.jvmvstv_v.back.matching.repository.MatchingRepository
import com.jvmvstv_v.back.notification.model.NotificationType
import com.jvmvstv_v.back.notification.service.NotificationService
import com.jvmvstv_v.back.questionnaire.model.SaveQuestionnaireResponseInput
import com.jvmvstv_v.back.questionnaire.service.QuestionnaireService
import com.jvmvstv_v.back.user.email.EmailGateway
import com.jvmvstv_v.back.user.model.UserRole
import com.jvmvstv_v.back.user.repository.UserRepository
import com.jvmvstv_v.back.user.service.UserService
import com.jvmvstv_v.back.user.service.UserServiceImpl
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
import org.springframework.dao.DuplicateKeyException
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.Base64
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
class ProfileAndAboutServicesTest {

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:14.24-alpine3.23")

        private val PNG_BASE64 = Base64.getEncoder().encodeToString(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3),
        )
    }

    @Autowired lateinit var questionnaireService: QuestionnaireService
    @Autowired lateinit var addressService: AddressService
    @Autowired lateinit var addressRepository: AddressRepository
    @Autowired lateinit var matchingRepository: MatchingRepository
    @Autowired lateinit var notificationService: NotificationService
    @Autowired lateinit var userService: UserService
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var passwordEncoder: PasswordEncoder
    @Autowired lateinit var emailGateway: EmailGateway
    @Autowired lateinit var imageService: ImageService
    @Autowired lateinit var aboutService: AboutService
    @Autowired lateinit var aboutRepository: AboutRepository
    @Autowired lateinit var dsl: DSLContext
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private val nonTransactionalAddressService: AddressService by lazy {
        AddressServiceImpl(addressRepository, matchingRepository)
    }
    private val nonTransactionalUserService: UserService by lazy {
        UserServiceImpl(userRepository, passwordEncoder, imageService, emailGateway)
    }
    private val nonTransactionalAboutService: AboutService by lazy {
        AboutServiceImpl(aboutRepository, imageService)
    }

    private lateinit var alice: UUID
    private lateinit var bob: UUID

    @BeforeEach
    fun setUp() {
        alice = createUser()
        bob = createUser()
    }

    @AfterEach
    fun tearDown() {
        dropFailureTriggers()
        SecurityContextHolder.clearContext()
    }

    @Nested
    inner class QuestionnaireResponses {

        private fun saveResponseAs(userId: UUID): UUID = asUser(userId) {
            questionnaireService.saveResponse(SaveQuestionnaireResponseInput(anyQuestionnaireVersionId(), "{}")).id
        }

        @Test
        fun `another user cannot submit someone else's response`() {
            val responseId = saveResponseAs(alice)
            loginAs(bob)

            assertThrows<AuthException> { questionnaireService.submitResponse(responseId) }
                .also { assertThat(it).hasMessage("Questionnaire response not found") }
            assertThat(isSubmitted(responseId)).isFalse()
        }

        @Test
        fun `owner can submit their own response`() {
            val responseId = saveResponseAs(alice)
            loginAs(alice)

            questionnaireService.submitResponse(responseId)

            assertThat(isSubmitted(responseId)).isTrue()
        }
    }

    @Nested
    inner class PenPalAddress {

        @Test
        fun `address is visible while the connection is active`() {
            val connectionId = createConnection(alice, bob)
            asUser(bob) { addressService.createAddress(address("Bob", primary = true)) }
            loginAs(alice)

            assertThat(addressService.penPalAddress(connectionId)?.recipientName).isEqualTo("Bob")
        }

        @Test
        fun `former pen pal can no longer see the address after the connection ended`() {
            val connectionId = createConnection(alice, bob)
            asUser(bob) { addressService.createAddress(address("Bob", primary = true)) }
            dsl.execute("update pen_pal_connections set ended_at = now(), ended_by_id = ? where id = ?", bob, connectionId)
            loginAs(alice)

            assertThrows<AuthException> { addressService.penPalAddress(connectionId) }
                .also { assertThat(it).hasMessage("This connection has ended") }
        }
    }

    @Nested
    inner class Notifications {

        @Test
        fun `marking someone else's notification as read neither reveals nor changes it`() {
            notificationService.notify(bob, NotificationType.PEN_PAL_REQUEST, "Private title", "private body")
            val notificationId = dsl.fetchValue("select id from notifications where user_id = ?", bob) as UUID
            loginAs(alice)

            assertThrows<AuthException> { userNotificationMarkRead(notificationId) }
            assertThat(isRead(notificationId)).isFalse()

            loginAs(bob)
            assertThat(userNotificationMarkRead(notificationId).title).isEqualTo("Private title")
            assertThat(isRead(notificationId)).isTrue()
        }

        private fun userNotificationMarkRead(id: UUID) = notificationService.markRead(id)
    }

    @Nested
    inner class Addresses {

        @Test
        fun `failing insert of a new primary address keeps the old primary`() {
            asUser(alice) { addressService.createAddress(address("Old", primary = true)) }
            failOn("user_addresses", "insert")
            loginAs(alice)

            assertThrows<Exception> { addressService.createAddress(address("New", primary = true)) }

            assertThat(primaryAddressNames(alice)).containsExactly("Old")
        }

        @Test
        fun `without a transaction the same failure leaves the user with no primary address`() {
            asUser(alice) { addressService.createAddress(address("Old", primary = true)) }
            failOn("user_addresses", "insert")
            loginAs(alice)

            assertThrows<Exception> { nonTransactionalAddressService.createAddress(address("New", primary = true)) }

            assertThat(primaryAddressNames(alice)).isEmpty()
        }

        @Test
        fun `two primary addresses created at the same time both succeed and the later one is primary`() {
            val (first, second) = runOverlapping(
                first = { asUser(alice) { addressService.createAddress(address("First", primary = true)) } },
                second = { asUser(alice) { addressService.createAddress(address("Second", primary = true)) } },
            )

            assertThat(first).isNull()
            assertThat(second).isNull()
            assertThat(primaryAddressNames(alice)).containsExactly("Second")
            assertThat(addressCount(alice)).isEqualTo(2)
        }

        @Test
        fun `without the per-user lock the second concurrent primary address fails`() {
            val (_, second) = runOverlapping(
                first = { asUser(alice) { addressService.createAddress(address("First", primary = true)) } },
                second = { addressRepository.create(alice, address("Second", primary = true)) },
            )

            assertThat(second).isInstanceOf(DuplicateKeyException::class.java)
            assertThat(primaryAddressNames(alice)).containsExactly("First")
        }
    }

    @Nested
    inner class Avatar {

        @Test
        fun `failing avatar update leaves no new image behind`() {
            asUser(alice) { userService.replaceAvatar("image/png", PNG_BASE64) }
            val before = avatarImageIds(alice)
            failOn("users", "update of avatar_image_id")
            loginAs(alice)

            assertThrows<Exception> { userService.replaceAvatar("image/png", PNG_BASE64) }

            assertThat(avatarImageIds(alice)).isEqualTo(before)
        }

        @Test
        fun `without a transaction the same failure orphans the uploaded image`() {
            asUser(alice) { userService.replaceAvatar("image/png", PNG_BASE64) }
            val before = avatarImageIds(alice)
            failOn("users", "update of avatar_image_id")
            loginAs(alice)

            assertThrows<Exception> { nonTransactionalUserService.replaceAvatar("image/png", PNG_BASE64) }

            assertThat(avatarImageIds(alice)).hasSize(before.size + 1)
        }

        @Test
        fun `two avatar changes at the same time leave exactly the current avatar image`() {
            asUser(alice) { userService.replaceAvatar("image/png", PNG_BASE64) }

            val (first, second) = runOverlapping(
                first = { asUser(alice) { userService.replaceAvatar("image/png", PNG_BASE64) } },
                second = { asUser(alice) { userService.replaceAvatar("image/png", PNG_BASE64) } },
            )

            assertThat(first).isNull()
            assertThat(second).isNull()
            val current = dsl.fetchValue("select avatar_image_id from users where id = ?", alice) as UUID
            assertThat(avatarImageIds(alice)).containsExactly(current)
        }
    }

    @Nested
    inner class AboutPage {

        private lateinit var moderator: UUID

        @BeforeEach
        fun moderator() {
            moderator = createUser(role = "MODERATOR")
            loginAs(moderator, UserRole.MODERATOR)
        }

        private fun newCanvas(): UUID {
            val before = canvasIds()
            aboutService.addCanvas()
            return (canvasIds() - before).single()
        }

        private fun newGallery(canvasId: UUID): UUID {
            val before = blockIds()
            aboutService.addGalleryBlock(canvasId, 0.0, 0.0, 50.0, 50.0, 5.0)
            return (blockIds() - before).single()
        }

        @Test
        fun `failing block insert leaves no orphaned photo`() {
            val canvasId = newCanvas()
            val imagesBefore = aboutImageCount()
            failOn("about_page_blocks", "insert")

            assertThrows<Exception> { aboutService.addPhotoBlock(canvasId, "image/png", PNG_BASE64, 0.0, 0.0, 10.0, 10.0) }

            assertThat(aboutImageCount()).isEqualTo(imagesBefore)
        }

        @Test
        fun `without a transaction the same failure orphans the photo`() {
            val canvasId = newCanvas()
            val imagesBefore = aboutImageCount()
            failOn("about_page_blocks", "insert")

            assertThrows<Exception> {
                nonTransactionalAboutService.addPhotoBlock(canvasId, "image/png", PNG_BASE64, 0.0, 0.0, 10.0, 10.0)
            }

            assertThat(aboutImageCount()).isEqualTo(imagesBefore + 1)
        }

        @Test
        fun `two moderators adding the last gallery photo at the same time cannot exceed the limit`() {
            val galleryId = newGallery(newCanvas())
            repeat(29) { aboutService.addGalleryPhoto(galleryId, "image/png", PNG_BASE64) }

            val (first, second) = runOverlapping(
                first = { asUser(moderator, UserRole.MODERATOR) { aboutService.addGalleryPhoto(galleryId, "image/png", PNG_BASE64) } },
                second = { asUser(moderator, UserRole.MODERATOR) { aboutService.addGalleryPhoto(galleryId, "image/png", PNG_BASE64) } },
            )

            assertThat(first).isNull()
            assertThat(second).isInstanceOf(AuthException::class.java)
            assertThat(galleryPhotoCount(galleryId)).isEqualTo(30)
        }

        @Test
        fun `regular user cannot edit the about page`() {
            loginAs(alice)

            assertThrows<AuthException> { aboutService.addCanvas() }
        }
    }

    private fun createUser(role: String = "USER"): UUID {
        val id = UUID.randomUUID()
        val tag = id.toString().take(8)
        dsl.execute(
            "insert into users (id, nickname, email, role, rules_accepted_at) values (?, ?, ?, ?, now())",
            id, "user_$tag", "$tag@example.test", role,
        )
        return id
    }

    private fun createConnection(a: UUID, b: UUID): UUID {
        val id = UUID.randomUUID()
        val (low, high) = if (a.toString() < b.toString()) a to b else b to a
        dsl.execute("insert into pen_pal_connections (id, user_a_id, user_b_id) values (?, ?, ?)", id, low, high)
        return id
    }

    private fun loginAs(userId: UUID, role: UserRole = UserRole.USER) {
        val principal = AuthenticatedPrincipal(userId, "$userId@example.test", role, true)
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun <T> asUser(userId: UUID, role: UserRole = UserRole.USER, block: () -> T): T {
        loginAs(userId, role)
        return block()
    }

    private fun address(name: String, primary: Boolean) =
        CreateAddressInput(name, "Main street 1", null, "Belgrade", null, "11000", "RS", primary)

    private fun anyQuestionnaireVersionId(): Int =
        (dsl.fetchValue("select id from questionnaire_versions order by id limit 1") as Number).toInt()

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
        val name = "test_fail_profile_${injectedTriggers.size}"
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

    private fun isSubmitted(responseId: UUID): Boolean =
        dsl.fetchValue("select submitted_at is not null from user_questionnaire_responses where id = ?", responseId) as Boolean

    private fun isRead(notificationId: UUID): Boolean =
        dsl.fetchValue("select read_at is not null from notifications where id = ?", notificationId) as Boolean

    private fun primaryAddressNames(userId: UUID): List<String> =
        dsl.fetch(
            "select recipient_name from user_addresses where user_id = ? and is_primary and deleted_at is null",
            userId,
        ).map { it.get(0, String::class.java) }

    private fun addressCount(userId: UUID) =
        count("select count(*) from user_addresses where user_id = ? and deleted_at is null", userId)

    private fun avatarImageIds(userId: UUID): List<UUID> =
        dsl.fetch("select id from images where owner_type = 'USER_AVATAR' and owner_id = ? order by id", userId)
            .map { it.get(0, UUID::class.java) }

    private fun aboutImageCount() = count("select count(*) from images where owner_type = 'ABOUT_PAGE_PHOTO'")

    private fun canvasIds(): Set<UUID> =
        dsl.fetch("select id from about_page_canvases").map { it.get(0, UUID::class.java) }.toSet()

    private fun blockIds(): Set<UUID> =
        dsl.fetch("select id from about_page_blocks").map { it.get(0, UUID::class.java) }.toSet()

    private fun galleryPhotoCount(blockId: UUID) =
        count("select count(*) from about_page_gallery_photos where block_id = ?", blockId)
}
