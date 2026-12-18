# QL EAPI Stub

Stands in for EdgeConnect's ATM EAPI so the switch's on-us legs (account lookup, balance inquiry,
debit posting) can be exercised without sending card data to the real third-party host.

Java port of `ql-simulators/harness/eapi-stub.mjs` in the MiniSwitch workspace. Both answer
identically; a change to one belongs in the other. All accounts and amounts it returns are synthetic.

## Build

Requires JDK 21 and Maven 3.9+.

```bash
mvn clean package
```

Output: `target/ql-eapi-stub.jar` (self-contained, ~2.3 MB; only dependency is Jackson, Apache 2.0).

## Run

Requires a Java 21 runtime (JRE is enough). No properties file, database or secrets are needed.

```bash
java -jar ql-eapi-stub.jar                           # port 8080, debits approved
java -jar ql-eapi-stub.jar --port=8080 --declineDebit   # every debit answers responseCode 96
```

Both settings are optional:

| Setting        | Argument         | Environment variable           | Default |
|----------------|------------------|--------------------------------|---------|
| Listen port    | `--port=<n>`     | `EAPI_STUB_PORT`               | `8080`  |
| Decline debits | `--declineDebit` | `EAPI_STUB_DECLINE_DEBIT=true` | off     |

An argument wins over the environment. It listens on all interfaces and logs to stdout; startup
prints `[eapi-stub] listening on <port>`.

## Operations

Matched on how the URL ends, so any base path works (point the switch's EAPI base URL at
`http://<host>:<port>/<anything>`). The HTTP method is not checked.

| URL ends with          | Answer                                                                                     |
|------------------------|--------------------------------------------------------------------------------------------|
| `/accounts`            | `00` + CHECKING and SAVINGS accounts; CREDIT too when `transaction.type` is `BALANCEINQUIRY` or `CASHWITHDRAWAL` |
| `/accounts/balance`    | `00` + Balance/Available for `paymentInstrument.account.id`; `14` for an unknown account   |
| `/transactions/debits` | `00` + the request's `transaction` echoed with `postedAt`; `96` with `--declineDebit`       |
| anything else          | HTTP 404, `30`                                                                             |

Synthetic Available amounts: CHECKING 2500.75, SAVINGS 9100, CREDIT 4800 (Balance is Available + 150).

## Check it is up

```bash
curl -s -X POST http://localhost:8080/eapi/accounts/balance \
  -H 'Content-Type: application/json' \
  -d '{"paymentInstrument":{"account":{"id":"ACC-CHK-0001"}}}'
```

Expected:

```json
{"head":{"responseCode":"00"},"balances":[{"type":"Balance","amount":2650.75,"currencyCode":"USD"},{"type":"Available","amount":2500.75,"currencyCode":"USD"}]}
```

## Pointing the switch at the stub

The switch (`ql-atm-eapi`) reaches the EAPI through the property `cuanswers.api.url`. Override it on
the switch's deployment, e.g. with the environment variable:

```bash
CUANSWERS_API_URL=<stub-private-ip>:8080
```

The stub serves plain HTTP. Use the same URL form the switch was given for the local Node stub.

## EC2 deployment notes

- **Security group:** allow inbound on the stub's port only from the switch host(s) or its
  security group. Not `0.0.0.0/0`. The stub has no authentication and answers anyone.
- **Test environments only:** it approves every request it can parse. Never point a production switch at it.
- **Logs:** it never logs the card number, only its length (`panLen`).

Sample systemd unit (`/etc/systemd/system/ql-eapi-stub.service`). Adjust the paths and user to your host:

```ini
[Unit]
Description=QL EAPI Stub
After=network.target

[Service]
User=eapistub
WorkingDirectory=/opt/ql-eapi-stub
Environment=EAPI_STUB_PORT=8080
Environment=EAPI_STUB_DECLINE_DEBIT=false
ExecStart=/usr/bin/java -jar /opt/ql-eapi-stub/ql-eapi-stub.jar
Restart=on-failure

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now ql-eapi-stub
journalctl -u ql-eapi-stub -f
```
