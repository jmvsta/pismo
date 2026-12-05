package com.jvmvstv_v.back.forum.service

import com.jvmvstv_v.back.common.AuthenticatedPrincipal
import com.jvmvstv_v.back.forum.model.CreateForumPostInput
import com.jvmvstv_v.back.forum.model.CreateForumReplyInput
import com.jvmvstv_v.back.forum.model.ForumPost
import com.jvmvstv_v.back.forum.model.ForumReply
import com.jvmvstv_v.back.forum.model.NewForumPostPhotoInput
import com.jvmvstv_v.back.forum.model.NewForumReplyPhotoInput
import com.jvmvstv_v.back.forum.model.UpdateForumPostInput
import com.jvmvstv_v.back.forum.model.UpdateForumReplyInput
import com.jvmvstv_v.back.forum.repository.ForumRepository
import com.jvmvstv_v.back.image.service.ImageService
import com.jvmvstv_v.back.user.model.UserRole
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
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs ForumService against a real PostgreSQL (Testcontainers, Flyway-migrated) with real
 * Spring transactions -- the test methods themselves are deliberately NOT @Transactional, so
 * every statement commits (or rolls back) exactly as it would in production.
 *
 * Failures are injected either inside the database, with a test-only trigger that raises on
 * one of the later writes of the use case (counter update, photo insert, title update...), or
 * through invalid input that is only validated halfway through (a bad photo after a good one).
 * Each scenario is run twice:
 *  - through the Spring bean (proxied, @Transactional)       -> everything rolls back
 *  - through a hand-built ForumServiceImpl (no proxy, so no transaction, each statement
 *    autocommits -- what the code did before the fix)        -> partial writes stay behind
 */
@SpringBootTest(
    properties = [
        "app.cors.allowed-origins=http://localhost",
        "app.stripe.api-key=sk_test_stub",
        // SecurityConfig.oauth2LoginFilterChain needs a ClientRegistrationRepository; never contacted here.
        "spring.security.oauth2.client.registration.google.client-id=test-client-id",
        "spring.security.oauth2.client.registration.google.client-secret=test-client-secret",
    ],
)
@Testcontainers
class ForumServiceTransactionTest {

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:14.24-alpine3.23")

