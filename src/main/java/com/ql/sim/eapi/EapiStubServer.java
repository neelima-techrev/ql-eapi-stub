package com.ql.sim.eapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;

/**
 * Stands in for EdgeConnect's ATM EAPI. Java port of ql-simulators/harness/eapi-stub.mjs;
 * the two must answer identically, so a change to one belongs in the other.
 *
 * <p>The real service's local profile points at api.qc.itsme247.com, a third party. Proving a
 * wiring change is not a reason to send a card number to somebody else's host, so the on-us legs
 * are exercised against this instead.
 *
 * <pre>
 *   java -jar ql-eapi-stub.jar --port=8080
 *   java -jar ql-eapi-stub.jar --port=8080 --declineDebit   # every posting fails
 * </pre>
 *
 * Environment variables EAPI_STUB_PORT and EAPI_STUB_DECLINE_DEBIT=true do the same; a command-line
 * argument wins over the environment.
 *
 * <p>Operations, matched on how the URL ends so any base path works:
 * <pre>
 *   POST .../accounts             account lookup - returns every account the card reaches
 *   POST .../transactions/debits  the posting that takes the money
 *   POST .../accounts/balance     BalanceInquiry - the balances of one account
 * </pre>
 */
public final class EapiStubServer {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** One account the stub knows. */
    private record Account(String id, String type, String currency, String nickName) {
        ObjectNode toJson() {
            return JSON.createObjectNode()
                    .put("id", id)
                    .put("type", type)
                    .put("currency", currency)
                    .put("nickName", nickName);
        }
    }

    // Deliberately several accounts of different types. The switch has to pick the one whose
    // type matches what the cardholder chose at the terminal, and a stub with one account would
    // let a rule that picks the first one pass.
    private static final List<Account> ACCOUNTS = List.of(
            new Account("ACC-CHK-0001", "CHECKING", "USD", "Everyday"),
            new Account("ACC-SAV-0002", "SAVINGS", "USD", "Rainy day"));

    // The credit account is offered to balance inquiries and withdrawals only. Transfers and
    // deposits have not been worked on for a credit account, and the postings below do not look
    // at the account type, so offering it to them would approve those flows untested.
    private static final List<String> CREDIT_TYPES = List.of("BALANCEINQUIRY", "CASHWITHDRAWAL");
    private static final Account CREDIT_ACCOUNT = new Account("ACC-CRD-0003", "CREDIT", "USD", "Card account");

    // Synthetic Available amounts, distinct per account so a test can see which account's
    // balance came back. BigDecimal so the JSON matches the Node stub digit for digit.
    private static final Map<String, BigDecimal> AVAILABLE = Map.of(
            "CHECKING", new BigDecimal("2500.75"),
            "SAVINGS", new BigDecimal("9100"),
            "CREDIT", new BigDecimal("4800"));
    private static final BigDecimal LEDGER_OVER_AVAILABLE = new BigDecimal("150");

    // Always three fraction digits, as JavaScript's toISOString() writes it; Instant.toString()
    // would give nanoseconds, or none at all on a whole second.
    private static final DateTimeFormatter POSTED_AT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final boolean declineDebit;

    private EapiStubServer(boolean declineDebit) {
        this.declineDebit = declineDebit;
    }

