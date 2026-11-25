ALTER TABLE projects ADD COLUMN source_provider varchar(20) NOT NULL DEFAULT 'GITHUB'
    CHECK (source_provider IN ('GITHUB', 'INFRA_HUB'));
ALTER TABLE builds ADD COLUMN source_provider varchar(20) NOT NULL DEFAULT 'GITHUB'
    CHECK (source_provider IN ('GITHUB', 'INFRA_HUB'));
