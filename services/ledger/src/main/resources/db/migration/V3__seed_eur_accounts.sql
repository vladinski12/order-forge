-- Each order debits payments-clearing and credits sales-revenue (SPECS §5.2).
-- The ids are fixed, so they are the same in every environment.
INSERT INTO accounts (id, name, currency)
VALUES
    ('d2454f28-2589-41aa-afb7-42ce07ce1607', 'payments-clearing', 'EUR'),
    ('8dfff98b-5e7e-4630-8c2a-c83588823b44', 'sales-revenue', 'EUR');
