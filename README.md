# Snowflake SHOW/DESC for Mule 4

A free Mule 4 connector module that runs Snowflake `SHOW` and `DESCRIBE` statements and returns the rows as JSON, by Green Dolphin Software.

## Time limit

Each operation is limited to 60 seconds. When the limit is reached it fails with `SNOWFLAKE-META:CONNECTIVITY` and the message says so. If a statement needs longer, for example a slow `SHOW` on a large account, raise the limit with `timeoutSeconds` on the connection: `timeoutSeconds="180"`. It can be 1 to 1800 (30 minutes) and cannot be switched off.

- The limit covers everything: sign-in, waiting for a warehouse to start (a slow warehouse start counts), the statement, reading the rows and the driver's own retries. When it runs out, the connector closes the call's connections and nothing is sent again.
- A statement may still finish in Snowflake after the limit. It only reads, so nothing changes there.
- The driver retries a failed request at most 3 times (its own default is 7). These operations only read, so let your flow retry if you want more.
- After the limit, the call's thread can take a short while to end. At most 16 calls run or shut down at the same time in one app; a further call waits for a free place, within its own time limit.
- `account` may only contain letters, digits, dot, hyphen and underscore. Anything else is refused with `SNOWFLAKE-META:REJECTED` before connecting.
- To be able to stop the driver, the connector routes each call through a short-lived proxy on `127.0.0.1`. TLS to Snowflake stays end to end. An HTTP proxy set for the JVM (`https.proxyHost`) is used; a proxy that needs a username and password is not supported.

## Why

MuleSoft's Snowflake connector execute operation returns `-2` instead of rows for statements such as `SHOW EXTERNAL TABLES IN DATABASE ...` and `DESC TABLE ...`. This was requested in Salesforce IdeaExchange as ["Show, Desc snowflake statement execution operation in snowflake connector"](https://ideas.salesforce.com/s/idea/a0B8W00000QKxquUAD). This module fills that gap for metadata statements. It is a separate module, not a replacement for MuleSoft's connector: use that one for queries and writes.

Not affiliated with or endorsed by Snowflake or MuleSoft.

## What it does

- Operations `snowflake-meta:show`, `snowflake-meta:describe` and `snowflake-meta:run-metadata-statement`.
- Runs the statement with JDBC `Statement.execute()` and reads `getResultSet()`, so `SHOW` and `DESC` return rows.
- Read-only by design: exactly one `SHOW`, `DESC` or `DESCRIBE` statement is accepted. Anything else (`SELECT`, `DROP`, `USE ROLE`, several statements, statements chained with `;` or the `->>` pipe, comments inside the statement) is rejected before it reaches Snowflake with the typed error `SNOWFLAKE-META:REJECTED`. A comment before the statement is dropped. As with any tool, give the Snowflake user a role with only the rights it needs.
- Typed errors: `SNOWFLAKE-META:REJECTED`, `AUTH`, `SQL`, `CONNECTIVITY`. Error messages carry only the Snowflake error code, never credentials, keys or server text.
- Connection: account identifier (`ORG-ACCOUNT`), user, and a PKCS8 PEM private key (key pair) or a password, plus optional role, warehouse, database, schema. Snowflake may require MFA for password sign-in; a key pair on a service user is the usual route.
- Needs Mule 4.6 or later (Java 17).

Example:

```xml
<snowflake-meta:config name="Snowflake_Meta_Config">
  <snowflake-meta:account-connection account="${snowflake.account}" user="${snowflake.user}" privateKeyPem="${secure::snowflake.key}"/>
</snowflake-meta:config>

<flow name="listDatabases">
  <snowflake-meta:show config-ref="Snowflake_Meta_Config" objects="DATABASES"/>
</flow>
```

## Install

Download `mule-snowflake-show-desc-connector-0.1.3-mule-plugin.jar` and `mule-snowflake-show-desc-connector-0.1.3.pom` from the [latest release](https://github.com/green-dolphin-software/mule-snowflake-show-desc-connector/releases/latest) and put them in your local Maven repository (the client code is packed inside the jar; nothing else from this project is needed):

```
mvn install:install-file -Dfile=mule-snowflake-show-desc-connector-0.1.3-mule-plugin.jar -DpomFile=mule-snowflake-show-desc-connector-0.1.3.pom -Dclassifier=mule-plugin -Dpackaging=jar
```

Then add it to your Mule app's `pom.xml`:

```xml
<dependency>
  <groupId>ai.greendolphin.connectors</groupId>
  <artifactId>mule-snowflake-show-desc-connector</artifactId>
  <version>0.1.3</version>
  <classifier>mule-plugin</classifier>
</dependency>
```

## Tests

- Unit tests (statement guard, rows to JSON, error mapping) on an in-memory database.
- A live test and a MUnit suite that run against a real Snowflake account when `GD_SF_ACCOUNT`, `GD_SF_USER` and `GD_SF_KEY_PEM` are set in the environment; otherwise the live test is skipped.

```
mvn -f snowflake-client/pom.xml install
mvn -f snowflake-connector/pom.xml install
mvn -f snowflake-example/pom.xml test
```

Needs JDK 17 and Maven 3.9. The connector's parent is not in Maven Central: add `https://repository.mulesoft.org/releases/` as a repository and plugin repository in your Maven `settings.xml`.

## Changes

- **0.1.3** A reply that stops halfway no longer hangs the call. Each operation has a time limit, 60 seconds unless you change it (see Time limit).
- **0.1.2** The client code is now packed inside the connector jar, so it installs without any other file from this project. MUnit suite extended with chained-statement cases (`SHOW ...; DROP ...` and `SHOW ... ->> DROP ...` are rejected) and a live `DESC`.
- **0.1.1** Security fix: 0.1.0 let a second statement through when it was chained with Snowflake's `->>` pipe. The check is now an allow-list. Use 0.1.1 or later.

License: MIT, Copyright (c) 2026 Green Dolphin Software.

---
**Built by [Green Dolphin Software](https://greendolphin.ai)** - we build integrations and plugins for Salesforce, MuleSoft and the tools around them.
Need a custom plugin or an integration built? [Tell us about your project](https://greendolphin.ai/intake?utm_source=mulesoft&utm_medium=plugin&utm_campaign=mule-snowflake-show-desc-connector)
