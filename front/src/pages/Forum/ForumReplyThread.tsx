import { useState } from 'react'
import { forumService } from '../../services/forum/index.ts'
import type { ForumReply, NewForumReplyPhotoInput } from '../../services/forum/index.ts'
import { imageUrl } from '../../services/imageUrl.ts'
import { useUserStore } from '../../store/userStore.ts'
import { renderRichText } from '../../lib/richText.tsx'
import ThanksButton from './ThanksButton.tsx'
import ForumReplyComposer from './ForumReplyComposer.tsx'
import ForumEditForm from './ForumEditForm.tsx'
import ForumItemActions from './ForumItemActions.tsx'
import ReplyIcon from './ReplyIcon.tsx'
import PhotoLightbox from '../../components/PhotoLightbox/PhotoLightbox.tsx'

interface ForumReplyThreadProps {
  reply: ForumReply
  childrenByParentId: Map<string, ForumReply[]>
  postId: string
  onReplyPosted: (reply: ForumReply) => void
  onThanked: (reply: ForumReply) => void
  onReplyUpdated: (reply: ForumReply) => void
  onReplyDeleted: (replyId: string) => void
}

function ForumReplyThread({
  reply,
  childrenByParentId,
  postId,
  onReplyPosted,
  onThanked,
  onReplyUpdated,
  onReplyDeleted,
}: ForumReplyThreadProps) {
  const [isReplying, setIsReplying] = useState(false)
  const [isEditing, setIsEditing] = useState(false)
  const [lightboxPhoto, setLightboxPhoto] = useState<{ src: string; alt: string } | null>(null)
  const currentUser = useUserStore((state) => state.currentUser)
  const children = childrenByParentId.get(reply.id) ?? []

  const canModerate = currentUser?.role === 'ADMIN' || currentUser?.role === 'MODERATOR'
  const canEdit = !!currentUser && (currentUser.id === reply.author.id || canModerate)

  const handleThank = async () => {
    const updated = await forumService.thankForumReply(reply.id)
    onThanked(updated)
  }

  const handleSubmitReply = async (body: string, photos: NewForumReplyPhotoInput[]) => {
    const created = await forumService.createForumReply({ postId, parentReplyId: reply.id, body, photos })
    onReplyPosted(created)
  }

  const handleReplySave = async (values: {
    body: string
    newPhotos: { mimeType: string; imageBase64: string; caption?: string }[]
    removePhotoIds: string[]
  }) => {
    const updated = await forumService.updateForumReply(reply.id, {
      body: values.body,
      photos: values.newPhotos,
      removePhotoIds: values.removePhotoIds,
    })
    onReplyUpdated(updated)
    setIsEditing(false)
  }

  const handleReplyDelete = async () => {
    const message = children.length > 0 ? 'Delete this reply and all replies to it?' : 'Delete this reply?'
    if (!window.confirm(message)) return
    try {
      await forumService.deleteForumReply(reply.id)
      onReplyDeleted(reply.id)
    } catch (error) {
      window.alert(error instanceof Error ? error.message : 'Could not delete the reply')
    }
  }

  return (
    <div className="forum-reply">
      <div className="forum-reply-meta text-muted">{reply.author.nickname}</div>
      {isEditing ? (
        <ForumEditForm
          initialBody={reply.body}
          existingPhotos={reply.photos}
          onSave={handleReplySave}
          onCancel={() => setIsEditing(false)}
        />
      ) : (
        <>
          <div className="forum-reply-body">{renderRichText(reply.body)}</div>
          {reply.photos.length > 0 && (
            <div className="forum-reply-photos flex flex-wrap gap-2">
              {reply.photos.map((photo) => {
                const src = imageUrl(photo.imageId) ?? ''
                const alt = photo.caption ?? ''
                return (
                  <img
                    key={photo.id}
                    src={src}
                    alt={alt}
                    className="h-20 w-20 cursor-pointer object-cover"
                    onClick={() => setLightboxPhoto({ src, alt })}
                  />
                )
              })}
            </div>
          )}
        </>
      )}
      <div className="forum-reply-actions text-muted">
        <ThanksButton count={reply.thanksCount} pressed={reply.thankedByMe} onThank={handleThank} />
        <button
          type="button"
          className="forum-reply-link"
          onClick={() => setIsReplying((prev) => !prev)}
          aria-label="Reply"
        >
          <ReplyIcon />
        </button>
        {canEdit && !isEditing && (
          <ForumItemActions onEdit={() => setIsEditing(true)} onDelete={handleReplyDelete} />
        )}
      </div>
      {isReplying && <ForumReplyComposer onSubmit={handleSubmitReply} onCancel={() => setIsReplying(false)} />}
      {children.length > 0 && (
        <div className="forum-reply-children">
          {children.map((child) => (
            <ForumReplyThread
              key={child.id}
              reply={child}
              childrenByParentId={childrenByParentId}
              postId={postId}
              onReplyPosted={onReplyPosted}
              onThanked={onThanked}
              onReplyUpdated={onReplyUpdated}
              onReplyDeleted={onReplyDeleted}
            />
          ))}
        </div>
      )}
      {lightboxPhoto && (
        <PhotoLightbox src={lightboxPhoto.src} alt={lightboxPhoto.alt} onClose={() => setLightboxPhoto(null)} />
      )}
    </div>
  )
}

export default ForumReplyThread
