-- What each user may do (SPECS §5.3). The users themselves are created by db/init-roles.sh.
GRANT SELECT ON currencies, accounts TO ledger_app;
GRANT SELECT, INSERT ON transactions TO ledger_app;
GRANT SELECT ON entries TO ledger_app;
-- Every column except created_at, so the service can't back-date an entry. On transactions a
-- trigger already sets it (V2).
GRANT INSERT (id, transaction_id, account_id, amount, type) ON entries TO ledger_app;

-- ledger_readonly reads every table, including ones that later migrations create.
GRANT SELECT ON ALL TABLES IN SCHEMA public TO ledger_readonly;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO ledger_readonly;
