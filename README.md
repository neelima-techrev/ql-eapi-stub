# QL EAPI Stub

**Service Description:** ql-eapi-stub stands in for EdgeConnect's ATM EAPI so the switch's on-us
legs can be tested without sending card data to the third-party host. ql-transact calls it,
through `EDGECONNECT_URL`, for the three operations an on-us transaction needs: account lookup,
balance inquiry and debit posting. It answers each with synthetic data: a checking and a savings
account, plus a credit account for balance inquiries and withdrawals. Each account has its own
Available balance, so a test can see which account the switch chose. A flag makes every debit
decline, so the switch's decline-after-authentication path can be exercised on demand. It has no
database, counterparty or secrets, is for test environments only, and never logs the card number.

It is a ql-core service, built and run like ql-crypto-handler: the ql-core jar
(`QlCoreApplication`) driven by an OpenAPI contract, DRL rules and JSON templates. Every answer is
a rule's; no orchestration step has a channel. It answers as `ql-simulators/harness/eapi-stub.mjs`
does, and a change to one belongs in the other.

## Layout

```
src/main/resources/
  application.properties
  openapi/1.0.0/ql-eapi-stub-1.0.0.json       the three operations, at ql-transact's paths
  templates/inbound/rules.json                one REST channel
  templates/orchestration/eapi-stub.json      ACCOUNTS, BALANCES, POSTINGS - one rule step each
  rules/1.0.0/AccountsRule.drl                account lookup
  rules/1.0.0/BalancesRule.drl                balance inquiry
  rules/1.0.0/PostingRule.drl                 debit posting, and decline mode
  rules/1.0.0/serviceIdRule.drl               the operation names the service
  templates/common/, GeneralErrorRule.drl, logback-spring.xml   as in ql-crypto-handler
```

## Build

Requires JDK 17, Maven 3.9+, and `com.qwiklive:qlcore:1.0.24` and `com.qwiklive:ql-parent-bom:1.0.0`
from the artifact repository the other ql services build from.

```bash
mvn clean package
```

Output: `target/ql-eapi-stub-0.0.1-SNAPSHOT.jar`.

## Run

**Java 17**, as the other ql-core services. qlcore 1.0.24 does not start on Java 21
(`NoClassDefFoundError: java/lang/Compiler`).

Rules and templates are read from disk, so `src/main/resources` is deployed next to the jar and
named by `installation.path`:

```bash
java -Dinstallation.path=/opt/ql-eapi-stub/resources -jar ql-eapi-stub-0.0.1-SNAPSHOT.jar
```

A rule change needs a restart only; an `application.properties` change needs a rebuild.

| Setting        | How                                                              | Default |
|----------------|------------------------------------------------------------------|---------|
| Listen port    | `SERVER_PORT`                                                    | `8080`  |
| Resources path | `-Dinstallation.path=<dir>` or `INSTALLATION_PATH`               | `./src/main/resources` |
| Decline debits | `-DeapiStub.declineDebit=true` or `EAPI_STUB_DECLINE_DEBIT=true` | off     |

No other properties, environment variables or secrets are needed. Startup ends with
`Started QlCoreApplication in N seconds`. Logs go to stdout.

## Operations

Exact paths, as ql-transact calls them
(`http://${edgeconnect.url}/api/ssb/accountservices/${edgeconnect.version}/...`; leave
`EDGECONNECT_VERSION` at its default `v1`). The outcome is in `head.responseCode`; HTTP is 200
either way.

| POST                                              | Answer                                                                                     |
|---------------------------------------------------|--------------------------------------------------------------------------------------------|
| `/api/ssb/accountservices/v1/accounts`            | `00` + CHECKING and SAVINGS accounts; CREDIT too when `transaction.type` is `BALANCEINQUIRY` or `CASHWITHDRAWAL` |
| `/api/ssb/accountservices/v1/accounts/balance`    | `00` + Balance/Available for `paymentInstrument.account.id`; `14` for an unknown account   |
| `/api/ssb/accountservices/v1/transactions/debits` | `00` + the request's `transaction` echoed with `postedAt`; `96` in decline mode            |

Synthetic Available amounts: CHECKING 2500.75, SAVINGS 9100, CREDIT 4800 (Balance is Available + 150).

Not served: `/transactions/credits` and `/transactions/transfers`. Deposits and transfers have not
been worked on, and answering them would approve those flows untested.

Each call logs one line - `LOOKUP`, `BALANCE` or `DEBIT` - with the rrn and account; the card
number appears only as its length (`panLen`).

## Check it is up

```bash
curl -s -X POST http://localhost:8080/api/ssb/accountservices/v1/accounts/balance \
  -H 'Content-Type: application/json' \
  -d '{"paymentInstrument":{"account":{"id":"ACC-CHK-0001"}}}'
```

Expected:

```json
{"head":{"responseCode":"00"},"balances":[{"type":"Balance","amount":2650.75,"currencyCode":"USD"},{"type":"Available","amount":2500.75,"currencyCode":"USD"}]}
```

`GET /actuator/health` also answers, as on the other ql-core services.

## Pointing the switch at the stub

On **ql-transact**, set:

```bash
EDGECONNECT_URL=<stub-private-ip>:8080
```

Host and port only, no `http://`: ql-transact adds the scheme. Its default is `localhost:8080`.

## EC2 deployment notes

- **Java 17** on the host, as for the other ql-core services.
- **Deploy** the jar and the `src/main/resources` folder; point `installation.path` at the folder.
- **Security group:** allow inbound on the stub's port only from ql-transact's host(s) or security
  group. Not `0.0.0.0/0`. The stub has no authentication and approves anything it can parse.
- **Test environments only.** Never point a production switch at it.
