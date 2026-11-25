CREATE TABLE personal_secrets (
    id uuid PRIMARY KEY,
    name varchar(128) NOT NULL UNIQUE,
    encrypted_value text NOT NULL,
    version uuid NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE mcp_secret_grants (
    token_id uuid NOT NULL REFERENCES mcp_tokens(id) ON DELETE CASCADE,
    secret_id uuid NOT NULL REFERENCES personal_secrets(id) ON DELETE CASCADE,
    PRIMARY KEY (token_id, secret_id)
);
CREATE INDEX mcp_secret_grants_secret_idx ON mcp_secret_grants(secret_id);

CREATE TABLE mcp_secret_reads (
    id uuid PRIMARY KEY,
    token_id uuid NOT NULL REFERENCES mcp_tokens(id) ON DELETE CASCADE,
    secret_name varchar(128) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX mcp_secret_reads_created_idx ON mcp_secret_reads(created_at DESC);
