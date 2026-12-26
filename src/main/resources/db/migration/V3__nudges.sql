-- A nudge (ADR-022) is published once per thing and period: "Is the leasing paid?" once per expense, the weekly
-- "N expenses have no amount" once per ISO week.
CREATE TABLE finance.nudge_sent (
    identity_id uuid NOT NULL,
    kind        text NOT NULL,
    period      text NOT NULL,
    sent_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (identity_id, kind, period)
);
