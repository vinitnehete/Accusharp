-- Migration: what a company subscribes to (services, access dates, logo)
-- ================================================================
-- NOTHING HAS TO BE RUN BY HAND. Hibernate (ddl-auto=update) adds everything
-- below on the first start, and every new column is nullable, so a populated
-- database needs no backfill:
--
--   company.modules             NULL  -> every service      (as before)
--   company.subscription_start  NULL  -> no start limit     (as before)
--   company.subscription_end    NULL  -> no end date        (as before)
--
-- This file is the same change written out, for a database where the schema is
-- managed by hand (ddl-auto=validate or none). PostgreSQL syntax.

ALTER TABLE company ADD COLUMN IF NOT EXISTS modules            VARCHAR(200);
ALTER TABLE company ADD COLUMN IF NOT EXISTS subscription_start DATE;
ALTER TABLE company ADD COLUMN IF NOT EXISTS subscription_end   DATE;

CREATE TABLE IF NOT EXISTS company_logo (
    company_id   BIGINT      NOT NULL PRIMARY KEY,
    content_type VARCHAR(30) NOT NULL,
    data         BYTEA       NOT NULL
);

-- ---- reading it back ---------------------------------------------------
-- modules is a comma-separated list. NULL and '' are different on purpose:
--   NULL                                  nobody chose: every service
--   ''                                    payroll only (the base product)
--   'ATTENDANCE_AUTOMATION'               payroll + automated attendance
--   'ATTENDANCE_AUTOMATION,CONTRACTORS'   everything
SELECT company_code, modules, subscription_start, subscription_end FROM company ORDER BY company_code;

-- Companies whose subscription has run out, or runs out in the next 30 days:
SELECT company_code, company_name, subscription_end
FROM company
WHERE subscription_end IS NOT NULL AND subscription_end < CURRENT_DATE + 30
ORDER BY subscription_end;
