-- What each user may do (SPECS §5.3). The users themselves are created by db/init-roles.sh.
GRANT SELECT ON currencies, accounts TO ledger_app;
GRANT SELECT, INSERT ON transactions, entries TO ledger_app;

-- ledger_readonly reads every table, including ones that later migrations create.
GRANT SELECT ON ALL TABLES IN SCHEMA public TO ledger_readonly;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO ledger_readonly;
