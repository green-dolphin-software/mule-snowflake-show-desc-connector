# Green Dolphin SHOW/DESC helper for Snowflake

<img src="assets/icon.svg" alt="" width="96">

A free Mule 4 connector module that runs Snowflake `SHOW` and `DESCRIBE` statements and returns the rows as JSON, by Green Dolphin Software.

Compatible with Mule 4.

Page: [https://greendolphin.ai/plugins/mule-snowflake](https://greendolphin.ai/plugins/mule-snowflake)

This connector is independent of Snowflake and MuleSoft and is not endorsed by either. Snowflake is a trademark of Snowflake Inc. MuleSoft is a trademark of Salesforce, Inc.

## What it does

- Three operations, `snowflake-meta:show`, `snowflake-meta:describe` and `snowflake-meta:run-metadata-statement`. Each runs one statement with JDBC `Statement.execute()` and reads `getResultSet()`, so `SHOW` and `DESC` return rows.
- Read-only by design: exactly one `SHOW`, `DESC` or `DESCRIBE` statement is accepted. Anything else is rejected before it reaches Snowflake with `SNOWFLAKE-META:REJECTED`.

**Who it is for:** Mule 4 developers who need the result of `SHOW ...` or `DESC ...` in a flow (see [Why](#why)).

**What it needs:** Mule 4.6 or later (Java 17), a Snowflake account, a Snowflake user with a password or an RSA key pair, and network access to your Snowflake account.

**What it does NOT do:** run `SELECT`, writes, `USE ROLE`, several statements, or statements with comments inside; no connection pooling (a connection is opened and closed per call). Use MuleSoft's own Snowflake connector for queries and writes.

## Install

Download `mule-snowflake-show-desc-connector-0.1.7-mule-plugin.jar` and `mule-snowflake-show-desc-connector-0.1.7.pom` from the [latest release](https://github.com/green-dolphin-software/mule-snowflake-show-desc-connector/releases/latest) and put them in your local Maven repository (the client code is packed inside the jar; nothing else from this project is needed):

```
mvn install:install-file -Dfile=mule-snowflake-show-desc-connector-0.1.7-mule-plugin.jar -DpomFile=mule-snowflake-show-desc-connector-0.1.7.pom -Dclassifier=mule-plugin -Dpackaging=jar
```

Then add it to your Mule app's `pom.xml`:

```xml
<dependency>
  <groupId>ai.greendolphin.connectors</groupId>
  <artifactId>mule-snowflake-show-desc-connector</artifactId>
  <version>0.1.7</version>
  <classifier>mule-plugin</classifier>
</dependency>
```

## Setup

Add a global config with an `account-connection`:

```xml
<snowflake-meta:config name="Snowflake_Meta_Config">
  <snowflake-meta:account-connection account="${snowflake.account}" user="${snowflake.user}" privateKeyPem="${secure::snowflake.key}"/>
</snowflake-meta:config>
```

| Field | Required | Meaning |
|---|---|---|
| `account` | yes | Account identifier in the form `ORG-ACCOUNT`. Only letters, digits, dot, hyphen and underscore. The connector connects to `https://<account>.snowflakecomputing.com` (JDBC URL built from it, lower-cased). Anything else fails with `REJECTED`. |
| `user` | yes | Snowflake user name. |
| `privateKeyPem` | one of the two | Private key as unencrypted PKCS8 PEM (RSA). If set, it is used and the password is ignored. |
| `password` | one of the two | Password sign-in. Snowflake may require MFA for passwords, so a key pair on a service user is the usual route. |
| `role` | no | Role for the session; if empty, the user's default role. |
| `warehouse` | no | Warehouse for the session; if empty, the user's default. |
| `database` | no | Database for the session. |
| `schema` | no | Schema for the session. |
| `timeoutSeconds` | no, default `60` | Time limit for one operation, 1 to 1800; `0` switches the limit off. See [Time limit](#time-limit). |

**Credentials.** For a key pair, generate an RSA key pair, store the private key as unencrypted PKCS8 PEM in your secure properties, and register the public key on the user in Snowflake (`ALTER USER <user> SET RSA_PUBLIC_KEY='...'`). Keep keys and passwords in secure properties; never commit them.

**Smallest permissions.** The connector only runs `SHOW`/`DESC`, so give the user a role with only the rights needed to see the objects you want to list (`SHOW` and `DESC` only return objects the role can see). For example, `SHOW TABLES` lists objects on which the current role has at least one privilege, and it does not need a running warehouse. For other object types, check Snowflake's documentation for the statement you use. The connection test runs `SHOW PARAMETERS LIKE 'TIMEZONE' IN SESSION`, which needs no special object rights.

## Operations

All three return a JSON array (media type `application/json`) with one object per row, keyed by column name, in column order. Numbers and booleans stay numbers and booleans, `null` stays `null`, everything else (dates, timestamps and so on) is a string. A statement with no result set returns `[]`.

All three take the optional input `maxRows` (integer, default `10000`, minimum `1`; smaller values are raised to 1). The connector passes it to the JDBC driver as a row limit, so the result is cut at that many rows on the client side. It does not change what Snowflake runs. Snowflake itself limits some statements: without `LIMIT`, `SHOW TABLES` returns an error when the result is larger than 10,000 rows, and `LIMIT` cannot be above 10000. On a large account that error comes back as `SNOWFLAKE-META:SQL` (not a cut list), and raising `maxRows` does not help. Narrow the statement instead, for example `SHOW TABLES IN SCHEMA MYDB.PUBLIC`, or use `LIMIT` with `FROM` to page through the list.

### Show (`snowflake-meta:show`)

| Input | Type | Required | Notes |
|---|---|---|---|
| `objects` | string | yes | Text after `SHOW`, e.g. `DATABASES` or `TABLES IN SCHEMA MYDB.PUBLIC`. |
| `maxRows` | integer | no | Default 10000. |

Runs `SHOW <objects>`.

Shortened example:

```json
[{"name":"ANALYTICS","kind":"STANDARD","owner":"SYSADMIN","retention_time":"1"}]
```

(Shortened example. Columns are whatever Snowflake returns for that statement.)

### Describe (`snowflake-meta:describe`)

| Input | Type | Required | Notes |
|---|---|---|---|
| `objectType` | string | yes | e.g. `TABLE`, `VIEW`. |
| `name` | string | yes | Object name, e.g. `MYDB.PUBLIC.ORDERS`. |
| `maxRows` | integer | no | Default 10000. |

Runs `DESC <objectType> <name>`.

Shortened example:

```json
[{"name":"ID","type":"NUMBER(38,0)","kind":"COLUMN","null?":"N"}]
```

### Run metadata statement (`snowflake-meta:run-metadata-statement`)

| Input | Type | Required | Notes |
|---|---|---|---|
| `statement` | string | yes | One complete `SHOW`, `DESC` or `DESCRIBE` statement. |
| `maxRows` | integer | no | Default 10000. |

What is accepted, for all three operations (the text is checked as one statement):

- It must start with `SHOW`, `DESC` or `DESCRIBE`. A trailing `;` and comments before the statement are dropped.
- Outside quotes only letters, digits, whitespace and `_ $ . , ( ) = @ % ~ / : - *` are allowed. `;`, the `->>` pipe, `--`, `//`, `/*` and `$$` inside the statement, and unclosed quotes, are rejected. Text inside single or double quotes is allowed.

## Example

```xml
<mule xmlns="http://www.mulesoft.org/schema/mule/core"
      xmlns:snowflake-meta="http://www.mulesoft.org/schema/mule/snowflake-meta"
      xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
      xsi:schemaLocation="http://www.mulesoft.org/schema/mule/core http://www.mulesoft.org/schema/mule/core/current/mule.xsd
        http://www.mulesoft.org/schema/mule/snowflake-meta http://www.mulesoft.org/schema/mule/snowflake-meta/current/mule-snowflake-meta.xsd">

  <snowflake-meta:config name="Snowflake_Meta_Config">
    <snowflake-meta:account-connection account="${snowflake.account}" user="${snowflake.user}" privateKeyPem="${secure::snowflake.key}" timeoutSeconds="120"/>
  </snowflake-meta:config>

  <flow name="describeOrders">
    <snowflake-meta:describe config-ref="Snowflake_Meta_Config" objectType="TABLE" name="MYDB.PUBLIC.ORDERS" maxRows="500"/>
    <logger level="INFO" message="#[sizeOf(payload) ++ ' columns']"/>
  </flow>

  <flow name="rejectedExample">
    <try>
      <snowflake-meta:run-metadata-statement config-ref="Snowflake_Meta_Config" statement="DROP TABLE x"/>
      <error-handler>
        <on-error-continue type="SNOWFLAKE-META:REJECTED">
          <logger level="WARN" message="#[error.description]"/>
        </on-error-continue>
      </error-handler>
    </try>
  </flow>
</mule>
```

The first flow returns the `DESC TABLE` rows as a JSON array; the second shows that a `DROP` is refused before it reaches Snowflake.

## Errors and fixes

Error messages carry only the Snowflake error code, never credentials, keys or server text.

| Error type | Caused by | What to do |
|---|---|---|
| `SNOWFLAKE-META:REJECTED` | Statement is empty, is not `SHOW`/`DESC`/`DESCRIBE`, or has several statements, comments, `;`, `->>`, `$$` or unclosed quotes; `account` has characters outside the allowed set; `timeoutSeconds` outside 0 to 1800. | Send one plain `SHOW`/`DESC` statement; fix the account identifier or the time limit. |
| `SNOWFLAKE-META:AUTH` | Private key is not an unencrypted PKCS8 PEM RSA key; Snowflake error 390100 (incorrect user or password) or 390144. | Check user, password or key, and that the public key is registered on the user. |
| `SNOWFLAKE-META:SQL` | Snowflake rejected the statement (for example an object that does not exist or a role without rights), or the result could not be turned into JSON. | Look up the Snowflake error code in the message; check the name and the role's rights. |
| `SNOWFLAKE-META:CONNECTIVITY` | The 60-second limit (or your `timeoutSeconds`) was reached; no HTTP answer (code 200015) or a connection error (SQLSTATE `08...`); all 16 call places busy until the limit; a company proxy that refuses the login; a call interrupted. | Check the account identifier and network or proxy. For slow statements raise `timeoutSeconds`. |

## Limits and privacy

- **Rows:** 10000 per call by default; `maxRows` sets the client-side cut. Snowflake itself returns an error for `SHOW TABLES` above 10,000 rows without `LIMIT` (see Operations).
- **Time:** 60 seconds per operation by default, up to 1800; see below.
- **Retries:** the driver retries a failed request at most 3 times; nothing else is repeated by the connector.
- **Concurrency:** at most 16 calls run or shut down at the same time in one app.
- **Rate limits:** the connector sets none; Snowflake's own limits apply.
- **Privacy:** the statement and your credentials are sent only to your Snowflake account (and the storage Snowflake points the driver to for large results), over TLS, through the Snowflake JDBC driver. The connector stores nothing, writes no result data to disk and adds no telemetry of its own; the driver is sent with the application name `GreenDolphinMuleShowDesc`. Platform detection probes of the driver are switched off while the time limit is on.

### Time limit

Each operation is limited to 60 seconds. When the limit is reached it fails with `SNOWFLAKE-META:CONNECTIVITY` and the message says so. If a statement needs longer, for example a slow `SHOW` on a large account, raise the limit with `timeoutSeconds` on the connection: `timeoutSeconds="180"`. It can be 1 to 1800 (30 minutes). `timeoutSeconds="0"` switches the limit off (see Proxies).

- The limit covers everything: sign-in, waiting for a warehouse to start (if your statement needs one, a slow start counts), the statement, reading the rows and the driver's own retries. When it runs out, the connector closes the call's connections and nothing is sent again.
- A statement may still finish in Snowflake after the limit. It only reads, so nothing changes there.
- The driver retries a failed request at most 3 times (its own default is 7). These operations only read, so let your flow retry if you want more.
- After the limit, the call's thread can take a short while to end. At most 16 calls run or shut down at the same time in one app; a further call waits for a free place, within its own time limit.
- `account` may only contain letters, digits, dot, hyphen and underscore. Anything else is refused with `SNOWFLAKE-META:REJECTED` before connecting.
- To be able to stop the driver, the connector routes each call through a short-lived proxy inside your app. It listens on `127.0.0.1` only, on a random port, only while a call runs, and only for the driver, which holds a random secret. It forwards TLS to your Snowflake account and to Snowflake's result storage (S3, Azure Blob Storage, Google Cloud Storage), and allows the hosts of certificate revocation checks (the driver has OCSP switched off by default). It does not decrypt or log anything: the driver checks Snowflake's certificate itself.

### Proxies

If you reach Snowflake through an HTTP proxy, keep your settings as they are. The connector uses the same JVM settings as the driver did in 0.1.2: `http.useProxy` with `http.proxyHost` and `http.proxyPort` (and `http.proxyUser`, `http.proxyPassword` if the proxy wants a login, or the `https.` variants), `http.nonProxyHosts`, or the standard `https.proxyHost` and `https.proxyPort`.

With the time limit on, the connector gives a proxy a Basic login itself. If the proxy offers only Digest, NTLM or Negotiate, that call is handed to the driver to connect as in 0.1.2: it still returns by the time limit, but a stalled connection is not cut off behind it. Such a call takes a few seconds longer than in 0.1.2 (about 3 seconds in our tests). The password is only sent as Basic to a proxy that offers Basic. If anything else about your network does not work with the limit on, set `timeoutSeconds="0"`: the connector then connects exactly as 0.1.2 did, with none of the above. Without the limit, a Snowflake reply that stops partway can hang the call.

## Why

A MuleSoft user reported that MuleSoft's Snowflake connector returns `-2` instead of rows for statements such as `SHOW EXTERNAL TABLES IN DATABASE ...` and `DESC TABLE ...`. This was requested in Salesforce IdeaExchange as ["Show, Desc snowflake statement execution operation in snowflake connector"](https://ideas.salesforce.com/s/idea/a0B8W00000QKxquUAD). We have not tested MuleSoft's connector ourselves. This module fills that gap for metadata statements. It is a separate module, not a replacement for MuleSoft's connector: use that one for queries and writes.

## Versions and changes

- **0.1.7** Display name is now "Green Dolphin SHOW/DESC helper for Snowflake". Anypoint Studio shows it as "Green Dolphin SHOW-DESC helper for Snowflake" (a slash in the name breaks the build), so that is the right file. Nothing else changes: same Maven coordinates, same `snowflake-meta:` prefix, same operations and error codes.
- **0.1.6** Our own icon now shows inside the connector file (Studio and the Mule tools), and the connector file carries full project details (description, MIT licence, authors, source link). No change to what the connector does.
- **0.1.5** A proxy that sends a very long quoted realm in its sign-in request no longer makes the check fail with a stack overflow. No other change.
- **0.1.4** Use 0.1.4 or later: with a wrong proxy password, 0.1.3 tries it several times and can lock the proxy user. A wrong proxy password is tried once per call (earlier versions and the driver sent it many times, which can lock the proxy user; the driver's cloud metadata probes, which also carried it, are switched off), and the password is no longer sent as Basic to a proxy that only offers Digest, NTLM or Negotiate. More hosts are allowed for accounts on Google Cloud and Azure.
- **0.1.3** A reply that stops halfway no longer hangs the call. Each operation has a time limit, 60 seconds unless you change it (see Time limit). Security fix: the `account` value is now checked; in 0.1.2 and earlier a crafted value could send the sign-in, including a password, to another server.
- **0.1.2** The client code is now packed inside the connector jar, so it installs without any other file from this project. MUnit suite extended with chained-statement cases (`SHOW ...; DROP ...` and `SHOW ... ->> DROP ...` are rejected) and a live `DESC`.
- **0.1.1** Security fix: 0.1.0 let a second statement through when it was chained with Snowflake's `->>` pipe. The check is now an allow-list. Use 0.1.1 or later.

License: MIT, Copyright (c) 2026 Green Dolphin Software.

## Support

https://greendolphin.ai/contact

## How it was tested

- Unit tests (statement guard, rows to JSON, error mapping) on an in-memory database.
- A live test and a MUnit suite that run against a real Snowflake account when `GD_SF_ACCOUNT`, `GD_SF_USER` and `GD_SF_KEY_PEM` are set in the environment; otherwise the live test is skipped.

```
mvn -f snowflake-client/pom.xml install
mvn -f snowflake-connector/pom.xml install
mvn -f snowflake-example/pom.xml test
```

Needs JDK 17 and Maven 3.9. The connector's parent is not in Maven Central: add `https://repository.mulesoft.org/releases/` as a repository and plugin repository in your Maven `settings.xml`.

---
**Built by [Green Dolphin Software](https://greendolphin.ai)** - we build integrations and plugins for Salesforce, MuleSoft and the tools around them.
Need a custom plugin or an integration built? [Tell us about your project](https://greendolphin.ai/intake?utm_source=mulesoft&utm_medium=plugin&utm_campaign=mule-snowflake-show-desc-connector)
