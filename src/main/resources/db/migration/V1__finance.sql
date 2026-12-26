-- Every row belongs to one person (identity_id from identity-service /me); every statement is scoped by it.

-- amount NULL = not known yet (the bell asks for it). Both the original and the EUR amount are kept: a snapshot, no rate history.
CREATE TABLE finance.expense (
    expense_id  uuid PRIMARY KEY DEFAULT uuidv7(),
    identity_id uuid NOT NULL,
    spent_at    timestamptz NOT NULL DEFAULT now(),
    category    text NOT NULL CHECK (category IN ('GROCERIES', 'EATING_OUT', 'GOING_OUT', 'TRANSPORT', 'TRAVEL', 'HOME', 'HEALTH', 'SHOPPING', 'OTHER')),
    note        text NOT NULL CHECK (length(note) BETWEEN 1 AND 200),
    amount      numeric(14, 2) CHECK (amount >= 0),
    currency    char(3) NOT NULL,
    amount_eur  numeric(14, 2),
    rate        numeric(18, 8) NOT NULL,
    rate_date   date NOT NULL,
    -- ESTIMATED: from Shopping (yellow marker); UNCONFIRMED: a recurring cost waiting for "Paid?"; CONFIRMED: real.
    status      text NOT NULL CHECK (status IN ('ESTIMATED', 'UNCONFIRMED', 'CONFIRMED')),
    source      text NOT NULL CHECK (source IN ('MANUAL', 'SHOPPING', 'RECEIPT', 'RECURRING')),
    -- Natural key of what created it (recurring id + month, receipt id): a repeated event or request changes nothing.
    source_ref  text UNIQUE,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX expense_by_month ON finance.expense (identity_id, spent_at);

-- Lines of a shopping trip or a receipt; amounts in the expense's currency.
CREATE TABLE finance.expense_line (
    expense_id  uuid NOT NULL REFERENCES finance.expense ON DELETE CASCADE,
    position    int NOT NULL,
    name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
    product_key text,
    amount      numeric(14, 2) CHECK (amount >= 0),
    bought_at   timestamptz,
    purchase_id uuid UNIQUE,
    PRIMARY KEY (expense_id, position)
);

-- A category the person picked for a text is used again next time.
CREATE TABLE finance.category_choice (
    identity_id uuid NOT NULL,
    note_key    text NOT NULL,
    category    text NOT NULL,
    PRIMARY KEY (identity_id, note_key)
);

CREATE TABLE finance.budget (
    identity_id uuid PRIMARY KEY,
    monthly_eur numeric(14, 2) NOT NULL CHECK (monthly_eur >= 0)
);

-- ECB rates: units of currency per 1 EUR, latest table only.
CREATE TABLE finance.rate (
    currency  char(3) PRIMARY KEY,
    rate      numeric(18, 8) NOT NULL CHECK (rate > 0),
    rate_date date NOT NULL
);

-- Income is AES-256-GCM ciphertext (ADR-024); month 'base' is the plan, 'YYYY-MM' overrides one month.
CREATE TABLE finance.income (
    identity_id uuid NOT NULL,
    month       text NOT NULL CHECK (month = 'base' OR month ~ '^\d{4}-\d{2}$'),
    ciphertext  bytea NOT NULL,
    key_id      text NOT NULL,
    PRIMARY KEY (identity_id, month)
);

CREATE TABLE finance.recurring (
    recurring_id uuid PRIMARY KEY DEFAULT uuidv7(),
    identity_id  uuid NOT NULL,
    name         text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
    category     text NOT NULL,
    amount       numeric(14, 2) NOT NULL CHECK (amount >= 0),
    currency     char(3) NOT NULL,
    day_of_month int NOT NULL CHECK (day_of_month BETWEEN 1 AND 31),
    created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX recurring_by_person ON finance.recurring (identity_id);

-- One month different: another amount, or skipped.
CREATE TABLE finance.recurring_month (
    recurring_id uuid NOT NULL REFERENCES finance.recurring ON DELETE CASCADE,
    month        text NOT NULL CHECK (month ~ '^\d{4}-\d{2}$'),
    amount       numeric(14, 2) CHECK (amount >= 0),
    skipped      boolean NOT NULL DEFAULT false,
    PRIMARY KEY (recurring_id, month)
);

-- Transactional outbox (ADR-023): written with the change, sent and deleted by the publisher.
CREATE TABLE finance.outbox (
    event_id    uuid PRIMARY KEY,
    exchange    text NOT NULL,
    routing_key text NOT NULL,
    body        text NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);
