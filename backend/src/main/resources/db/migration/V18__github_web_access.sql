CREATE TABLE github_web_access (
    github_id bigint PRIMARY KEY CHECK (github_id > 0),
    login varchar(39) NOT NULL
);
