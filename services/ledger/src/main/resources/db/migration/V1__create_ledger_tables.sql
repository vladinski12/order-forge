CREATE TABLE currencies (code CHAR(3) PRIMARY KEY);

INSERT INTO currencies (code) VALUES ('EUR');

CREATE TABLE accounts (
    id UUID PRIMARY KEY,
    name TEXT NOT NULL,
    currency CHAR(3) NOT NULL REFERENCES currencies (code),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT unique_account_name_per_currency UNIQUE (name, currency)
);

CREATE TABLE transactions (
    id UUID PRIMARY KEY,
    message_id TEXT NOT NULL CHECK (
        char_length(message_id) BETWEEN 1 AND 128
    ),
    order_id UUID NOT NULL,
    currency CHAR(3) NOT NULL REFERENCES currencies (code),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT unique_message_id UNIQUE (message_id),
    CONSTRAINT unique_order_id UNIQUE (order_id)
);

CREATE TABLE entries (
    id UUID PRIMARY KEY,
    transaction_id UUID NOT NULL REFERENCES transactions (id),
    account_id UUID NOT NULL REFERENCES accounts (id),
    amount BIGINT NOT NULL,
    type TEXT NOT NULL CHECK (type IN ('DEBIT', 'CREDIT')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT positive_amount CHECK (amount > 0)
);
