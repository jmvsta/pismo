-- Index every column that references images (id). Deleting an image makes Postgres
-- check each of these foreign keys (to cascade or set null); without an index each check
-- is a full scan of the referencing table, once per deleted image. Forum posts and
-- replies now erase their photos' images when deleted, so this happens in batches.

CREATE INDEX users_avatar_image_idx ON users (avatar_image_id) WHERE avatar_image_id IS NOT NULL;
CREATE INDEX forum_post_photos_image_idx ON forum_post_photos (image_id);
CREATE INDEX forum_reply_photos_image_idx ON forum_reply_photos (image_id);
CREATE INDEX about_page_blocks_image_idx ON about_page_blocks (image_id) WHERE image_id IS NOT NULL;
CREATE INDEX about_page_canvases_background_image_idx
    ON about_page_canvases (background_image_id) WHERE background_image_id IS NOT NULL;
CREATE INDEX about_page_gallery_photos_image_idx ON about_page_gallery_photos (image_id);
