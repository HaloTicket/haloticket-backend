-- Module Blog (event-service, event_db). Áp dụng lên event_db. Có tính idempotent.
-- event-service cũng tạo các bảng qua Hibernate ddl-auto=update; file này bổ sung những ràng buộc Hibernate không tự sinh:
-- khóa ngoại giữa các bảng Blog, ràng buộc CHECK và partial unique index giới hạn mỗi bài chỉ có tối đa một phiên bản đang mở.
-- Không tạo khóa ngoại trỏ sang bảng events/users (thuộc aggregate/service khác).

CREATE TABLE IF NOT EXISTS blog_categories (
    id            VARCHAR(255) PRIMARY KEY,
    name          VARCHAR(100) NOT NULL,
    slug          VARCHAR(120) NOT NULL,
    description   VARCHAR(500),
    display_order INT          NOT NULL DEFAULT 0,
    is_active     BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMP,
    updated_at    TIMESTAMP,
    CONSTRAINT uk_blog_categories_slug UNIQUE (slug),
    CONSTRAINT uk_blog_categories_name UNIQUE (name)
);

CREATE TABLE IF NOT EXISTS blog_tags (
    id         VARCHAR(255) PRIMARY KEY,
    name       VARCHAR(60) NOT NULL,
    slug       VARCHAR(80) NOT NULL,
    created_at TIMESTAMP,
    updated_at TIMESTAMP,
    CONSTRAINT uk_blog_tags_slug UNIQUE (slug),
    CONSTRAINT uk_blog_tags_name UNIQUE (name)
);

CREATE TABLE IF NOT EXISTS blog_media (
    id                VARCHAR(255) PRIMARY KEY,
    object_key        VARCHAR(500) NOT NULL,
    original_filename VARCHAR(255),
    mime_type         VARCHAR(100),
    file_size         BIGINT,
    width             INT,
    height            INT,
    uploaded_by       VARCHAR(255) NOT NULL,
    status            VARCHAR(16)  NOT NULL,
    created_at        TIMESTAMP,
    CONSTRAINT ck_blog_media_status CHECK (status IN ('PENDING', 'READY', 'REJECTED', 'DELETED'))
);
CREATE INDEX IF NOT EXISTS idx_blog_media_uploader ON blog_media (uploaded_by);

CREATE TABLE IF NOT EXISTS blog_posts (
    id                    VARCHAR(255) PRIMARY KEY,
    slug                  VARCHAR(160) NOT NULL,
    author_id             VARCHAR(255) NOT NULL,
    author_type           VARCHAR(16)  NOT NULL,
    organizer_id          VARCHAR(255),
    organizer_profile_id  VARCHAR(255),
    status                VARCHAR(16)  NOT NULL,
    published_revision_id VARCHAR(255),
    latest_revision_id    VARCHAR(255),
    is_featured           BOOLEAN      NOT NULL DEFAULT FALSE,
    featured_order        INT,
    view_count            BIGINT       NOT NULL DEFAULT 0,
    published_at          TIMESTAMP,
    created_at            TIMESTAMP,
    updated_at            TIMESTAMP,
    deleted_at            TIMESTAMP,
    version               BIGINT,
    CONSTRAINT uk_blog_posts_slug UNIQUE (slug),
    CONSTRAINT ck_blog_posts_author_type CHECK (author_type IN ('ADMIN', 'ORGANIZER')),
    CONSTRAINT ck_blog_posts_status CHECK (status IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'ARCHIVED')),
    -- Bài chính thức của Admin không có organizer_id; bài của BTC luôn có organizer_id
    CONSTRAINT ck_blog_posts_owner CHECK ((author_type = 'ADMIN' AND organizer_id IS NULL) OR (author_type = 'ORGANIZER' AND organizer_id IS NOT NULL))
);
CREATE INDEX IF NOT EXISTS idx_blog_posts_status ON blog_posts (status);
CREATE INDEX IF NOT EXISTS idx_blog_posts_organizer ON blog_posts (organizer_id);
CREATE INDEX IF NOT EXISTS idx_blog_posts_author ON blog_posts (author_id);
CREATE INDEX IF NOT EXISTS idx_blog_posts_published_at ON blog_posts (published_at);
ALTER TABLE blog_posts ADD COLUMN IF NOT EXISTS organizer_profile_id VARCHAR(255);

