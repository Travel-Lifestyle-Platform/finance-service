-- Recurring costs have one category of their own, "Fixed costs" (Human, 2026-12-26): no choice to make for them.
ALTER TABLE finance.expense DROP CONSTRAINT expense_category_check;
ALTER TABLE finance.expense ADD CONSTRAINT expense_category_check
    CHECK (category IN ('GROCERIES', 'EATING_OUT', 'GOING_OUT', 'TRANSPORT', 'TRAVEL', 'HOME', 'HEALTH', 'SHOPPING', 'FIXED', 'OTHER'));
UPDATE finance.expense SET category = 'FIXED' WHERE source = 'RECURRING';
UPDATE finance.recurring SET category = 'FIXED';