    public static void main(String[] args) throws IOException {
        int port;
        try {
            port = Integer.parseInt(arg(args, "port", env("EAPI_STUB_PORT", "8080")));
        } catch (NumberFormatException e) {
            System.err.println("[eapi-stub] port must be a number: " + e.getMessage());
            System.exit(1);
            return;
        }
        // Declining a posting is the case worth being able to produce on demand: the cardholder
        // has been authenticated, the cash is about to be dispensed, and the switch has to decline
        // instead. A test that can only produce success never exercises that.
        boolean declineDebit = Arrays.asList(args).contains("--declineDebit")
                || Boolean.parseBoolean(env("EAPI_STUB_DECLINE_DEBIT", "false"));

        EapiStubServer stub = new EapiStubServer(declineDebit);
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", stub::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
        log("listening on " + port + (declineDebit ? " - declining every debit" : ""));
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode p = parse(exchange.getRequestBody().readAllBytes());
            // The full request target, query included, as Node's req.url gives it.
            String rawQuery = exchange.getRequestURI().getRawQuery();
            String url = exchange.getRequestURI().getRawPath() + (rawQuery == null ? "" : "?" + rawQuery);

            // BalanceInquiry: the account's Available and current Balance, as the EAPI answers it (type_5).
            if (url.endsWith("/accounts/balance")) {
                JsonNode acct = p.path("paymentInstrument").path("account");
                log("BALANCE rrn=" + text(p.path("transaction").path("rrn"))
                        + " account=" + text(acct.path("id")) + " type=" + text(acct.path("type")));
                Optional<Account> known = allAccounts().stream()
                        .filter(a -> acct.path("id").isTextual() && a.id().equals(acct.path("id").asText()))
                        .findFirst();
                if (known.isEmpty()) {
                    ObjectNode body = head("14");
                    body.putArray("balances");
                    answer(exchange, 200, body);
                    return;
                }
                Account account = known.get();
                BigDecimal available = AVAILABLE.get(account.type());
                ObjectNode body = head("00");
                ArrayNode balances = body.putArray("balances");
                balances.addObject().put("type", "Balance").put("amount", available.add(LEDGER_OVER_AVAILABLE))
                        .put("currencyCode", account.currency());
                balances.addObject().put("type", "Available").put("amount", available)
                        .put("currencyCode", account.currency());
                answer(exchange, 200, body);
                return;
            }

            if (url.endsWith("/accounts")) {
                JsonNode pan = p.path("card").path("pan");
                // panLen rather than the pan: this prints to a log like any other.
                log("LOOKUP  rrn=" + text(p.path("transaction").path("rrn"))
                        + " type=" + text(p.path("transaction").path("type"))
                        + " institution=" + text(p.path("institution").path("id"))
                        + " bin=" + text(p.path("institution").path("bin"))
                        + " panLen=" + (pan.isTextual() ? pan.asText().length() : 0));
                JsonNode type = p.path("transaction").path("type");
                List<Account> accounts = type.isTextual() && CREDIT_TYPES.contains(type.asText())
                        ? allAccounts() : ACCOUNTS;
                ObjectNode body = head("00");
                ArrayNode list = body.putArray("accounts");
                accounts.forEach(a -> list.add(a.toJson()));
                answer(exchange, 200, body);
                return;
            }

            if (url.endsWith("/transactions/debits")) {
                JsonNode acct = p.path("paymentInstrument").path("account");
                JsonNode amt = p.path("amount");
                log("DEBIT   rrn=" + text(p.path("transaction").path("rrn"))
                        + " account=" + text(acct.path("id")) + " (" + text(acct.path("type")) + ")"
                        + " amount=" + text(amt.path("amount")) + " " + text(amt.path("currencyCode"))
                        + (declineDebit ? "  -> DECLINED (--declineDebit)" : ""));
                ObjectNode transaction = p.path("transaction").isObject()
                        ? ((ObjectNode) p.path("transaction")).deepCopy()
                        : JSON.createObjectNode();
                if (declineDebit) {
                    ObjectNode body = head("96");
                    body.set("transaction", transaction);
                    answer(exchange, 200, body);
                    return;
                }
                transaction.put("postedAt", POSTED_AT.format(Instant.now()));
                ObjectNode body = head("00");
                body.set("transaction", transaction);
                answer(exchange, 200, body);
                return;
            }

            log("UNHANDLED " + exchange.getRequestMethod() + " " + url);
            ObjectNode body = head("30");
            body.put("message", "no such operation in this stub");
            answer(exchange, 404, body);
        }
    }

    private static List<Account> allAccounts() {
        List<Account> all = new ArrayList<>(ACCOUNTS);
        all.add(CREDIT_ACCOUNT);
        return all;
    }

    private static ObjectNode head(String responseCode) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("head").put("responseCode", responseCode);
        return body;
    }

    private static void answer(HttpExchange exchange, int status, JsonNode payload) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** An unreadable or empty body is treated as {}; it then logs as a zero-length pan. */
    private static JsonNode parse(byte[] body) {
        if (body.length == 0) {
            return JSON.createObjectNode();
        }
        try {
            return JSON.readTree(new String(body, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }

    private static String text(JsonNode node) {
        return node.isMissingNode() || node.isNull() ? "-" : node.asText();
    }

    private static String arg(String[] args, String name, String fallback) {
        String prefix = "--" + name + "=";
        return Arrays.stream(args).filter(a -> a.startsWith(prefix))
                .map(a -> a.substring(prefix.length()))
                .findFirst()
                .orElse(fallback);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void log(String message) {
        System.out.println("[eapi-stub] " + message);
    }
}
