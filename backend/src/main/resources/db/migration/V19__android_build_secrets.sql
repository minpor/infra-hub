ALTER TABLE builds ADD COLUMN android_application_id uuid REFERENCES applications(id) ON DELETE SET NULL;
ALTER TABLE builds ADD COLUMN android_secret_snapshot jsonb NOT NULL DEFAULT '{}';
