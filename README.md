# Snowflake SHOW/DESC for Mule 4

A free Mule 4 connector module that runs Snowflake `SHOW` and `DESCRIBE` statements and returns the rows as JSON, by Green Dolphin Software.

## Time limit

Each operation is limited to 60 seconds. When the limit is reached it fails with `SNOWFLAKE-META:CONNECTIVITY` and the message says so. If a statement needs longer, for example a slow `SHOW` on a large account, raise the limit with `timeoutSeconds` on the connection: `timeoutSeconds="180"`. It can be 1 to 1800 (30 minutes). `timeoutSeconds="0"` switches the limit off (see Proxies).

- The limit covers everything: sign-in, waiting for a warehouse to start (a slow warehouse start counts), the statement, reading the rows and the driver's own retries. When it runs out, the connector closes the call's connections and nothing is sent again.
- A statement may still finish in Snowflake after the limit. It only reads, so nothing changes there.
- The driver retries a failed request at most 3 times (its own default is 7). These operations only read, so let your flow retry if you want more.
- After the limit, the call's thread can take a short while to end. At most 16 calls run or shut down at the same time in one app; a further call waits for a free place, within its own time limit.
- `account` may only contain letters, digits, dot, hyphen and underscore. Anything else is refused with `SNOWFLAKE-META:REJECTED` before connecting.
- To be able to stop the driver, the connector routes each call through a short-lived proxy inside your app. It listens on `127.0.0.1` only, on a random port, only while a call runs, and only for the driver, which holds a random secret. It forwards TLS to your Snowflake account and to Snowflake's result storage (S3, Azure Blob Storage, Google Cloud Storage), and allows the hosts of certificate revocation checks (the driver has OCSP switched off by default). It does not decrypt or log anything: the driver checks Snowflake's certificate itself.

### Proxies

If you reach Snowflake through an HTTP proxy, keep your settings as they are. The connector uses the same JVM settings as the driver did in 0.1.2: `http.useProxy` with `http.proxyHost` and `http.proxyPort` (and `http.proxyUser`, `http.proxyPassword` if the proxy wants a login, or the `https.` variants), `http.nonProxyHosts`, or the standard `https.proxyHost` and `https.proxyPort`.

With the time limit on, the connector gives a proxy a Basic login itself. If the proxy offers only Digest, NTLM or Negotiate, that call is handed to the driver to connect as in 0.1.2: it still returns by the time limit, but a stalled connection is not cut off behind it. Such a call takes a few seconds longer than in 0.1.2 (about 3 seconds in our tests). The password is only sent as Basic to a proxy that offers Basic. If anything else about your network does not work with the limit on, set `timeoutSeconds="0"`: the connector then connects exactly as 0.1.2 did, with none of the above. Without the limit, a Snowflake reply that stops partway can hang the call.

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

Download `mule-snowflake-show-desc-connector-0.1.5-mule-plugin.jar` and `mule-snowflake-show-desc-connector-0.1.5.pom` from the [latest release](https://github.com/green-dolphin-software/mule-snowflake-show-desc-connector/releases/latest) and put them in your local Maven repository (the client code is packed inside the jar; nothing else from this project is needed):

```
mvn install:install-file -Dfile=mule-snowflake-show-desc-connector-0.1.5-mule-plugin.jar -DpomFile=mule-snowflake-show-desc-connector-0.1.5.pom -Dclassifier=mule-plugin -Dpackaging=jar
```

Then add it to your Mule app's `pom.xml`:

```xml
<dependency>
  <groupId>ai.greendolphin.connectors</groupId>
  <artifactId>mule-snowflake-show-desc-connector</artifactId>
  <version>0.1.5</version>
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

- **0.1.5** A proxy that sends a very long quoted realm in its sign-in request no longer makes the check fail with a stack overflow. No other change.
- **0.1.4** Use 0.1.4 or later: with a wrong proxy password, 0.1.3 tries it several times and can lock the proxy user. A wrong proxy password is tried once per call (earlier versions and the driver sent it many times, which can lock the proxy user; the driver's cloud metadata probes, which also carried it, are switched off), and the password is no longer sent as Basic to a proxy that only offers Digest, NTLM or Negotiate. More hosts are allowed for accounts on Google Cloud and Azure.
- **0.1.3** A reply that stops halfway no longer hangs the call. Each operation has a time limit, 60 seconds unless you change it (see Time limit). Security fix: the `account` value is now checked; in 0.1.2 and earlier a crafted value could send the sign-in, including a password, to another server.
- **0.1.2** The client code is now packed inside the connector jar, so it installs without any other file from this project. MUnit suite extended with chained-statement cases (`SHOW ...; DROP ...` and `SHOW ... ->> DROP ...` are rejected) and a live `DESC`.
- **0.1.1** Security fix: 0.1.0 let a second statement through when it was chained with Snowflake's `->>` pipe. The check is now an allow-list. Use 0.1.1 or later.

License: MIT, Copyright (c) 2026 Green Dolphin Software.

---
**Built by [Green Dolphin Software](https://greendolphin.ai)** - we build integrations and plugins for Salesforce, MuleSoft and the tools around them.
Need a custom plugin or an integration built? [Tell us about your project](https://greendolphin.ai/intake?utm_source=mulesoft&utm_medium=plugin&utm_campaign=mule-snowflake-show-desc-connector)
