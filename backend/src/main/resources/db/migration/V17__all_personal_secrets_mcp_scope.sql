ALTER TABLE mcp_tokens
    ADD COLUMN all_personal_secrets boolean NOT NULL DEFAULT false;
