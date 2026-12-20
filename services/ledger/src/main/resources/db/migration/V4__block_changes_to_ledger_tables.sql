-- Ledger history never changes (SPECS §5.3). ledger_app has no grants for this anyway; these
-- triggers also stop ledger_owner, unless a migration visibly drops them.
CREATE FUNCTION reject_ledger_change() RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, public, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION '% on % is not allowed: ledger data never changes', TG_OP, TG_TABLE_NAME
        USING ERRCODE = 'check_violation';
END;
$$;

-- Per statement, so even a change that matches no rows fails loudly.
CREATE TRIGGER append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON currencies
FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_change();

CREATE TRIGGER append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON transactions
FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_change();

CREATE TRIGGER append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON entries
FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_change();

-- An account may be renamed, but never deleted or moved to another currency.
CREATE TRIGGER keep_accounts
BEFORE DELETE OR TRUNCATE ON accounts
FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_change();

CREATE TRIGGER keep_account_currency
BEFORE UPDATE ON accounts
FOR EACH ROW
WHEN (OLD.currency IS DISTINCT FROM NEW.currency)
EXECUTE FUNCTION reject_ledger_change();
