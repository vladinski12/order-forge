-- Debits = credits, at least one entry, one currency, and no entries added later (SPECS §5.3).
-- Every function pins search_path with pg_temp last: otherwise a session could create a temporary
-- table named "entries" or "accounts" and have the checks read that instead of the real one.

-- The balance check sums entries per transaction; Postgres doesn't index foreign keys.
CREATE INDEX entries_transaction_id_idx ON entries (transaction_id);

-- Which DB transaction inserted the row. 64-bit, so unlike xmin it never wraps around.
-- The default only fills rows that already exist; from here on the trigger sets the value.
ALTER TABLE transactions
ADD COLUMN created_xact XID8 NOT NULL DEFAULT pg_current_xact_id();

ALTER TABLE transactions ALTER COLUMN created_xact DROP DEFAULT;

CREATE FUNCTION set_transaction_created_xact() RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, public, pg_temp
AS $$
BEGIN
    -- Overwrites whatever the client sent, so the value can't be forged.
    NEW.created_xact := pg_current_xact_id();
    RETURN NEW;
END;
$$;

CREATE TRIGGER set_created_xact
BEFORE INSERT ON transactions
FOR EACH ROW EXECUTE FUNCTION set_transaction_created_xact();

CREATE FUNCTION reject_entry_from_another_db_transaction() RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
    parent_xact XID8;
BEGIN
    SELECT created_xact INTO parent_xact FROM transactions WHERE id = NEW.transaction_id;

    -- IS DISTINCT FROM also rejects a parent we can't see. Leaving that case to the foreign key
    -- would let the entry in if another session committed the parent between the two checks.
    IF parent_xact IS DISTINCT FROM pg_current_xact_id() THEN
        RAISE EXCEPTION 'transaction % was not inserted by the current DB transaction', NEW.transaction_id
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER reject_late_entry
BEFORE INSERT ON entries
FOR EACH ROW EXECUTE FUNCTION reject_entry_from_another_db_transaction();

CREATE FUNCTION check_transaction_balanced() RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
    checked_id UUID;
    entry_count BIGINT;
    -- NUMERIC, because a sum of BIGINTs can exceed BIGINT.
    debits NUMERIC;
    credits NUMERIC;
    other_currency_count BIGINT;
BEGIN
    IF TG_TABLE_NAME = 'transactions' THEN
        checked_id := NEW.id;
    ELSE
        checked_id := NEW.transaction_id;
    END IF;

    SELECT
        count(*),
        coalesce(sum(e.amount) FILTER (WHERE e.type = 'DEBIT'), 0),
        coalesce(sum(e.amount) FILTER (WHERE e.type = 'CREDIT'), 0),
        count(*) FILTER (WHERE a.currency <> t.currency)
    INTO entry_count, debits, credits, other_currency_count
    FROM entries AS e
    JOIN transactions AS t ON t.id = e.transaction_id
    JOIN accounts AS a ON a.id = e.account_id
    WHERE e.transaction_id = checked_id;

    IF entry_count = 0 THEN
        RAISE EXCEPTION 'transaction % has no entries', checked_id
            USING ERRCODE = 'check_violation';
    END IF;

    IF other_currency_count > 0 THEN
        RAISE EXCEPTION 'transaction % has entries on accounts in another currency', checked_id
            USING ERRCODE = 'check_violation';
    END IF;

    IF debits <> credits THEN
        RAISE EXCEPTION 'transaction % is unbalanced: debits %, credits %', checked_id, debits, credits
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NULL;
END;
$$;

-- Deferred to commit, because a transaction is incomplete until its last entry is in.
-- On transactions it catches a transaction with no entries at all.
CREATE CONSTRAINT TRIGGER transaction_balanced
AFTER INSERT ON transactions
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION check_transaction_balanced();

CREATE CONSTRAINT TRIGGER transaction_balanced
AFTER INSERT ON entries
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION check_transaction_balanced();
