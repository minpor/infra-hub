-- Keep build provenance and deployment receipts after removing the registry tag.
ALTER TABLE builds ADD COLUMN image_retired_at timestamptz;
ALTER TABLE builds ADD COLUMN image_cleanup_pending boolean NOT NULL DEFAULT false;

CREATE TABLE image_cleanup (
    id boolean PRIMARY KEY DEFAULT true CHECK (id),
    enabled boolean NOT NULL DEFAULT false,
    days integer NOT NULL DEFAULT 14 CHECK (days BETWEEN 1 AND 365),
    keep_versions integer NOT NULL DEFAULT 5 CHECK (keep_versions BETWEEN 2 AND 100),
    cache_gib integer NOT NULL DEFAULT 12 CHECK (cache_gib BETWEEN 0 AND 1024),
    requested boolean NOT NULL DEFAULT false,
    running boolean NOT NULL DEFAULT false,
    last_finished_at timestamptz,
    last_error text,
    last_count integer,
    freed_bytes bigint
);
INSERT INTO image_cleanup DEFAULT VALUES;
