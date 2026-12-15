# SPEC - Snowflake SHOW/DESC for Mule 4 (by Green Dolphin Software)

Status: private; tested against a Green Dolphin Snowflake trial account (see tests) once the integration test has run; unit tests use an in-memory H2 database.

## Problem (Salesforce IdeaExchange, MuleSoft / Connectors)
"Show, Desc snowflake statement execution operation in snowflake connector": MuleSoft's Snowflake connector execute operation returns -2 for `SHOW ...` and `DESC TABLE ...` instead of the result set (http://ideas.salesforce.com/s/idea/a0B8W00000QKxquUAD, read 2026-12-14).

## What this module does
Operations `show`, `describe` and `run-metadata-statement`: run one Snowflake `SHOW` / `DESC` / `DESCRIBE` statement over JDBC with `Statement.execute()` + `getResultSet()` and return the rows as a JSON array of objects. Read-only by design: anything else, and multi-statement text, is rejected before it reaches Snowflake.

## Auth
Key pair (PKCS8 PEM private key) or password. Snowflake may require MFA for password sign-in; key pair is the service-user route.

## Not in scope
General SQL execution, pooling, writes. Use MuleSoft's own connector for those.