CREATE TABLE IF NOT EXISTS blog_post_revisions (
    id               VARCHAR(255) PRIMARY KEY,
    post_id          VARCHAR(255) NOT NULL REFERENCES blog_posts (id),
    version_number   INT          NOT NULL,
    title            VARCHAR(200) NOT NULL,
    excerpt          VARCHAR(500),
    content_json     JSONB        NOT NULL,
    content_text     TEXT,
    search_text      TEXT,
    cover_media_id   VARCHAR(255),
    cover_alt        VARCHAR(300),
    cover_caption    VARCHAR(500),
    category_id      VARCHAR(255) REFERENCES blog_categories (id),
    seo_title        VARCHAR(200),
    seo_description  VARCHAR(320),
    reading_time     INT          NOT NULL DEFAULT 0,
    revision_status  VARCHAR(16)  NOT NULL,
    created_by       VARCHAR(255) NOT NULL,
    submitted_at     TIMESTAMP,
    reviewed_by      VARCHAR(255),
    reviewed_at      TIMESTAMP,
    rejection_reason TEXT,
    created_at       TIMESTAMP,
    updated_at       TIMESTAMP,
    version          BIGINT,
    CONSTRAINT uk_blog_revision_post_version UNIQUE (post_id, version_number),
    CONSTRAINT ck_blog_revision_status CHECK (revision_status IN ('DRAFT', 'PENDING_REVIEW', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT ck_blog_revision_doc CHECK (jsonb_typeof(content_json) = 'object' AND content_json ->> 'type' = 'doc')
);
CREATE INDEX IF NOT EXISTS idx_blog_revisions_post ON blog_post_revisions (post_id);
ALTER TABLE blog_post_revisions ADD COLUMN IF NOT EXISTS featured_requested BOOLEAN;
CREATE INDEX IF NOT EXISTS idx_blog_revisions_status_submitted ON blog_post_revisions (revision_status, submitted_at);
CREATE INDEX IF NOT EXISTS idx_blog_revisions_category ON blog_post_revisions (category_id);
-- Mỗi bài viết chỉ được có tối đa một phiên bản đang mở (DRAFT hoặc PENDING_REVIEW) để tránh tranh chấp đồng thời
CREATE UNIQUE INDEX IF NOT EXISTS uk_blog_revision_one_open ON blog_post_revisions (post_id) WHERE revision_status IN ('DRAFT', 'PENDING_REVIEW');

ALTER TABLE blog_posts DROP CONSTRAINT IF EXISTS fk_blog_posts_latest_revision;
ALTER TABLE blog_posts ADD CONSTRAINT fk_blog_posts_latest_revision FOREIGN KEY (latest_revision_id) REFERENCES blog_post_revisions (id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE blog_posts DROP CONSTRAINT IF EXISTS fk_blog_posts_published_revision;
ALTER TABLE blog_posts ADD CONSTRAINT fk_blog_posts_published_revision FOREIGN KEY (published_revision_id) REFERENCES blog_post_revisions (id) DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE IF NOT EXISTS blog_revision_tags (
    id          VARCHAR(255) PRIMARY KEY,
    revision_id VARCHAR(255) NOT NULL REFERENCES blog_post_revisions (id) ON DELETE CASCADE,
    tag_id      VARCHAR(255) NOT NULL REFERENCES blog_tags (id),
    CONSTRAINT uk_blog_revision_tag UNIQUE (revision_id, tag_id)
);
CREATE INDEX IF NOT EXISTS idx_blog_revision_tags_tag ON blog_revision_tags (tag_id);

CREATE TABLE IF NOT EXISTS blog_revision_events (
    id            VARCHAR(255) PRIMARY KEY,
    revision_id   VARCHAR(255) NOT NULL REFERENCES blog_post_revisions (id) ON DELETE CASCADE,
    event_id      VARCHAR(255) NOT NULL,
    display_order INT          NOT NULL DEFAULT 0,
    created_at    TIMESTAMP,
    CONSTRAINT uk_blog_revision_event UNIQUE (revision_id, event_id)
);
CREATE INDEX IF NOT EXISTS idx_blog_revision_events_event ON blog_revision_events (event_id);

CREATE TABLE IF NOT EXISTS blog_moderation_logs (
    id              VARCHAR(255) PRIMARY KEY,
    post_id         VARCHAR(255) NOT NULL REFERENCES blog_posts (id),
    revision_id     VARCHAR(255),
    action          VARCHAR(16)  NOT NULL,
    previous_status VARCHAR(16),
    new_status      VARCHAR(16),
    performed_by    VARCHAR(255) NOT NULL,
    reason          TEXT,
    created_at      TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_blog_logs_post ON blog_moderation_logs (post_id, created_at);
CREATE INDEX IF NOT EXISTS idx_blog_logs_revision ON blog_moderation_logs (revision_id);

-- Hộp thư đi (transactional outbox) phát sự kiện thông báo kiểm duyệt Blog sang Kafka
CREATE TABLE IF NOT EXISTS blog_notification_outbox (
    id              VARCHAR(255) PRIMARY KEY,
    event_key       VARCHAR(180) NOT NULL,
    post_id         VARCHAR(255) NOT NULL,
    event_type      VARCHAR(40)  NOT NULL,
    payload         TEXT         NOT NULL,
    status          VARCHAR(20)  NOT NULL,
    retry_count     INT          NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP    NOT NULL,
    created_at      TIMESTAMP    NOT NULL,
    published_at    TIMESTAMP,
    CONSTRAINT uk_blog_notif_outbox_event_key UNIQUE (event_key),
    CONSTRAINT ck_blog_notif_outbox_status CHECK (status IN ('PENDING', 'PUBLISHED'))
);
CREATE INDEX IF NOT EXISTS idx_blog_notif_outbox_due ON blog_notification_outbox (status, next_attempt_at, created_at);