        private const val LETTER_EXPERIENCES_TOPIC = 1 // seeded by V013
        // PNG signature + a few bytes: enough for ImageService's magic-byte check.
        private val PNG_BASE64 = Base64.getEncoder().encodeToString(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3),
        )
    }

    @Autowired lateinit var forumService: ForumService
    @Autowired lateinit var forumRepository: ForumRepository
    @Autowired lateinit var imageService: ImageService
    @Autowired lateinit var dsl: DSLContext
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    /** Same code as the bean, but not a Spring proxy: @Transactional has no effect on it. */
    private val nonTransactionalService: ForumService by lazy { ForumServiceImpl(forumRepository, imageService) }

    private lateinit var author: UUID
    private lateinit var reader: UUID
    private lateinit var postId: UUID

    @BeforeEach
    fun setUp() {
        author = createUser()
        reader = createUser()
        postId = forumRepository.createPost(
            author,
            CreateForumPostInput(LETTER_EXPERIENCES_TOPIC, "Post", "Body", null),
            emptyList(),
        ).id
    }

    @AfterEach
    fun tearDown() {
        dropFailureTriggers()
        SecurityContextHolder.clearContext()
    }

    @Nested
    inner class CreateReply {

        @Test
        fun `failing reply_count update rolls back the reply, its photos and their images`() {
            val imagesBefore = countReplyImages()
            failOnUpdateOf("reply_count")
            loginAs(reader)

            assertThrows<Exception> { forumService.createReply(replyWithPhotos(2)) }

            assertThat(countReplies(postId)).isZero()
            assertThat(countReplyImages()).isEqualTo(imagesBefore)
            assertThat(replyCount(postId)).isZero()
        }

        @Test
        fun `without a transaction the same failure leaves a reply that reply_count does not know about`() {
            val imagesBefore = countReplyImages()
            failOnUpdateOf("reply_count")
            loginAs(reader)

            assertThrows<Exception> { nonTransactionalService.createReply(replyWithPhotos(2)) }

            assertThat(countReplies(postId)).isEqualTo(1)
            assertThat(countReplyImages()).isEqualTo(imagesBefore + 2)
            assertThat(replyCount(postId)).isZero() // out of sync
        }

        @Test
        fun `invalid second photo rolls back the image already stored for the first one`() {
            val imagesBefore = countReplyImages()
            loginAs(reader)
            val input = replyWithPhotos(1).let {
                it.copy(photos = it.photos!! + NewForumReplyPhotoInput("application/pdf", PNG_BASE64, null))
            }

            assertThrows<Exception> { forumService.createReply(input) }

            assertThat(countReplyImages()).isEqualTo(imagesBefore)
        }

        @Test
        fun `without a transaction the invalid second photo leaves an orphaned image`() {
            val imagesBefore = countReplyImages()
            loginAs(reader)
            val input = replyWithPhotos(1).let {
                it.copy(photos = it.photos!! + NewForumReplyPhotoInput("application/pdf", PNG_BASE64, null))
            }

            assertThrows<Exception> { nonTransactionalService.createReply(input) }

            assertThat(countReplyImages()).isEqualTo(imagesBefore + 1)
        }

        @Test
        fun `happy path commits reply, photos and counter together`() {
            loginAs(reader)

            val reply = forumService.createReply(replyWithPhotos(2))

            assertThat(countReplies(postId)).isEqualTo(1)
            assertThat(reply.photos).hasSize(2)
            assertThat(replyCount(postId)).isEqualTo(1)
        }
    }

    @Nested
    inner class DeleteReply {

        @Test
        fun `deleting a reply removes it with its photos, their images and its thanks`() {
            loginAs(reader)
            val reply = forumService.createReply(replyWithPhotos(2))
            loginAs(author)
            forumService.thankReply(reply.id)
            loginAs(reader)

            forumService.deleteReply(reply.id)

            assertThat(replyExists(reply.id)).isFalse()
            assertThat(replyPhotoIds(reply.id)).isEmpty()
            reply.photos.forEach { assertThat(imageExists(it.imageId)).isFalse() }
            assertThat(hasThankedReply(reply.id, author)).isFalse()
            assertThat(replyCount(postId)).isZero()
        }

        @Test
        fun `deleting a reply also removes replies soft-deleted under it before deletes became hard`() {
            loginAs(reader)
            val parent = forumService.createReply(plainReply())
            val child = forumService.createReply(replyWithPhotos(1).copy(parentReplyId = parent.id))
            // what the old soft delete left behind
            dsl.execute("update forum_replies set deleted_at = now() where id = ?", child.id)
            dsl.execute("update forum_posts set reply_count = reply_count - 1 where id = ?", postId)

            forumService.deleteReply(parent.id)

            assertThat(replyExists(parent.id)).isFalse()
            assertThat(replyExists(child.id)).isFalse()
            assertThat(imageExists(child.photos.single().imageId)).isFalse()
            assertThat(replyCount(postId)).isZero()
        }

        @Test
        fun `failing reply_count update rolls back the delete, including the erased images`() {
            loginAs(reader)
            val reply = forumService.createReply(replyWithPhotos(1))
            failOnUpdateOf("reply_count")

            assertThrows<Exception> { forumService.deleteReply(reply.id) }

            assertThat(replyExists(reply.id)).isTrue()
            assertThat(replyPhotoIds(reply.id)).hasSize(1)
            assertThat(imageExists(reply.photos.single().imageId)).isTrue()
            assertThat(replyCount(postId)).isEqualTo(1)
        }

        @Test
        fun `without a transaction the same failure deletes the reply but keeps counting it`() {
            loginAs(reader)
            val reply = forumService.createReply(replyWithPhotos(1))
            failOnUpdateOf("reply_count")

            assertThrows<Exception> { nonTransactionalService.deleteReply(reply.id) }

            assertThat(replyExists(reply.id)).isFalse()
            assertThat(imageExists(reply.photos.single().imageId)).isFalse()
            assertThat(replyCount(postId)).isEqualTo(1) // out of sync
        }

        /**
         * Two real, overlapping transactions delete the same reply:
         *  A deletes it and holds its transaction open;
         *  B passes the "reply exists" check (A is uncommitted, so B still sees the reply),
         *    then blocks on the row lock A holds on the reply;
         *  A commits; B's DELETE re-checks the row, finds it gone, deletes nothing and must not
         *    decrement. Without the RETURNING guard B would decrement again.
         */
        @Test
        fun `concurrent deletes of the same reply decrement reply_count only once`() {
            loginAs(reader)
            forumService.createReply(plainReply())
            val replyId = forumService.createReply(plainReply()).id
            assertThat(replyCount(postId)).isEqualTo(2)

            val aDeleted = CountDownLatch(1)
            val releaseA = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val a = pool.submit {
                    loginAs(reader)
                    TransactionTemplate(transactionManager).executeWithoutResult {
                        forumService.deleteReply(replyId) // joins A's transaction
                        aDeleted.countDown()
                        check(releaseA.await(10, TimeUnit.SECONDS)) { "A was never released" }
                    }
                }
                check(aDeleted.await(10, TimeUnit.SECONDS)) { "A never deleted the reply" }

                val b = pool.submit {
                    loginAs(reader)
                    forumService.deleteReply(replyId)
                }
                awaitBlockedOnRowLock()

                releaseA.countDown()
                a.get(10, TimeUnit.SECONDS)
                b.get(10, TimeUnit.SECONDS)
            } finally {
                releaseA.countDown()
                pool.shutdownNow()
            }

            assertThat(replyExists(replyId)).isFalse()
            assertThat(replyCount(postId)).isEqualTo(1)
        }
    }

    @Nested
    inner class DeletePost {

        private lateinit var post: ForumPost
        private lateinit var reply: ForumReply
        private lateinit var nestedReply: ForumReply

        /** A post with a photo, a reply with a photo, a nested reply with a photo, and thanks on both levels. */
        private fun createThread() {
            loginAs(author)
            post = forumService.createPost(postInput(validPhotos = 1))
            loginAs(reader)
            reply = forumService.createReply(replyWithPhotos(1).copy(postId = post.id))
            nestedReply = forumService.createReply(replyWithPhotos(1).copy(postId = post.id, parentReplyId = reply.id))
            forumService.thankPost(post.id)
            loginAs(author)
            forumService.thankReply(reply.id)
        }

        private fun allImageIds() =
            post.photos.map { it.imageId } + reply.photos.map { it.imageId } + nestedReply.photos.map { it.imageId }

        @Test
        fun `moderator deleting a post removes the whole thread with all photos, images and thanks`() {
            createThread()
            val moderator = createUser(UserRole.MODERATOR)
            loginAs(moderator, UserRole.MODERATOR)

            forumService.deletePost(post.id)

            assertThat(postExists(post.id)).isFalse()
            assertThat(postPhotoIds(post.id)).isEmpty()
            assertThat(countReplies(post.id)).isZero()
            assertThat(replyPhotoIds(reply.id)).isEmpty()
            assertThat(replyPhotoIds(nestedReply.id)).isEmpty()
            allImageIds().forEach { assertThat(imageExists(it)).isFalse() }
            assertThat(hasThanked(post.id, reader)).isFalse()
            assertThat(hasThankedReply(reply.id, author)).isFalse()
        }

        @Test
        fun `deleting one post leaves other posts and their images alone`() {
            createThread()
            loginAs(author)
            val other = forumService.createPost(postInput(validPhotos = 1))

            forumService.deletePost(post.id)

            assertThat(postExists(other.id)).isTrue()
            assertThat(imageExists(other.photos.single().imageId)).isTrue()
        }

        @Test
        fun `failing post delete rolls back the erased images`() {
            createThread()
            failOn("forum_posts", "delete")
            loginAs(author)

            assertThrows<Exception> { forumService.deletePost(post.id) }

            assertThat(postExists(post.id)).isTrue()
            assertThat(postPhotoIds(post.id)).hasSize(1)
            assertThat(replyPhotoIds(nestedReply.id)).hasSize(1)
            allImageIds().forEach { assertThat(imageExists(it)).isTrue() }
        }

        @Test
        fun `without a transaction the same failure leaves the post up with all its photos gone`() {
            createThread()
            failOn("forum_posts", "delete")
            loginAs(author)

            assertThrows<Exception> { nonTransactionalService.deletePost(post.id) }

            assertThat(postExists(post.id)).isTrue()
            assertThat(postPhotoIds(post.id)).isEmpty()
            allImageIds().forEach { assertThat(imageExists(it)).isFalse() }
        }
    }

    @Nested
    inner class ThankPost {

        @Test
        fun `failing thanks_count update rolls back the thanks so a retry still counts`() {
            loginAs(reader)
            failOnUpdateOf("thanks_count")

            assertThrows<Exception> { forumService.thankPost(postId) }
            assertThat(hasThanked(postId, reader)).isFalse()

            dropFailureTriggers()
            forumService.thankPost(postId)

            assertThat(hasThanked(postId, reader)).isTrue()
            assertThat(thanksCount(postId)).isEqualTo(1)
        }

        @Test
        fun `without a transaction the thanks row survives and the counter stays wrong forever`() {
            loginAs(reader)
            failOnUpdateOf("thanks_count")

            assertThrows<Exception> { nonTransactionalService.thankPost(postId) }
            assertThat(hasThanked(postId, reader)).isTrue()

            dropFailureTriggers()
            nonTransactionalService.thankPost(postId) // ON CONFLICT DO NOTHING -> no increment

            assertThat(thanksCount(postId)).isZero() // permanently out of sync
        }
    }

    @Nested
    inner class CreatePost {

        @Test
        fun `invalid second photo rolls back the image already stored for the first one`() {
            val imagesBefore = countImages("FORUM_POST_PHOTO")
            loginAs(author)

            assertThrows<Exception> { forumService.createPost(postInput(validPhotos = 1, invalidPhotos = 1)) }

            assertThat(countImages("FORUM_POST_PHOTO")).isEqualTo(imagesBefore)
        }

        @Test
        fun `without a transaction the invalid second photo leaves an orphaned image`() {
            val imagesBefore = countImages("FORUM_POST_PHOTO")
            loginAs(author)

            assertThrows<Exception> { nonTransactionalService.createPost(postInput(validPhotos = 1, invalidPhotos = 1)) }

            assertThat(countImages("FORUM_POST_PHOTO")).isEqualTo(imagesBefore + 1)
        }

        @Test
        fun `failing photo insert rolls back the post and its images`() {
            val postsBefore = countPostsBy(author)
            val imagesBefore = countImages("FORUM_POST_PHOTO")
            failOn("forum_post_photos", "insert")
            loginAs(author)

            assertThrows<Exception> { forumService.createPost(postInput(validPhotos = 2)) }

            assertThat(countPostsBy(author)).isEqualTo(postsBefore)
            assertThat(countImages("FORUM_POST_PHOTO")).isEqualTo(imagesBefore)
        }

        @Test
        fun `without a transaction the same failure publishes the post without its photos`() {
            val postsBefore = countPostsBy(author)
            val imagesBefore = countImages("FORUM_POST_PHOTO")
            failOn("forum_post_photos", "insert")
            loginAs(author)

            assertThrows<Exception> { nonTransactionalService.createPost(postInput(validPhotos = 2)) }

            assertThat(countPostsBy(author)).isEqualTo(postsBefore + 1)
            assertThat(countImages("FORUM_POST_PHOTO")).isEqualTo(imagesBefore + 2)
        }
    }

    @Nested
    inner class UpdatePost {

        /** Edit = remove the existing photo + add a new one that turns out to be invalid + new title. */
        private fun brokenEdit(photoId: UUID) = UpdateForumPostInput(
            title = "Edited title",
            body = null,
            photos = listOf(NewForumPostPhotoInput("application/pdf", PNG_BASE64, null)),
            removePhotoIds = listOf(photoId),
        )

        @Test
        fun `invalid new photo rolls back the removal of the old photo`() {
            loginAs(author)
            val post = forumService.createPost(postInput(validPhotos = 1))
            val photo = post.photos.single()

            assertThrows<Exception> { forumService.updatePost(post.id, brokenEdit(photo.id)) }

            assertThat(postPhotoIds(post.id)).containsExactly(photo.id)
            assertThat(imageExists(photo.imageId)).isTrue()
            assertThat(postTitle(post.id)).isEqualTo("Post")
        }

        @Test
        fun `without a transaction the failed edit still deletes the old photo for good`() {
            loginAs(author)
            val post = forumService.createPost(postInput(validPhotos = 1))
            val photo = post.photos.single()

            assertThrows<Exception> { nonTransactionalService.updatePost(post.id, brokenEdit(photo.id)) }

            assertThat(postPhotoIds(post.id)).isEmpty()
            assertThat(imageExists(photo.imageId)).isFalse()
            assertThat(postTitle(post.id)).isEqualTo("Post") // the edit itself never landed
        }

        @Test
        fun `failing title update rolls back the photos added in the same edit`() {
            loginAs(author)
            val imagesBefore = countImages("FORUM_POST_PHOTO")
            failOn("forum_posts", "update of title")
            val edit = UpdateForumPostInput("Edited title", null, listOf(postPhoto()), null)

            assertThrows<Exception> { forumService.updatePost(postId, edit) }

            assertThat(postPhotoIds(postId)).isEmpty()
            assertThat(countImages("FORUM_POST_PHOTO")).isEqualTo(imagesBefore)
        }

        @Test
        fun `admin editing someone else's post commits photos and title together`() {
            val admin = createUser(UserRole.ADMIN)
            loginAs(admin, UserRole.ADMIN)

            forumService.updatePost(postId, UpdateForumPostInput("Moderated", null, listOf(postPhoto()), null))

            assertThat(postTitle(postId)).isEqualTo("Moderated")
            assertThat(postPhotoIds(postId)).hasSize(1)
        }
    }

    @Nested
    inner class UpdateReply {

        private fun brokenEdit(photoId: UUID) = UpdateForumReplyInput(
            body = "Edited body",
            photos = listOf(NewForumReplyPhotoInput("application/pdf", PNG_BASE64, null)),
            removePhotoIds = listOf(photoId),
        )

        @Test
        fun `invalid new photo rolls back the removal of the old photo`() {
            loginAs(reader)
            val reply = forumService.createReply(replyWithPhotos(1))
            val photo = reply.photos.single()

            assertThrows<Exception> { forumService.updateReply(reply.id, brokenEdit(photo.id)) }

            assertThat(replyPhotoIds(reply.id)).containsExactly(photo.id)
            assertThat(imageExists(photo.imageId)).isTrue()
            assertThat(replyBody(reply.id)).isEqualTo("A reply with photos")
        }

        @Test
        fun `without a transaction the failed edit still deletes the old photo for good`() {
            loginAs(reader)
            val reply = forumService.createReply(replyWithPhotos(1))
            val photo = reply.photos.single()

            assertThrows<Exception> { nonTransactionalService.updateReply(reply.id, brokenEdit(photo.id)) }

            assertThat(replyPhotoIds(reply.id)).isEmpty()
            assertThat(imageExists(photo.imageId)).isFalse()
        }

        @Test
        fun `failing body update rolls back the photos added in the same edit`() {
            loginAs(reader)
            val replyId = forumService.createReply(plainReply()).id
            val imagesBefore = countReplyImages()
            failOn("forum_replies", "update of body")
            val edit = UpdateForumReplyInput("Edited body", listOf(NewForumReplyPhotoInput("image/png", PNG_BASE64, null)), null)

            assertThrows<Exception> { forumService.updateReply(replyId, edit) }

            assertThat(replyPhotoIds(replyId)).isEmpty()
            assertThat(countReplyImages()).isEqualTo(imagesBefore)
        }
    }

    @Nested
    inner class ThankReply {

        @Test
        fun `failing thanks_count update rolls back the thanks so a retry still counts`() {
            loginAs(reader)
            val replyId = forumService.createReply(plainReply()).id
            loginAs(author)
            failOn("forum_replies", "update of thanks_count")

            assertThrows<Exception> { forumService.thankReply(replyId) }
            assertThat(hasThankedReply(replyId, author)).isFalse()

            dropFailureTriggers()
            forumService.thankReply(replyId)

            assertThat(hasThankedReply(replyId, author)).isTrue()
            assertThat(replyThanksCount(replyId)).isEqualTo(1)
        }

        @Test
        fun `without a transaction the thanks row survives and the counter stays wrong forever`() {
            loginAs(reader)
            val replyId = forumService.createReply(plainReply()).id
            loginAs(author)
            failOn("forum_replies", "update of thanks_count")

            assertThrows<Exception> { nonTransactionalService.thankReply(replyId) }
            assertThat(hasThankedReply(replyId, author)).isTrue()

            dropFailureTriggers()
            nonTransactionalService.thankReply(replyId)

            assertThat(replyThanksCount(replyId)).isZero()
        }
    }

    // ---- fixtures ---------------------------------------------------------------------------

    private fun postPhoto() = NewForumPostPhotoInput("image/png", PNG_BASE64, null)

    private fun postInput(validPhotos: Int, invalidPhotos: Int = 0) = CreateForumPostInput(
        LETTER_EXPERIENCES_TOPIC, "Post", "Body",
        List(validPhotos) { postPhoto() } +
            List(invalidPhotos) { NewForumPostPhotoInput("application/pdf", PNG_BASE64, null) },
    )

    private fun createUser(role: UserRole = UserRole.USER): UUID {
        val id = UUID.randomUUID()
        val tag = id.toString().take(8)
        dsl.execute(
            "insert into users (id, nickname, email, role, rules_accepted_at) values (?, ?, ?, ?, now())",
            id, "user_$tag", "$tag@example.test", role.name,
        )
        return id
    }

    private fun loginAs(userId: UUID, role: UserRole = UserRole.USER) {
        val principal = AuthenticatedPrincipal(userId, "$userId@example.test", role, true)
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun plainReply() = CreateForumReplyInput(postId, null, "A reply", null)

    private fun replyWithPhotos(n: Int) = CreateForumReplyInput(
        postId, null, "A reply with photos",
        List(n) { NewForumReplyPhotoInput("image/png", PNG_BASE64, "photo $it") },
    )

    // ---- failure injection ------------------------------------------------------------------

    private val injectedTriggers = mutableListOf<Pair<String, String>>() // trigger name to table

    /** Makes every [event] (e.g. "insert", "update of title") on [table] raise inside the database. */
    private fun failOn(table: String, event: String) {
        dsl.execute(
            """
            create or replace function test_injected_failure() returns trigger language plpgsql as $$
            begin raise exception 'injected failure: % on %', tg_argv[0], tg_table_name; end $$
            """.trimIndent(),
        )
        val name = "test_fail_${injectedTriggers.size}"
        dsl.execute(
            "create trigger $name before $event on $table " +
                "for each row execute function test_injected_failure('$event')",
        )
        injectedTriggers += name to table
    }

    private fun failOnUpdateOf(column: String) = failOn("forum_posts", "update of $column")

    private fun dropFailureTriggers() {
        injectedTriggers.forEach { (name, table) -> dsl.execute("drop trigger if exists $name on $table") }
        injectedTriggers.clear()
    }

    private fun awaitBlockedOnRowLock() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val waiting = dsl.fetchValue(
                "select count(*) from pg_stat_activity " +
                    "where datname = current_database() and wait_event_type = 'Lock' and query ilike '%forum_replies%'",
            ) as Number
            if (waiting.toInt() > 0) return
            Thread.sleep(20)
        }
        error("Second delete never blocked on the first one's row lock")
    }

    // ---- assertions helpers (each runs in its own autocommit statement) ---------------------

    private fun replyCount(postId: UUID): Int =
        (dsl.fetchValue("select reply_count from forum_posts where id = ?", postId) as Number).toInt()

    private fun thanksCount(postId: UUID): Int =
        (dsl.fetchValue("select thanks_count from forum_posts where id = ?", postId) as Number).toInt()

    private fun countReplies(postId: UUID): Int =
        (dsl.fetchValue("select count(*) from forum_replies where post_id = ?", postId) as Number).toInt()

    private fun countReplyImages(): Int =
        (dsl.fetchValue("select count(*) from images where owner_type = 'FORUM_REPLY_PHOTO'") as Number).toInt()

    private fun replyExists(replyId: UUID): Boolean =
        dsl.fetchValue("select exists(select 1 from forum_replies where id = ?)", replyId) as Boolean

    private fun postExists(postId: UUID): Boolean =
        dsl.fetchValue("select exists(select 1 from forum_posts where id = ?)", postId) as Boolean

    private fun countImages(ownerType: String): Int =
        (dsl.fetchValue("select count(*) from images where owner_type = ?", ownerType) as Number).toInt()

    private fun imageExists(imageId: UUID): Boolean =
        dsl.fetchValue("select exists(select 1 from images where id = ?)", imageId) as Boolean

    private fun countPostsBy(authorId: UUID): Int =
        (dsl.fetchValue("select count(*) from forum_posts where author_id = ?", authorId) as Number).toInt()

    private fun postPhotoIds(postId: UUID): List<UUID> =
        dsl.fetch("select id from forum_post_photos where post_id = ? order by position", postId)
            .map { it.get(0, UUID::class.java) }

    private fun replyPhotoIds(replyId: UUID): List<UUID> =
        dsl.fetch("select id from forum_reply_photos where reply_id = ? order by position", replyId)
            .map { it.get(0, UUID::class.java) }

    private fun postTitle(postId: UUID): String =
        dsl.fetchValue("select title from forum_posts where id = ?", postId) as String

    private fun replyBody(replyId: UUID): String =
        dsl.fetchValue("select body from forum_replies where id = ?", replyId) as String

    private fun replyThanksCount(replyId: UUID): Int =
        (dsl.fetchValue("select thanks_count from forum_replies where id = ?", replyId) as Number).toInt()

    private fun hasThankedReply(replyId: UUID, userId: UUID): Boolean =
        dsl.fetchValue(
            "select exists(select 1 from forum_reply_thanks where reply_id = ? and user_id = ?)", replyId, userId,
        ) as Boolean

    private fun hasThanked(postId: UUID, userId: UUID): Boolean =
        dsl.fetchValue(
            "select exists(select 1 from forum_post_thanks where post_id = ? and user_id = ?)", postId, userId,
        ) as Boolean
}
