package com.jvmvstv_v.back.forum.repository

import com.jvmvstv_v.back.forum.model.CreateForumPostInput
import com.jvmvstv_v.back.forum.model.CreateForumReplyInput
import com.jvmvstv_v.back.forum.model.CreateForumTopicInput
import com.jvmvstv_v.back.forum.model.ForumPost
import com.jvmvstv_v.back.forum.model.ForumPostPhoto
import com.jvmvstv_v.back.forum.model.ForumReply
import com.jvmvstv_v.back.forum.model.ForumReplyPhoto
import com.jvmvstv_v.back.forum.model.ForumTopic
import com.jvmvstv_v.back.forum.model.NewForumPostPhoto
import com.jvmvstv_v.back.forum.model.NewForumReplyPhoto
import com.jvmvstv_v.back.forum.model.UpdateForumPostInput
import com.jvmvstv_v.back.user.repository.UserRepository
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Repository
import java.time.OffsetDateTime
import java.util.UUID

@Repository
class JooqForumRepository(
    private val dsl: DSLContext,
    private val userRepository: UserRepository,
) : ForumRepository {
    private val TOPICS = DSL.table("forum_topics")
    private val T_ID = DSL.field("id", SQLDataType.INTEGER)
    private val T_CODE = DSL.field("code", SQLDataType.VARCHAR)
    private val T_TITLE = DSL.field("title", SQLDataType.VARCHAR)
    private val T_DESCRIPTION = DSL.field("description", SQLDataType.VARCHAR)
    private val T_POSITION = DSL.field("position", SQLDataType.INTEGER)
    private val T_ACTIVE = DSL.field("active", SQLDataType.BOOLEAN)

    private val POSTS = DSL.table("forum_posts")
    private val P_ID = DSL.field("id", SQLDataType.UUID)
    private val P_TOPIC_ID = DSL.field("topic_id", SQLDataType.INTEGER)
    private val P_AUTHOR_ID = DSL.field("author_id", SQLDataType.UUID)
    private val P_TITLE = DSL.field("title", SQLDataType.VARCHAR)
    private val P_BODY = DSL.field("body", SQLDataType.VARCHAR)
    private val P_REPLY_COUNT = DSL.field("reply_count", SQLDataType.INTEGER)
    private val P_THANKS_COUNT = DSL.field("thanks_count", SQLDataType.INTEGER)
    private val P_PINNED = DSL.field("pinned", SQLDataType.BOOLEAN)
    private val P_CREATED_AT = DSL.field("created_at", SQLDataType.TIMESTAMPWITHTIMEZONE)
    private val P_UPDATED_AT = DSL.field("updated_at", SQLDataType.TIMESTAMPWITHTIMEZONE)
    private val P_DELETED_AT = DSL.field("deleted_at", SQLDataType.TIMESTAMPWITHTIMEZONE)

    private val PHOTOS = DSL.table("forum_post_photos")
    private val PH_ID = DSL.field("id", SQLDataType.UUID)
    private val PH_POST_ID = DSL.field("post_id", SQLDataType.UUID)
    private val PH_IMAGE_ID = DSL.field("image_id", SQLDataType.UUID)
    private val PH_CAPTION = DSL.field("caption", SQLDataType.VARCHAR)
    private val PH_POSITION = DSL.field("position", SQLDataType.INTEGER)
    private val PH_CREATED_AT = DSL.field("created_at", SQLDataType.TIMESTAMPWITHTIMEZONE)

    private val REPLIES = DSL.table("forum_replies")
    private val RP_ID = DSL.field("id", SQLDataType.UUID)
    private val RP_POST_ID = DSL.field("post_id", SQLDataType.UUID)
    private val RP_PARENT_ID = DSL.field("parent_reply_id", SQLDataType.UUID)
    private val RP_AUTHOR_ID = DSL.field("author_id", SQLDataType.UUID)
    private val RP_BODY = DSL.field("body", SQLDataType.VARCHAR)
    private val RP_THANKS_COUNT = DSL.field("thanks_count", SQLDataType.INTEGER)
    private val RP_CREATED_AT = DSL.field("created_at", SQLDataType.TIMESTAMPWITHTIMEZONE)
    private val RP_UPDATED_AT = DSL.field("updated_at", SQLDataType.TIMESTAMPWITHTIMEZONE)
    private val RP_DELETED_AT = DSL.field("deleted_at", SQLDataType.TIMESTAMPWITHTIMEZONE)

    private val REPLY_PHOTOS = DSL.table("forum_reply_photos")
    private val RPH_ID = DSL.field("id", SQLDataType.UUID)
    private val RPH_REPLY_ID = DSL.field("reply_id", SQLDataType.UUID)
    private val RPH_IMAGE_ID = DSL.field("image_id", SQLDataType.UUID)
    private val RPH_CAPTION = DSL.field("caption", SQLDataType.VARCHAR)
    private val RPH_POSITION = DSL.field("position", SQLDataType.INTEGER)
    private val RPH_CREATED_AT = DSL.field("created_at", SQLDataType.TIMESTAMPWITHTIMEZONE)

    private val POST_THANKS = DSL.table("forum_post_thanks")
    private val PT_POST_ID = DSL.field("post_id", SQLDataType.UUID)
    private val PT_USER_ID = DSL.field("user_id", SQLDataType.UUID)
    private val PT_CREATED_AT = DSL.field("created_at", SQLDataType.TIMESTAMPWITHTIMEZONE)

    private val REPLY_THANKS = DSL.table("forum_reply_thanks")
    private val RT_REPLY_ID = DSL.field("reply_id", SQLDataType.UUID)
    private val RT_USER_ID = DSL.field("user_id", SQLDataType.UUID)
    private val RT_CREATED_AT = DSL.field("created_at", SQLDataType.TIMESTAMPWITHTIMEZONE)

    override fun findTopics(): List<ForumTopic> =
        dsl.select(T_ID, T_CODE, T_TITLE, T_DESCRIPTION, T_POSITION, T_ACTIVE)
            .from(TOPICS)
            .orderBy(T_POSITION)
            .fetch { toTopic(it) }

    override fun findPosts(topicId: Int?, limit: Int?, offset: Int?, viewerId: UUID?): List<ForumPost> {
        val step = dsl.select(P_ID, P_TOPIC_ID, P_AUTHOR_ID, P_TITLE, P_BODY, P_REPLY_COUNT, P_THANKS_COUNT,
            P_PINNED, P_CREATED_AT, P_UPDATED_AT)
            .from(POSTS)
            .where(P_DELETED_AT.isNull)
        val filtered = if (topicId != null) step.and(P_TOPIC_ID.eq(topicId)) else step
        return filtered.orderBy(P_CREATED_AT.desc())
            .limit(limit ?: Int.MAX_VALUE)
            .offset(offset ?: 0)
            .fetch { toPost(it, viewerId) }
    }

    override fun findPostById(id: UUID, viewerId: UUID?): ForumPost? =
        dsl.select(P_ID, P_TOPIC_ID, P_AUTHOR_ID, P_TITLE, P_BODY, P_REPLY_COUNT, P_THANKS_COUNT,
            P_PINNED, P_CREATED_AT, P_UPDATED_AT)
            .from(POSTS)
            .where(P_ID.eq(id)).and(P_DELETED_AT.isNull)
            .fetchOne { toPost(it, viewerId) }

    override fun createPost(authorId: UUID, input: CreateForumPostInput, photos: List<NewForumPostPhoto>): ForumPost {
        val id = UUID.randomUUID()
        val now = OffsetDateTime.now()
        dsl.insertInto(POSTS)
            .columns(P_ID, P_TOPIC_ID, P_AUTHOR_ID, P_TITLE, P_BODY, P_CREATED_AT, P_UPDATED_AT)
            .values(id, input.topicId, authorId, input.title, input.body, now, now)
            .execute()
        photos.forEachIndexed { index, photo ->
            dsl.insertInto(PHOTOS)
                .columns(PH_ID, PH_POST_ID, PH_IMAGE_ID, PH_CAPTION, PH_POSITION, PH_CREATED_AT)
                .values(photo.id, id, photo.imageId, photo.caption, index, now)
                .execute()
        }
        return findPostById(id) ?: error("Forum post $id not found")
    }

    override fun createReply(authorId: UUID, input: CreateForumReplyInput, photos: List<NewForumReplyPhoto>): ForumReply {
        val id = UUID.randomUUID()
        val now = OffsetDateTime.now()
        dsl.insertInto(REPLIES)
            .columns(RP_ID, RP_POST_ID, RP_PARENT_ID, RP_AUTHOR_ID, RP_BODY, RP_CREATED_AT, RP_UPDATED_AT)
            .values(id, input.postId, input.parentReplyId, authorId, input.body, now, now)
            .execute()
        photos.forEachIndexed { index, photo ->
            dsl.insertInto(REPLY_PHOTOS)
                .columns(RPH_ID, RPH_REPLY_ID, RPH_IMAGE_ID, RPH_CAPTION, RPH_POSITION, RPH_CREATED_AT)
                .values(photo.id, id, photo.imageId, photo.caption, index, now)
                .execute()
        }
        dsl.update(POSTS)
            .set(P_REPLY_COUNT, P_REPLY_COUNT.plus(1))
            .where(P_ID.eq(input.postId))
            .execute()
        return findReplyById(id) ?: error("Forum reply $id not found")
    }

    override fun updatePost(id: UUID, input: UpdateForumPostInput): ForumPost {
        val step = dsl.update(POSTS).set(P_UPDATED_AT, OffsetDateTime.now())
        input.title?.let { step.set(P_TITLE, it) }
        input.body?.let { step.set(P_BODY, it) }
        step.where(P_ID.eq(id)).execute()
        return findPostById(id) ?: error("Forum post $id not found")
    }

    override fun updateReply(id: UUID, body: String?): ForumReply {
        val step = dsl.update(REPLIES).set(RP_UPDATED_AT, OffsetDateTime.now())
        body?.let { step.set(RP_BODY, it) }
        step.where(RP_ID.eq(id)).execute()
        return findReplyById(id) ?: error("Forum reply $id not found")
    }

    override fun addPostPhotos(postId: UUID, photos: List<NewForumPostPhoto>) {
        if (photos.isEmpty()) return
        val now = OffsetDateTime.now()
        val startPosition = (dsl.select(DSL.max(PH_POSITION)).from(PHOTOS)
            .where(PH_POST_ID.eq(postId)).fetchOne(DSL.max(PH_POSITION)) ?: -1) + 1
        photos.forEachIndexed { index, photo ->
            dsl.insertInto(PHOTOS)
                .columns(PH_ID, PH_POST_ID, PH_IMAGE_ID, PH_CAPTION, PH_POSITION, PH_CREATED_AT)
                .values(photo.id, postId, photo.imageId, photo.caption, startPosition + index, now)
                .execute()
        }
        dsl.update(POSTS).set(P_UPDATED_AT, now).where(P_ID.eq(postId)).execute()
    }

    override fun removePostPhotos(postId: UUID, photoIds: List<UUID>): List<UUID> {
        if (photoIds.isEmpty()) return emptyList()
        val imageIds = dsl.select(PH_IMAGE_ID).from(PHOTOS)
            .where(PH_POST_ID.eq(postId)).and(PH_ID.`in`(photoIds))
            .fetch(PH_IMAGE_ID).filterNotNull()
        dsl.deleteFrom(PHOTOS).where(PH_POST_ID.eq(postId)).and(PH_ID.`in`(photoIds)).execute()
        dsl.update(POSTS).set(P_UPDATED_AT, OffsetDateTime.now()).where(P_ID.eq(postId)).execute()
        return imageIds
    }

    override fun addReplyPhotos(replyId: UUID, photos: List<NewForumReplyPhoto>) {
        if (photos.isEmpty()) return
        val now = OffsetDateTime.now()
        val startPosition = (dsl.select(DSL.max(RPH_POSITION)).from(REPLY_PHOTOS)
            .where(RPH_REPLY_ID.eq(replyId)).fetchOne(DSL.max(RPH_POSITION)) ?: -1) + 1
        photos.forEachIndexed { index, photo ->
            dsl.insertInto(REPLY_PHOTOS)
                .columns(RPH_ID, RPH_REPLY_ID, RPH_IMAGE_ID, RPH_CAPTION, RPH_POSITION, RPH_CREATED_AT)
                .values(photo.id, replyId, photo.imageId, photo.caption, startPosition + index, now)
                .execute()
        }
        dsl.update(REPLIES).set(RP_UPDATED_AT, now).where(RP_ID.eq(replyId)).execute()
    }

    override fun removeReplyPhotos(replyId: UUID, photoIds: List<UUID>): List<UUID> {
        if (photoIds.isEmpty()) return emptyList()
        val imageIds = dsl.select(RPH_IMAGE_ID).from(REPLY_PHOTOS)
            .where(RPH_REPLY_ID.eq(replyId)).and(RPH_ID.`in`(photoIds))
            .fetch(RPH_IMAGE_ID).filterNotNull()
        dsl.deleteFrom(REPLY_PHOTOS).where(RPH_REPLY_ID.eq(replyId)).and(RPH_ID.`in`(photoIds)).execute()
        dsl.update(REPLIES).set(RP_UPDATED_AT, OffsetDateTime.now()).where(RP_ID.eq(replyId)).execute()
        return imageIds
    }

    // Hard delete. Photo rows point at images (not the other way round), so the images are
    // deleted explicitly first -- that also removes the photo rows via image_id's cascade.
    // Deleting the post then cascades to its replies, reply photos and all thanks.
    override fun deletePost(id: UUID) {
        dsl.execute(
            """
            delete from images where id in (
                select image_id from forum_post_photos where post_id = ?
                union all
                select rp.image_id from forum_reply_photos rp
                join forum_replies r on r.id = rp.reply_id
                where r.post_id = ?
            )
            """.trimIndent(),
            id, id,
        )
        dsl.deleteFrom(POSTS).where(P_ID.eq(id)).execute()
    }

    // Hard delete of the reply and everything under it. Live children are refused by the
    // service, but replies soft-deleted before deletes became hard can still hang below and
    // are removed by the parent_reply_id cascade, so their images are collected too.
    // Only the call that actually deletes the row decrements reply_count: a concurrent second
    // delete waits on the first one's row lock and then matches nothing.
    override fun deleteReply(id: UUID) {
        dsl.execute(
            """
            with recursive thread(id) as (
                select id from forum_replies where id = ?
                union all
                select r.id from forum_replies r join thread t on r.parent_reply_id = t.id
            )
            delete from images where id in (
                select image_id from forum_reply_photos where reply_id in (select id from thread)
            )
            """.trimIndent(),
            id,
        )
        val postId = dsl.deleteFrom(REPLIES)
            .where(RP_ID.eq(id))
            .returningResult(RP_POST_ID)
            .fetchOne(RP_POST_ID)
        if (postId != null) {
            dsl.update(POSTS).set(P_REPLY_COUNT, P_REPLY_COUNT.minus(1)).where(P_ID.eq(postId)).execute()
        }
    }

    override fun hasReplyChildren(replyId: UUID): Boolean =
        dsl.fetchExists(dsl.selectOne().from(REPLIES).where(RP_PARENT_ID.eq(replyId)).and(RP_DELETED_AT.isNull))

    override fun thankPost(postId: UUID, userId: UUID): ForumPost {
        val inserted = dsl.insertInto(POST_THANKS)
            .columns(PT_POST_ID, PT_USER_ID, PT_CREATED_AT)
            .values(postId, userId, OffsetDateTime.now())
            .onConflictDoNothing()
            .execute()
        if (inserted > 0) {
            dsl.update(POSTS).set(P_THANKS_COUNT, P_THANKS_COUNT.plus(1)).where(P_ID.eq(postId)).execute()
        }
        return findPostById(postId, userId) ?: error("Forum post $postId not found")
    }

    override fun thankReply(replyId: UUID, userId: UUID): ForumReply {
        val inserted = dsl.insertInto(REPLY_THANKS)
            .columns(RT_REPLY_ID, RT_USER_ID, RT_CREATED_AT)
            .values(replyId, userId, OffsetDateTime.now())
            .onConflictDoNothing()
            .execute()
        if (inserted > 0) {
            dsl.update(REPLIES).set(RP_THANKS_COUNT, RP_THANKS_COUNT.plus(1)).where(RP_ID.eq(replyId)).execute()
        }
        return findReplyById(replyId, userId) ?: error("Forum reply $replyId not found")
    }

    override fun findTopicById(id: Int): ForumTopic? =
        dsl.select(T_ID, T_CODE, T_TITLE, T_DESCRIPTION, T_POSITION, T_ACTIVE)
            .from(TOPICS)
            .where(T_ID.eq(id))
            .fetchOne { toTopic(it) }

    override fun createTopic(input: CreateForumTopicInput): ForumTopic {
        val nextId = (dsl.select(DSL.max(T_ID)).from(TOPICS).fetchOne(DSL.max(T_ID)) ?: 0) + 1
        val nextPosition = (dsl.select(DSL.max(T_POSITION)).from(TOPICS).fetchOne(DSL.max(T_POSITION)) ?: 0) + 1
        dsl.insertInto(TOPICS)
            .columns(T_ID, T_CODE, T_TITLE, T_DESCRIPTION, T_POSITION, T_ACTIVE)
            .values(nextId, input.code, input.title, input.description, nextPosition, true)
            .execute()
        return findTopicById(nextId) ?: error("Forum topic $nextId not found")
    }

    override fun setTopicActive(topicId: Int, active: Boolean): ForumTopic {
        dsl.update(TOPICS).set(T_ACTIVE, active).where(T_ID.eq(topicId)).execute()
        return findTopicById(topicId) ?: error("Forum topic $topicId not found")
    }

    override fun hasPosts(topicId: Int): Boolean =
        dsl.fetchExists(dsl.selectOne().from(POSTS).where(P_TOPIC_ID.eq(topicId)))

    override fun deleteTopic(topicId: Int) {
        dsl.deleteFrom(TOPICS).where(T_ID.eq(topicId)).execute()
    }

    private fun findPhotosForPost(postId: UUID): List<ForumPostPhoto> =
        dsl.select(PH_ID, PH_IMAGE_ID, PH_CAPTION, PH_POSITION, PH_CREATED_AT)
            .from(PHOTOS)
            .where(PH_POST_ID.eq(postId))
            .orderBy(PH_POSITION)
            .fetch {
                ForumPostPhoto(
                    id = it[PH_ID]!!,
                    imageId = it[PH_IMAGE_ID]!!,
                    caption = it[PH_CAPTION],
                    position = it[PH_POSITION]!!,
                    createdAt = it[PH_CREATED_AT]!!.toString(),
                )
            }

    private fun findRepliesForPost(postId: UUID, viewerId: UUID?): List<ForumReply> =
        dsl.select(RP_ID, RP_PARENT_ID, RP_AUTHOR_ID, RP_BODY, RP_THANKS_COUNT, RP_CREATED_AT, RP_UPDATED_AT)
            .from(REPLIES)
            .where(RP_POST_ID.eq(postId)).and(RP_DELETED_AT.isNull)
            .orderBy(RP_CREATED_AT)
            .fetch { toReply(it, viewerId) }

    override fun findReplyById(id: UUID, viewerId: UUID?): ForumReply? =
        dsl.select(RP_ID, RP_PARENT_ID, RP_AUTHOR_ID, RP_BODY, RP_THANKS_COUNT, RP_CREATED_AT, RP_UPDATED_AT)
            .from(REPLIES)
            .where(RP_ID.eq(id)).and(RP_DELETED_AT.isNull)
            .fetchOne { toReply(it, viewerId) }

    private fun toTopic(record: Record): ForumTopic = ForumTopic(
        id = record[T_ID]!!,
        code = record[T_CODE]!!,
        title = record[T_TITLE]!!,
        description = record[T_DESCRIPTION],
        position = record[T_POSITION]!!,
        active = record[T_ACTIVE]!!,
    )

    private fun toPost(record: Record, viewerId: UUID?): ForumPost {
        val id = record[P_ID]!!
        return ForumPost(
            id = id,
            topic = findTopicById(record[P_TOPIC_ID]!!) ?: error("Forum topic not found"),
            author = userRepository.findById(record[P_AUTHOR_ID]!!) ?: error("User not found"),
            title = record[P_TITLE]!!,
            body = record[P_BODY]!!,
            replyCount = record[P_REPLY_COUNT]!!,
            thanksCount = record[P_THANKS_COUNT]!!,
            thankedByMe = viewerId != null &&
                dsl.fetchExists(dsl.selectOne().from(POST_THANKS).where(PT_POST_ID.eq(id)).and(PT_USER_ID.eq(viewerId))),
            pinned = record[P_PINNED]!!,
            photos = findPhotosForPost(id),
            replies = findRepliesForPost(id, viewerId),
            createdAt = record[P_CREATED_AT]!!.toString(),
            updatedAt = record[P_UPDATED_AT]!!.toString(),
        )
    }

    private fun findPhotosForReply(replyId: UUID): List<ForumReplyPhoto> =
        dsl.select(RPH_ID, RPH_IMAGE_ID, RPH_CAPTION, RPH_POSITION, RPH_CREATED_AT)
            .from(REPLY_PHOTOS)
            .where(RPH_REPLY_ID.eq(replyId))
            .orderBy(RPH_POSITION)
            .fetch {
                ForumReplyPhoto(
                    id = it[RPH_ID]!!,
                    imageId = it[RPH_IMAGE_ID]!!,
                    caption = it[RPH_CAPTION],
                    position = it[RPH_POSITION]!!,
                    createdAt = it[RPH_CREATED_AT]!!.toString(),
                )
            }

    private fun toReply(record: Record, viewerId: UUID?): ForumReply {
        val id = record[RP_ID]!!
        return ForumReply(
            id = id,
            parentReply = record[RP_PARENT_ID]?.let { findReplyById(it, viewerId) },
            author = userRepository.findById(record[RP_AUTHOR_ID]!!) ?: error("User not found"),
            body = record[RP_BODY]!!,
            thanksCount = record[RP_THANKS_COUNT]!!,
            thankedByMe = viewerId != null &&
                dsl.fetchExists(dsl.selectOne().from(REPLY_THANKS).where(RT_REPLY_ID.eq(id)).and(RT_USER_ID.eq(viewerId))),
            photos = findPhotosForReply(id),
            createdAt = record[RP_CREATED_AT]!!.toString(),
            updatedAt = record[RP_UPDATED_AT]!!.toString(),
        )
    }
}
