CREATE TABLE application_secrets (
    application_id uuid NOT NULL REFERENCES applications(id) ON DELETE CASCADE,
    name varchar(128) NOT NULL,
    encrypted_value text NOT NULL,
    version uuid NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(application_id, name)
);
ALTER TABLE deployments ADD COLUMN secret_snapshot jsonb NOT NULL DEFAULT '{}';
