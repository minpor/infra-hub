CREATE TABLE runner_metrics (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    observed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    build_id uuid REFERENCES builds(id) ON DELETE CASCADE,
    reading jsonb NOT NULL
);
CREATE INDEX runner_metrics_time ON runner_metrics(observed_at);
